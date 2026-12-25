// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.notifier.TaildropNotifier
import com.tailscale.ipn.ui.util.InputStreamAdapter
import com.tailscale.ipn.ui.util.OutputStreamAdapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import libtailscale.Libtailscale
import org.json.JSONObject

// Providers may report UNKNOWN_LENGTH, or even an incorrect length. Never let a
// notification preview read an entire large transfer into the process heap.
internal fun InputStream.readPreview(limit: Int): ByteArray? {
  val buffer = ByteArray(minOf(limit + 1, 8192))
  val out = ByteArrayOutputStream(buffer.size)
  while (true) {
    val bytes = read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
    if (bytes < 0) return out.toByteArray()
    if (bytes == 0 || bytes > limit - out.size()) return null
    out.write(buffer, 0, bytes)
  }
}

object ShareFileHelper : libtailscale.ShareFileHelper {
  private var appContext: Context? = null
  // Both the readiness gate and every file op read this, so a transfer can't pass the gate and then
  // resolve against a different root.
  @Volatile private var savedUri: String? = null
  private var scope: CoroutineScope? = null

  @JvmStatic
  fun init(context: Context, uri: String, appScope: CoroutineScope) {
    appContext = context.applicationContext
    savedUri = uri
    scope = appScope
    Libtailscale.setShareFileHelper(this)
    TSLog.d("ShareFileHelper", "init ShareFileHelper with savedUri: $savedUri")
  }

  val taildropPrompt = MutableSharedFlow<Unit>(replay = 1)

  fun observeTaildropPrompt(): Flow<Unit> = taildropPrompt

  @Volatile private var directoryReady: CompletableDeferred<Unit>? = null

  fun hasValidTaildropDir(): Boolean {
    val uri = savedUri?.toUri() ?: return false

    // Only SAF tree URIs are supported
    if (uri.scheme != "content") {
      TSLog.w("ShareFileHelper", "Invalid URI scheme for taildrop dir: ${uri.scheme}")
      return false
    }

    val context = appContext ?: return false
    val docFile =
        try {
          DocumentFile.fromTreeUri(context, uri)
        } catch (_: IllegalArgumentException) {
          null
        }

    if (docFile == null || !docFile.exists() || !docFile.canWrite()) {
      TSLog.w("ShareFileHelper", "Stored taildrop URI is invalid or inaccessible: $uri")
      return false
    }

    return true
  }

  private suspend fun waitUntilTaildropDirReady() {
    val root = savedUri
    if (hasValidTaildropDir()) return
    val gate =
        synchronized(this) {
          if (savedUri != root) return
          directoryReady?.takeIf { it.isActive }
              ?: CompletableDeferred<Unit>().also {
                directoryReady = it
                scope?.launch { taildropPrompt.emit(Unit) }
              }
        }
    if (kotlinx.coroutines.withTimeoutOrNull(120_000L) { gate.await() } == null) {
      synchronized(this) { if (directoryReady === gate) directoryReady = null }
      throw IOException("Timed out waiting for a Taildrop folder")
    }
  }

  @Synchronized
  fun cancelDirectoryPicker() {
    directoryReady?.completeExceptionally(IOException("No writable Taildrop folder selected"))
    directoryReady = null
  }

  @Throws(IOException::class)
  private fun openWriterFD(fileName: String, offset: Long): Pair<String, SeekableOutputStream> {
    val ctx = appContext ?: throw IOException("App context not initialized")
    val dirUri = savedUri ?: throw IOException("No directory URI")
    val dir =
        DocumentFile.fromTreeUri(ctx, dirUri.toUri())
            ?: throw IOException("Invalid tree URI: $dirUri")
    val file =
        dir.findFile(fileName)
            ?: dir.createFile("application/octet-stream", fileName)
            ?: throw IOException("Failed to create file: $fileName")
    val pfd =
        ctx.contentResolver.openFileDescriptor(file.uri, "rw")
            ?: throw IOException("Failed to open file descriptor for ${file.uri}")
    try {
      val fos = FileOutputStream(pfd.fileDescriptor)
      // A resumed transfer may replace a longer partial file.
      fos.channel.truncate(offset).position(offset)
      return file.uri.toString() to SeekableOutputStream(fos, pfd)
    } catch (e: Exception) {
      pfd.close()
      throw e
    }
  }

  private val currentUri = ConcurrentHashMap<String, String>()

