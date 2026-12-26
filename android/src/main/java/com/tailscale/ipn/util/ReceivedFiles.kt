// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.tailscale.ipn.TaildropDirectoryStore
import kotlinx.coroutines.flow.MutableSharedFlow

// Opens files that arrived over Taildrop. Shared by the notification and the banner so the two
// can't drift.
object ReceivedFiles {
  private const val TAG = "ReceivedFiles"

  // URIs opened from a notification, so that the banner can drop them too.
  val opened = MutableSharedFlow<String>(extraBufferCapacity = 16)

  // Returns true if an app opened the file. Shows the Taildrop folder otherwise.
  fun open(context: Context, uri: Uri?): Boolean {
    if (uri == null) {
      openFolder(context)
      return false
    }
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: "*/*"
    val intent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(uri, mime)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    return try {
      context.startActivity(intent)
      true
    } catch (e: Exception) {
      TSLog.w(TAG, "open fallback to folder: ${e.javaClass.simpleName}")
      openFolder(context, uri)
      false
    }
  }

  private fun treeRoot(uri: Uri): Uri? =
      try {
        if (
            uri.scheme == "content" &&
                !uri.authority.isNullOrBlank() &&
                DocumentsContract.isTreeUri(uri)
        ) {
          DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        } else null
      } catch (_: RuntimeException) {
        null
      }

  fun openFolder(context: Context) = openFolder(context, null)

  private fun openFolder(context: Context, file: Uri?) {
    // The user may have picked a different Taildrop folder since this file arrived.
    val docUri =
        file?.let(::treeRoot)
            ?: runCatching { TaildropDirectoryStore.loadSavedDir() }
                .getOrNull()
                ?.let { treeRoot(it) ?: it }
            ?: run {
              TSLog.w(TAG, "openFolder: no saved Taildrop dir")
              return
            }
    val intent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    try {
      context.startActivity(intent)
    } catch (e: Exception) {
      TSLog.w(TAG, "openFolder failed: ${e.javaClass.simpleName}")
    }
  }

  fun parse(uri: String?): Uri? =
      uri?.takeIf { it.isNotBlank() }?.let { runCatching { it.toUri() }.getOrNull() }
}
