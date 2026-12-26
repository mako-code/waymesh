// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Patterns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.tailscale.ipn.ui.dataSource.TaildropDataSourceImpl
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.configureWaymeshWindow
import com.tailscale.ipn.ui.util.universalFit
import com.tailscale.ipn.ui.view.TaildropView
import com.tailscale.ipn.ui.viewModel.ShareRequestViewModel
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.TSLog
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ShareActivity is the entry point for Taildrop share intents
class ShareActivity : ComponentActivity() {
  companion object {
    // Any app can send to this exported activity. A key that only this process knows keeps
    // peer preselection to the app's own Send button.
    val PREFERRED_PEER = "app.waymesh.android.PREFERRED_PEER." + java.util.UUID.randomUUID()
  }

  private val request: ShareRequestViewModel by viewModels()
  private val TAG = ShareActivity::class.simpleName

  @OptIn(ExperimentalMaterial3Api::class)
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    App.get()
    // After a configuration change the request is already here, and reading it again would drop the
    // status of running transfers.
    if (!request.hasRequest) readRequest(intent)
    lifecycleScope.launch {
      request.nothingToSend.first { it }
      Toast.makeText(this@ShareActivity, R.string.wm_missing_file, Toast.LENGTH_LONG).show()
      finish()
    }
    configureWaymeshWindow()
    setContent {
      val dataSource = remember {
        TaildropDataSourceImpl(
            requestedTransfers = request.files,
            context = applicationContext,
            applicationScope = (application as App).applicationScope,
        )
      }

      AppTheme {
        Surface(color = MaterialTheme.colorScheme.inverseSurface) { // Background for the letterbox
          Surface(modifier = Modifier.universalFit()) {
            Scaffold(
                topBar = {
                  TopAppBar(
                      title = { Text(stringResource(R.string.share)) },
                      navigationIcon = {
                        IconButton(onClick = { finish() }) {
                          Icon(
                              imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                              contentDescription = stringResource(R.string.back),
                          )
                        }
                      },
                  )
                },
            ) { innerPadding ->
              Surface(
                  modifier = Modifier.padding(innerPadding),
                  color = MaterialTheme.colorScheme.background,
              ) {
                val preferred by request.preferredPeer.collectAsStateWithLifecycle()
                TaildropView(dataSource, preferred)
              }
            }
          }
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    readRequest(intent)
  }

  private fun readRequest(intent: Intent) {
    request.read(intent.getStringExtra(PREFERRED_PEER)) {
      withContext(Dispatchers.IO) {
        try {
          loadFiles(intent)
        } catch (e: Exception) {
          TSLog.w("ShareActivity", "Could not open share: " + e.javaClass.simpleName)
          emptyList()
        }
      }
    }
  }

  private fun loadFiles(intent: Intent): List<Ipn.OutgoingFile> {
    val act = intent.action

    val uris: List<Uri?>? =
        when (act) {
          Intent.ACTION_SEND -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              listOf(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            } else {
              @Suppress("DEPRECATION")
              listOf(intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            }
          }
          Intent.ACTION_SEND_MULTIPLE -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              intent.getParcelableArrayListExtra<Uri?>(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
              @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri?>(Intent.EXTRA_STREAM)
            }
          }
          else -> {
            TSLog.e(TAG, "No extras found in intent - nothing to share")
            null
          }
        }

    val pendingFiles: MutableList<Ipn.OutgoingFile> =
        uris
            ?.filterNotNull()
            ?.mapNotNull { uri ->
              contentResolver?.query(uri, null, null, null, null)?.use { cursor ->
                val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)

                if (cursor.moveToFirst()) {
                  val name: String =
                      (if (nameCol >= 0) cursor.getString(nameCol) else null)
                          ?: generateFallbackName(uri)
                  val size: Long =
                      if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1
                  Ipn.OutgoingFile(Name = name, DeclaredSize = size).apply { this.uri = uri }
                } else {
                  TSLog.e(TAG, "Cursor is empty for URI: $uri")
                  null
                }
              }
            }
            ?.toMutableList() ?: mutableListOf()

    if (pendingFiles.isEmpty() && act == Intent.ACTION_SEND) {
      inlineShareFromIntent(intent)?.let { pendingFiles.add(it) }
    }

    if (pendingFiles.isEmpty()) {
      TSLog.e(TAG, "Share failure - no files extracted from intent")
    }

    return pendingFiles
  }

  private fun inlineShareFromIntent(intent: Intent): Ipn.OutgoingFile? {
    val raw = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
    if (raw.isEmpty()) return null

    val text = stripChromeHighlightedTextShare(raw)
    val share = InlineShare(kind = classifyKind(text), content = text)
    // Older versions left shared text in plain files here.
    cacheDir.listFiles { file -> InlineShare.matches(file.name) }?.forEach { it.delete() }
    return Ipn.OutgoingFile(
            Name = InlineShare.suggestedFilename(share.kind, text),
            DeclaredSize = share.encoded().size.toLong(),
        )
        .apply {
          uri = Uri.EMPTY
          inlineShare = share
        }
  }

  private fun classifyKind(text: String): InlineShare.Kind {
    // Patterns.WEB_URL covers http(s)://, ftp://, www., bare hostnames. Use .matches()
    // so a URL embedded in a sentence stays TEXT.
    if (Patterns.WEB_URL.matcher(text).matches()) {
      val scheme = runCatching { text.toUri() }.getOrNull()?.scheme
      if (scheme != null && scheme != "file") return InlineShare.Kind.URL
    }
    // Opaque schemes (tel:, sms:, mailto:, ssh:, magnet:, geo:, tailscale:, …) have
    // no `//` so Patterns.WEB_URL misses them. Accept anything that's whitespace-free
    // and parses to a non-file scheme with a non-empty body. The whitespace gate keeps
    // "see: this thing" out without us having to maintain a scheme allowlist.
    if (text.none { it.isWhitespace() }) {
      val parsed = runCatching { text.toUri() }.getOrNull()
      val scheme = parsed?.scheme?.lowercase()
      if (scheme != null && scheme != "file" && !parsed.schemeSpecificPart.isNullOrBlank()) {
        return InlineShare.Kind.URL
      }
    }
    return InlineShare.Kind.TEXT
  }

  private fun generateFallbackName(uri: Uri): String {
    val randomId = Random.nextLong()
    val mimeType = contentResolver?.getType(uri)
    val extension = mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
    return if (extension != null) "$randomId.$extension" else randomId.toString()
  }
}

// Chromium appends a text-fragment link on its own line after a quoted selection.
internal fun stripChromeHighlightedTextShare(text: String): String {
  if (!text.startsWith('"')) return text
  val split = text.lastIndexOf('\n')
  if (split < 0) return text
  val quoted = text.substring(0, split).trimEnd(' ', '\t', '\r')
  if (quoted.length <= 2 || !quoted.endsWith('"')) return text
  val link = text.substring(split + 1).trim()
  if (!Regex("""https?://\S+#:~:text=\S+""").matches(link)) return text
  return quoted.substring(1, quoted.lastIndex)
}
