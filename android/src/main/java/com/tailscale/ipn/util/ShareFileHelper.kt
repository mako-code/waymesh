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
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
  // The selected root for new transfers. An open writer's document URI pins its own tree.
  @Volatile private var savedUri: String? = null
  private var scope: CoroutineScope? = null

  @JvmStatic
  fun init(context: Context, uri: String, appScope: CoroutineScope) {
    appContext = context.applicationContext
    savedUri = uri
    scope = appScope
    Libtailscale.setShareFileHelper(this)
  }

  private val _taildropPrompt = MutableSharedFlow<Unit>(replay = 1)
  val taildropPrompt = _taildropPrompt.asSharedFlow()

  @Volatile private var directoryReady: CompletableDeferred<Unit>? = null

  fun hasValidTaildropDir(): Boolean {
    val uri = savedUri?.toUri() ?: return false

    // Only SAF tree URIs are supported
    if (uri.scheme != "content") {
      TSLog.w("ShareFileHelper", "No Taildrop folder selected")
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
      TSLog.w("ShareFileHelper", "Stored Taildrop folder is invalid or inaccessible")
      return false
    }

    return true
  }

  internal suspend fun waitUntilTaildropDirReady() {
    val root = savedUri
    if (hasValidTaildropDir()) return
    val gate =
        synchronized(this) {
          if (savedUri != root) return
          directoryReady?.takeIf { it.isActive }
              ?: CompletableDeferred<Unit>().also {
                directoryReady = it
                scope?.launch { _taildropPrompt.emit(Unit) }
              }
        }
    if (kotlinx.coroutines.withTimeoutOrNull(120_000L) { gate.await() } == null) {
      // Other transfers may have joined this picker later. Resolve their wait too.
      val timeout = IOException("Timed out waiting for a Taildrop folder")
      gate.completeExceptionally(timeout)
      synchronized(this) { if (directoryReady === gate) directoryReady = null }
      throw timeout
    }
  }

  @Synchronized
  fun cancelDirectoryPicker() {
    directoryReady?.completeExceptionally(IOException("No writable Taildrop folder selected"))
    directoryReady = null
  }

  // Provider errors can include the full document URI. Go logs the exception message.
  private inline fun <T : Any> providerResult(message: String, operation: () -> T?): T {
    val result =
        try {
          operation()
        } catch (e: Exception) {
          throw IOException(message, e)
        }
    return result ?: throw IOException(message)
  }

  @Throws(IOException::class)
  private fun openWriterFD(
      ctx: Context,
      uri: Uri,
      offset: Long,
      onClose: () -> Unit,
  ): SeekableOutputStream {
    val pfd =
        providerResult("Failed to open Taildrop file descriptor") {
          ctx.contentResolver.openFileDescriptor(uri, "rw")
        }
    try {
      val fos = FileOutputStream(pfd.fileDescriptor)
      val size = fos.channel.size()
      if (offset > size) throw IOException("Resume offset exceeds partial file length")
      fos.channel.position(offset)
      // Go can open and immediately close a duplicate after the winner has closed but before
      // rename. Only a write or the winning rename authorizes shortening an existing partial.
      val path = uri.toString()
      val handle = if (size > offset) "$path$RESTART$offset:${UUID.randomUUID()}" else path
      return SeekableOutputStream(fos, pfd, path, handle, onClose)
    } catch (e: Exception) {
      pfd.close()
      throw e
    }
  }

  // Only the in-flight partial path carries this fragment. Strip it before calling SAF.
  private const val RESTART = "#waymesh-restart="
  private val writtenRestart = ConcurrentHashMap<String, String>()

  // Go opens the partial before it checks for a duplicate transfer. Reserve the name before
  // touching the provider and keep it through close, including across GetFileURI calls.
  private val currentUri = ConcurrentHashMap<String, String>()
  private val busyDocuments = ConcurrentHashMap.newKeySet<String>()
  private val resumeUri = ConcurrentHashMap<String, String>()
  private val cleanupUri = ConcurrentHashMap<String, String>()

  private fun reserveName(name: String) {
    if (currentUri.putIfAbsent(name, "") != null) throw IOException("Taildrop file is in use")
  }

  private fun reserveDocument(uri: String) {
    if (!busyDocuments.add(uri)) throw IOException("Taildrop document is in use")
  }

  private fun root(ctx: Context): DocumentFile {
    val uri = savedUri ?: throw IOException("No Taildrop directory")
    return providerResult("Invalid Taildrop directory") {
      DocumentFile.fromTreeUri(ctx, uri.toUri())
    }
  }

  private fun DocumentFile.regularFile(): DocumentFile {
    if (!isFile) throw IOException("Not a regular Taildrop file")
    return this
  }

  private fun findFile(ctx: Context, name: String): DocumentFile =
      root(ctx).findFile(name)?.regularFile() ?: throw IOException("Taildrop file not found")

  @Throws(IOException::class)
  override fun openFileWriter(fileName: String, offset: Long): libtailscale.OutputStream {
    val ctx = appContext ?: throw IOException("App context not initialized")
    if (offset < 0) throw IOException("Invalid Taildrop resume offset")
    reserveName(fileName)
    try {
      runBlocking { waitUntilTaildropDirReady() }
      val dir = root(ctx)
      val existing = dir.findFile(fileName)
      if (existing == null && offset > 0) throw IOException("Cannot resume a missing partial file")
      val file =
          existing
              ?: dir.createFile("application/octet-stream", fileName)
              ?: throw IOException("Failed to create Taildrop file")
      val uri = file.regularFile().uri
      val path = uri.toString()
      // The sender computed its offset against the particular document read for checksums.
      // A file of the same name and length in a different folder is not interchangeable.
      val observed = resumeUri[fileName]
      if (offset > 0 && observed != null && observed != path) {
        throw IOException("Taildrop partial changed before resume")
      }
      reserveDocument(path)
      val stream =
          try {
            openWriterFD(ctx, uri, offset) {
              busyDocuments.remove(path)
              currentUri.remove(fileName)
            }
          } catch (e: Exception) {
            busyDocuments.remove(path)
            throw e
          }
      currentUri[fileName] = stream.handle
      cleanupUri.putIfAbsent(fileName, path)
      resumeUri.remove(fileName, path)
      return OutputStreamAdapter(stream)
    } catch (e: Exception) {
      currentUri.remove(fileName)
      throw e
    }
  }

  @Throws(IOException::class)
  override fun getFileURI(fileName: String): String {
    currentUri[fileName]?.let {
      if (it.isEmpty()) throw IOException("Taildrop file is in use")
      return it
    }
    val ctx = appContext ?: throw IOException("App context not initialized")
    return findFile(ctx, fileName).uri.toString()
  }

  @Throws(IOException::class)
  override fun renameFile(oldPath: String, targetName: String): String {
    val path = oldPath.substringBeforeLast(RESTART)
    return withDocument(path) { ctx, doc, name ->
      if (path != oldPath && writtenRestart[path] != oldPath) {
        // A successful empty body never called write. Use its own offset, even if a
        // subsequent duplicate opened the same document with a different offset.
        val offset =
            oldPath.substringAfterLast(RESTART).substringBefore(':').toLongOrNull()?.takeIf {
              it >= 0
            } ?: throw IOException("Invalid Taildrop resume offset")
        openWriterFD(ctx, doc.uri, offset) {}.use { it.startWrite() }
      }
      val result = finishFile(ctx, doc, targetName)
      cleanupUri.remove(name, path)
      resumeUri.remove(name, path)
      writtenRestart.remove(path)
      result
    }
  }

  private fun finishFile(ctx: Context, source: DocumentFile, targetName: String): String {
    val srcUri = source.uri
    // The destination and collision check belong to the partial's tree, even if the user
    // picked another folder while the file was being written.
    val dirUri =
        providerResult("Invalid Taildrop source") {
          DocumentsContract.buildTreeDocumentUri(
              requireNotNull(srcUri.authority),
              DocumentsContract.getTreeDocumentId(srcUri),
          )
        }
    val dir =
        providerResult("Cannot open Taildrop folder") { DocumentFile.fromTreeUri(ctx, dirUri) }

    // Even an empty destination can be a user's file.
    val finalName =
        if (dir.findFile(targetName) == null) targetName else generateNewFilename(targetName)

    // A provider can rename in place and return the same URI. Deleting the
    // old URI after a successful rename would then delete the received file.
    val renamed =
        try {
          DocumentsContract.renameDocument(ctx.contentResolver, srcUri, finalName)
        } catch (_: Exception) {
          TSLog.w("renameFile", "Could not rename Taildrop file, falling back to copy")
          null
        }
    if (renamed != null) {
      notifyReceived(ctx, renamed.toString(), targetName, finalName)
      return renamed.toString()
    }

    // DocumentFile.length() conflates zero and unknown. A descriptor can distinguish them.
    val size =
        runCatching { lengthOfUri(ctx, srcUri) }.getOrNull()?.takeIf { it >= 0 }
            ?: source.length().takeIf { it > 0 }
    val dest =
        dir.createFile("application/octet-stream", finalName)?.regularFile()
            ?: throw IOException("Failed to create Taildrop destination")
    if (dest.uri == srcUri) throw IOException("Invalid Taildrop destination")

    try {
      ctx.contentResolver.openInputStream(srcUri).use { inp ->
        ctx.contentResolver.openOutputStream(dest.uri, "w").use { out ->
          if (inp == null || out == null) {
            throw IOException("Unable to open Taildrop copy streams")
          }
          val copied = inp.copyTo(out)
          if (size != null && copied != size) throw IOException("Incomplete Taildrop copy")
        }
      }
    } catch (e: Exception) {
      if (!runCatching { dest.isFile && dest.delete() }.getOrDefault(false)) {
        TSLog.w("renameFile", "Could not delete incomplete Taildrop destination")
      }
      throw IOException("Could not copy Taildrop file", e)
    }
    // A long copy can outlive a provider-side replacement. Never delete a directory.
    // The file has arrived, so a leftover partial must not fail the transfer.
    val deleted = runCatching {
      source.isFile && DocumentsContract.deleteDocument(ctx.contentResolver, srcUri)
    }
        .getOrDefault(false)
    if (!deleted) TSLog.w("renameFile", "Could not delete Taildrop partial")
    notifyReceived(ctx, dest.uri.toString(), targetName, finalName)
    return dest.uri.toString()
  }

  // Inline shares are saved like any other Taildrop file; they only get a richer notification
  // and an inbox entry on top. Anything unreadable or undecodable just stays a plain file.
  private fun notifyReceived(ctx: Context, uri: String, targetName: String, savedName: String) {
    runCatching {
      val pending = inlineShare(ctx, uri, targetName)
      if (pending == null) {
        TaildropNotifier.notifyFile(ctx, uri, savedName)
      } else {
        Notifier.appendInlineShare(pending)
        TaildropNotifier.notify(ctx, pending)
      }
    }
        .onFailure { TSLog.w("ShareFileHelper", "Failed to notify about received Taildrop file") }
  }

  private fun inlineShare(ctx: Context, uri: String, targetName: String): PendingInlineShare? {
    if (!InlineShare.matches(targetName)) return null
    val parsed = runCatching { uri.toUri() }.getOrNull() ?: return null
    val size = runCatching { lengthOfUri(ctx, parsed) }.getOrDefault(-1L)
    if (size > InlineShare.MAX_BYTES) {
      TSLog.w("ShareFileHelper", "Inline share too large to decode")
      return null
    }
    val bytes =
        runCatching {
          ctx.contentResolver.openInputStream(parsed)?.use { it.readPreview(InlineShare.MAX_BYTES) }
        }
            .onFailure { TSLog.w("ShareFileHelper", "Inline share read failed") }
            .getOrNull() ?: return null
    val share =
        InlineShare.decode(targetName, bytes)
            ?: run {
              TSLog.w("ShareFileHelper", "Inline share decode failed")
              return null
            }
    return PendingInlineShare(kind = share.kind, content = share.content, uri = uri)
  }

  private fun lengthOfUri(ctx: Context, uri: Uri): Long =
      ctx.contentResolver.openAssetFileDescriptor(uri, "r").use { it?.length ?: -1 }

  // The bridge supplies just a URI for rename and delete. Protect the document before
  // querying the provider for its name, then exclude other writers for that name too.
  private inline fun <T> withDocument(
      path: String,
      operation: (Context, DocumentFile, String) -> T,
  ): T {
    reserveDocument(path)
    try {
      val ctx = appContext ?: throw IOException("App context not initialized")
      val uri = path.toUri()
      if (uri.scheme != "content") throw IOException("Invalid Taildrop document")
      val doc =
          providerResult("Cannot resolve Taildrop document") {
                DocumentFile.fromSingleUri(ctx, uri)
              }
              .regularFile()
      val name = doc.name ?: throw IOException("Missing Taildrop file name")
      reserveName(name)
      try {
        return operation(ctx, doc, name)
      } finally {
        currentUri.remove(name)
      }
    } finally {
      busyDocuments.remove(path)
    }
  }

  @Throws(IOException::class)
  override fun deleteFile(uri: String): Unit =
      withDocument(uri.substringBeforeLast(RESTART)) { _, doc, name ->
        if (RESTART in uri) throw IOException("Cannot delete a Taildrop writer handle")
        if (!name.endsWith(".partial")) throw IOException("Not a Taildrop partial")
        // The upstream deletion queue retains only a basename for an hour. Re-listing a
        // different folder must not transfer that permission to another document.
        val expected = cleanupUri[name] ?: return@withDocument
        if (expected != uri) {
          cleanupUri.remove(name, expected)
          return@withDocument
        }
        if (!doc.delete()) throw IOException("Could not delete Taildrop partial")
        cleanupUri.remove(name, uri)
        resumeUri.remove(name, uri)
        writtenRestart.remove(uri)
      }

  @Throws(IOException::class)
  override fun getFileInfo(fileName: String): String {
    val context = appContext ?: throw IOException("app context not initialized")
    val file = findFile(context, fileName)
    val name = file.name ?: throw IOException("File name missing")
    val size = file.length()
    val modTime = file.lastModified()
    if (fileName.endsWith(".partial")) resumeUri[fileName] = file.uri.toString()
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
    val context = appContext ?: throw IOException("App context not initialized")
    val root = savedUri ?: return emptyArray()
    // App passes its absolute filesDir path until a SAF folder has been selected.
    if (root.startsWith('/')) return emptyArray()

    // DocumentFile.listFiles swallows provider errors. Go interprets an empty listing as
    // proof that a partial is gone and stops retrying its removal.
    try {
      val tree = root.toUri()
      val children =
          DocumentsContract.buildChildDocumentsUriUsingTree(
              tree,
              DocumentsContract.getTreeDocumentId(tree),
          )
      val columns =
          arrayOf(
              DocumentsContract.Document.COLUMN_DISPLAY_NAME,
              DocumentsContract.Document.COLUMN_MIME_TYPE,
              DocumentsContract.Document.COLUMN_DOCUMENT_ID,
          )
      val cursor =
          context.contentResolver.query(children, columns, null, null, null)
              ?: throw IOException("Could not query Taildrop folder")
      return cursor.use {
        val extras = it.extras
        if (
            extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                extras.containsKey(DocumentsContract.EXTRA_ERROR)
        ) {
          throw IOException("Incomplete Taildrop folder listing")
        }
        val index = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mime = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val id = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val names = mutableListOf<String>()
        while (it.moveToNext()) {
          val name = it.getString(index) ?: throw IOException("Missing Taildrop file name")
          if (!name.endsWith(suffix)) continue
          val type = it.getString(mime)
          if (type.isNullOrBlank() || type == DocumentsContract.Document.MIME_TYPE_DIR) continue
          // A full scan can enqueue stale partials. Remove rechecks a single name and
          // must never grant itself permission to delete a replacement during that check.
          if (suffix.isEmpty() && name.endsWith(".partial")) {
            val documentId = it.getString(id) ?: throw IOException("Missing Taildrop document ID")
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
            cleanupUri.putIfAbsent(name, uri.toString())
          }
          names.add(name)
        }
        names.toTypedArray()
      }
    } catch (e: RuntimeException) {
      throw IOException("Could not list Taildrop folder", e)
    }
  }

  @Throws(IOException::class)
  override fun listFilesJSON(suffix: String): String {
    val list = listPartialFiles(suffix)
    return org.json.JSONArray(list).toString()
  }

  @Throws(IOException::class)
  override fun openFileReader(name: String): libtailscale.InputStream {
    val context = appContext ?: throw IOException("app context not initialized")
    // Taildrop supplies the complete partial name, including the sending
    // device ID. Matching only ".partial" could resume another transfer.
    val file = findFile(context, name)
    val inStream =
        providerResult("Could not open Taildrop file for reading") {
          context.contentResolver.openInputStream(file.uri)
        }
    if (name.endsWith(".partial")) resumeUri[name] = file.uri.toString()
    return InputStreamAdapter(inStream)
  }

  // Publishes the root before waking waiters, so a resumed transfer never sees the old one.
  @Synchronized
  fun setUri(uri: String) {
    savedUri = uri
    directoryReady?.complete(Unit)
  }

  private class SeekableOutputStream(
      private val fos: FileOutputStream,
      private val pfd: ParcelFileDescriptor,
      private val path: String,
      val handle: String,
      private val onClose: () -> Unit,
  ) : OutputStream() {
    private var closed = false
    private var truncate = handle != path

    fun startWrite() {
      if (!truncate) return
      fos.channel.truncate(fos.channel.position())
      writtenRestart[path] = handle
      truncate = false
    }

    override fun write(b: Int) {
      startWrite()
      fos.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (len > 0) startWrite()
      fos.write(b, off, len)
    }

    @Synchronized
    override fun close() {
      if (closed) return
      closed = true
      try {
        pfd.use {
          fos.use { stream ->
            stream.flush()
            stream.fd.sync() // blocks until data + metadata are durable
          }
        }
      } finally {
        onClose()
      }
    }

    override fun flush() = fos.flush()
  }
}