  @Throws(IOException::class)
  override fun openFileWriter(fileName: String, offset: Long): libtailscale.OutputStream {
    runBlocking { waitUntilTaildropDirReady() }
    val (uri, stream) = openWriterFD(fileName, offset)
    currentUri[fileName] = uri
    return OutputStreamAdapter(stream)
  }

  @Throws(IOException::class)
  override fun getFileURI(fileName: String): String {
    runBlocking { waitUntilTaildropDirReady() }
    currentUri.remove(fileName)?.let {
      return it
    }
    val ctx = appContext ?: throw IOException("App context not initialized")
    val dirStr = savedUri ?: throw IOException("No saved directory URI")
    val dir =
        DocumentFile.fromTreeUri(ctx, dirStr.toUri())
            ?: throw IOException("Invalid tree URI: $dirStr")
    val file = dir.findFile(fileName) ?: throw IOException("File not found: $fileName")
    val uri = file.uri.toString()
    return uri
  }

  @Throws(IOException::class)
  override fun renameFile(oldPath: String, targetName: String): String {
    val ctx = appContext ?: throw IOException("not initialized")
    val dirUri = savedUri ?: throw IOException("directory not set")
    val srcUri = oldPath.toUri()
    val dir =
        DocumentFile.fromTreeUri(ctx, dirUri.toUri())
            ?: throw IOException("cannot open dir $dirUri")

    var finalName = targetName
    dir.findFile(finalName)?.let { existing ->
      if (lengthOfUri(ctx, existing.uri) == 0L) {
        existing.delete()
      } else {
        finalName = generateNewFilename(finalName)
      }
    }

    // A provider can rename in place and return the same URI. Deleting the
    // old URI after a successful rename would then delete the received file.
    val renamed =
        try {
          DocumentsContract.renameDocument(ctx.contentResolver, srcUri, finalName)
        } catch (e: Exception) {
          TSLog.w("renameFile", "renameDocument fallback: ${e.message}")
          null
        }
    if (renamed != null) {
      runCatching { notifyReceived(ctx, renamed.toString(), targetName, finalName) }
      return renamed.toString()
    }

    val dest =
        dir.createFile("application/octet-stream", finalName)
            ?: throw IOException("createFile failed for $finalName")

    try {
      ctx.contentResolver.openInputStream(srcUri).use { inp ->
        ctx.contentResolver.openOutputStream(dest.uri, "w").use { out ->
          if (inp == null || out == null) {
            throw IOException("Unable to open output stream for URI: ${dest.uri}")
          }
          inp.copyTo(out)
        }
      }
    } catch (e: Exception) {
      dest.delete()
      throw e
    }
    // The file has arrived, so a leftover partial must not fail the transfer.
    runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, srcUri) }
        .onFailure { TSLog.w("renameFile", "could not delete partial: ${it.message}") }
    runCatching { notifyReceived(ctx, dest.uri.toString(), targetName, finalName) }
    return dest.uri.toString()
  }

  // Inline shares are saved like any other Taildrop file; they only get a richer notification
  // and an inbox entry on top. Anything unreadable or undecodable just stays a plain file.
  private fun notifyReceived(ctx: Context, uri: String, targetName: String, savedName: String) {
    val pending = inlineShare(ctx, uri, targetName)
    if (pending == null) {
      TaildropNotifier.notifyFile(ctx, uri, savedName)
      return
    }
    Notifier.appendInlineShare(pending)
    TaildropNotifier.notify(ctx, pending)
  }

  private fun inlineShare(ctx: Context, uri: String, targetName: String): PendingInlineShare? {
    if (!InlineShare.matches(targetName)) return null
    val parsed = runCatching { uri.toUri() }.getOrNull() ?: return null
    val size = runCatching { lengthOfUri(ctx, parsed) }.getOrDefault(-1L)
    if (size > InlineShare.MAX_BYTES) {
      TSLog.w("ShareFileHelper", "inline share $targetName too large to decode ($size bytes)")
      return null
    }
    val bytes =
        runCatching {
          ctx.contentResolver.openInputStream(parsed)?.use { it.readPreview(InlineShare.MAX_BYTES) }
        }
            .onFailure { TSLog.w("ShareFileHelper", "inline share read failed: $it") }
            .getOrNull() ?: return null
    val share =
        InlineShare.decode(targetName, bytes)
            ?: run {
              TSLog.w("ShareFileHelper", "inline share decode failed: $targetName, ${bytes.size}B")
              return null
            }
    return PendingInlineShare(kind = share.kind, content = share.content, uri = uri)
  }

  private fun lengthOfUri(ctx: Context, uri: Uri): Long =
      ctx.contentResolver.openAssetFileDescriptor(uri, "r").use { it?.length ?: -1 }

  @Throws(IOException::class)
  override fun deleteFile(uri: String) {
    val parsed = uri.toUri()
    // Cache-dir plain files; SAF can't resolve them.
    if (parsed.scheme == "file") {
      parsed.path?.let { File(it).delete() }
      return
    }
    runBlocking { waitUntilTaildropDirReady() }
    val ctx = appContext ?: throw IOException("DeleteFile: not initialized")
    val doc =
        DocumentFile.fromSingleUri(ctx, parsed)
            ?: throw IOException("DeleteFile: cannot resolve URI $parsed")
    if (!doc.delete()) {
      throw IOException("DeleteFile: delete() returned false for $parsed")
    }
  }

  @Throws(IOException::class)
  override fun getFileInfo(fileName: String): String {
    val context = appContext ?: throw IOException("app context not initialized")
    val dirUri = savedUri ?: throw IOException("SAF URI not initialized")
    val dir =
        DocumentFile.fromTreeUri(context, dirUri.toUri())
            ?: throw IOException("could not resolve SAF root")
    val file =
        dir.findFile(fileName) ?: throw IOException("file \"$fileName\" not found in SAF directory")
    val name = file.name ?: throw IOException("file name missing for $fileName")
    val size = file.length()
    val modTime = file.lastModified()
    return """{"name":${JSONObject.quote(name)},"size":$size,"modTime":$modTime}"""
  }

  fun generateNewFilename(filename: String): String {
    val dotIndex = filename.lastIndexOf('.')
    val baseName = if (dotIndex != -1) filename.substring(0, dotIndex) else filename
    val extension = if (dotIndex != -1) filename.substring(dotIndex) else ""
    val uuid = UUID.randomUUID()
    return "$baseName-$uuid$extension"
  }

  fun listPartialFiles(suffix: String): Array<String> {
    val context = appContext ?: return emptyArray()
    val rootUri = savedUri ?: return emptyArray()
    val dir = DocumentFile.fromTreeUri(context, rootUri.toUri()) ?: return emptyArray()
    return dir.listFiles()
        .filter { it.name?.endsWith(suffix) == true }
        .mapNotNull { it.name }
        .toTypedArray()
  }

  @Throws(IOException::class)
  override fun listFilesJSON(suffix: String): String {
    val list = listPartialFiles(suffix)
    return org.json.JSONArray(list).toString()
  }

  @Throws(IOException::class)
  override fun openFileReader(name: String): libtailscale.InputStream {
    val context = appContext ?: throw IOException("app context not initialized")
    val rootUri = savedUri ?: throw IOException("SAF URI not initialized")
    val dir =
        DocumentFile.fromTreeUri(context, rootUri.toUri())
            ?: throw IOException("could not open SAF root")
    // Taildrop supplies the complete partial name, including the sending
    // device ID. Matching only ".partial" could resume another transfer.
    val file = dir.findFile(name) ?: throw IOException("File not found: $name")
    val inStream =
        context.contentResolver.openInputStream(file.uri)
            ?: throw IOException("openInputStream returned null for ${file.uri}")
    return InputStreamAdapter(inStream)
  }

  // Publishes the root before waking waiters, so a resumed transfer never sees the old one.
  @Synchronized
  fun setUri(uri: String) {
    currentUri.clear()
    savedUri = uri
    directoryReady?.takeIf { !it.isCompleted }?.complete(Unit)
  }

  private class SeekableOutputStream(
      private val fos: FileOutputStream,
      private val pfd: ParcelFileDescriptor,
  ) : OutputStream() {
    private var closed = false

    override fun write(b: Int) = fos.write(b)

    override fun write(b: ByteArray) = fos.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) {
      fos.write(b, off, len)
    }

    override fun close() {
      if (!closed) {
        closed = true
        try {
          fos.flush()
          fos.fd.sync() // blocks until data + metadata are durable
        } finally {
          try {
            fos.close()
          } finally {
            pfd.close()
          }
        }
      }
    }

    override fun flush() = fos.flush()
  }
}
