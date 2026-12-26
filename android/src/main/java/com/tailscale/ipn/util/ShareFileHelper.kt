// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.util

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.notifier.TaildropNotifier
import com.tailscale.ipn.ui.util.InputStreamAdapter
import com.tailscale.ipn.ui.util.OutputStreamAdapter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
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

  // Go opens a writer, fetches its handle, and only then checks for a duplicate.
  // Never hold this lock across a provider call. A previous winner may reclaim the
  // name from an idle retry until that retry actually starts writing.
  private class Reservation {
    var handle: String? = null
    val documents = mutableSetOf<Uri>()
    var exclusive = false
  }

  private val active = mutableMapOf<String, Reservation>()

  // Android's external storage provider may return different mounts (and
  // different device IDs) for "r" and "rw" on the very same document. Use
  // the writer's non-truncating view for every identity check and read.
  private const val DOCUMENT_MODE = "rw"

  // Only files created here are ours. SAF document IDs can be paths and can be
  // reused, so also compare the underlying open file before modifying it again.
  private data class FileVersion(
      val device: Long,
      val inode: Long,
      val modified: Long,
      val nanos: Long,
      val size: Long,
  )

  private fun fileVersion(fd: FileDescriptor): FileVersion =
      providerResult("Cannot identify Taildrop file") {
        val stat = Os.fstat(fd)
        // Indexing can update ctime after a successful sync without changing data.
        val nanos = if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L
        FileVersion(stat.st_dev, stat.st_ino, stat.st_mtime, nanos, stat.st_size)
      }

  private fun fileVersion(ctx: Context, uri: Uri): FileVersion =
      providerResult("Cannot check Taildrop file") {
        ctx.contentResolver.openFileDescriptor(uri, DOCUMENT_MODE)?.use {
          fileVersion(it.fileDescriptor)
        }
      }

  // A provider can keep the URI and every fstat field unchanged when the user
  // renames a document. Capture the name it actually assigned (including any
  // collision suffix) once, at creation. DocumentFile.name queries it anew.
  private class CreatedDocument(val file: DocumentFile) {
    val uri = file.uri
    val displayName =
        providerResult("Invalid Taildrop document name") {
          file.name?.takeIf {
            it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\u0000' !in it
          }
        }

    fun matches(expected: FileVersion, actual: FileVersion): Boolean =
        expected.inode != 0L &&
            expected == actual &&
            providerResult("Cannot check Taildrop document name") { file.name == displayName }

    fun matches(ctx: Context, expected: FileVersion): Boolean =
        matches(expected, fileVersion(ctx, uri))
  }

  private data class Partial(
      val tree: String,
      val document: CreatedDocument,
      val version: FileVersion,
      val idleSince: Long = SystemClock.elapsedRealtime(),
  ) {
    val uri
      get() = document.uri

    fun matches(ctx: Context): Boolean = document.matches(ctx, version)

    fun sameVersion(other: Partial): Boolean =
        document === other.document && version == other.version
  }

  private data class ClosedWriter(
      val name: String,
      val tree: String,
      val partial: Partial?,
      val length: Long,
  )

  // An interrupted body also closes successfully but never calls Rename. Retain
  // only bounded metadata, never a descriptor or stream. Eviction or process
  // death leaves uncertain files alone and forces a fresh transfer.
  private class IdleFiles<T> : LinkedHashMap<String, T>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>): Boolean = size > 256
  }

  private val partials = IdleFiles<Partial>()
  private val observed = IdleFiles<Partial>()
  private val closedWriters = IdleFiles<ClosedWriter>()

  private fun reserve(name: String, finalizing: Boolean = false): Reservation =
      synchronized(active) {
        val current = active[name]
        if (current != null && (!finalizing || current.exclusive)) {
          throw IOException("Taildrop file is in use")
        }
        Reservation().also {
          it.exclusive = finalizing
          active[name] = it
        }
      }

  private fun claim(name: String, reservation: Reservation) {
    synchronized(active) {
      if (active[name] !== reservation) throw IOException("Taildrop transfer superseded")
      reservation.exclusive = true
    }
  }

  private fun claimDocument(name: String, document: CreatedDocument) {
    val uri = document.uri
    synchronized(active) {
      // Even createFile can hand a retry the renamed, still-empty original.
      if (
          active.any { it.key != name && uri in it.value.documents } ||
              partials.any { (key, partial) ->
                partial.uri == uri &&
                    (key != name || partial.document.displayName != document.displayName)
              }
      ) {
        throw IOException("Taildrop document is in use")
      }
      active.getValue(name).documents.add(uri)
    }
  }

  private fun root(ctx: Context, tree: String): DocumentFile =
      providerResult("Invalid Taildrop directory") { DocumentFile.fromTreeUri(ctx, tree.toUri()) }

  private fun DocumentFile.regularFile(): DocumentFile {
    if (!isFile) throw IOException("Not a regular Taildrop file")
    return this
  }

  private fun ownedPartial(name: String): Partial {
    val partial = synchronized(active) { partials[name] }
    if (partial == null || partial.tree != savedUri) {
      throw IOException("Taildrop partial not found")
    }
    return partial
  }

  private fun createPartial(ctx: Context, tree: String, name: String): CreatedDocument {
    val dir = root(ctx, tree)
    val existing = dir.findFile(name)
    // An identically named file, even an empty one, may belong to the user.
    val actual = if (existing == null) name else "${UUID.randomUUID()}.partial"
    val created =
        dir.createFile("application/octet-stream", actual)?.regularFile()
            ?: throw IOException("Failed to create Taildrop file")
    if (created.uri == existing?.uri) throw IOException("Taildrop file already exists")
    return CreatedDocument(created)
  }

  private class OpenFile(
      val document: CreatedDocument,
      private val descriptor: ParcelFileDescriptor,
  ) : Closeable {
    val output = FileOutputStream(descriptor.fileDescriptor)
    var finished: FileVersion? = null
      private set

    override fun close() {
      descriptor.use {
        output.use { stream ->
          stream.flush()
          stream.fd.sync()
          finished = fileVersion(stream.fd)
        }
      }
    }
  }

  private fun openPartial(
      ctx: Context,
      tree: String,
      name: String,
      previous: Partial?,
      offset: Long,
  ): OpenFile {
    val document = previous?.document ?: createPartial(ctx, tree, name)
    claimDocument(name, document)
    return openWriterFD(ctx, document, previous?.version, offset)
  }

  private fun openWriterFD(
      ctx: Context,
      document: CreatedDocument,
      expected: FileVersion?,
      offset: Long,
  ): OpenFile {
    val pfd =
        providerResult("Failed to open Taildrop file descriptor") {
          ctx.contentResolver.openFileDescriptor(document.uri, DOCUMENT_MODE)
        }
    try {
      val actual = fileVersion(pfd.fileDescriptor)
      val valid = if (expected == null) actual.size == 0L else document.matches(expected, actual)
      if (!valid || actual.inode == 0L) {
        throw IOException("Taildrop partial changed before write")
      }
      if (offset > actual.size) throw IOException("Resume offset exceeds partial file length")
      return OpenFile(document, pfd).also {
        it.output.channel.position(offset)
        if (actual.size > offset) it.output.channel.truncate(offset)
      }
    } catch (e: Exception) {
      pfd.close()
      throw e
    }
  }

  @Throws(IOException::class)
  override fun openFileWriter(fileName: String, offset: Long): libtailscale.OutputStream {
    val ctx = appContext ?: throw IOException("App context not initialized")
    if (offset < 0) throw IOException("Invalid Taildrop resume offset")
    val reservation = reserve(fileName)
    try {
      runBlocking { waitUntilTaildropDirReady() }
      val tree = savedUri ?: throw IOException("No Taildrop directory")
      val owned = synchronized(active) { partials[fileName] }
      val previous =
          try {
            owned?.takeIf { it.tree == tree && it.matches(ctx) }
          } catch (_: IOException) {
            // A missing file must not prevent a new transfer at offset zero.
            null
          }
      if (offset > 0) {
        // The sender calculated this offset against a particular file. Another
        // upload may have replaced it since the last stat or checksum request.
        val checked = synchronized(active) { observed[fileName] }
        if (
            previous == null ||
                offset > previous.version.size ||
                (checked != null && !previous.sameVersion(checked))
        ) {
          throw IOException("Cannot resume Taildrop partial")
        }
      }

      // Reopening a closed writer could be either a retry or a duplicate. Defer
      // its writable descriptor (including truncation) to the first write, or
      // to Rename if Go accepts an empty body.
      val fresh =
          if (owned == null) {
            claim(fileName, reservation)
            openPartial(ctx, tree, fileName, null, 0)
          } else null
      val path = fresh?.document?.uri ?: previous?.uri ?: tree
      val handle = "$path#waymesh-writer=${UUID.randomUUID()}"
      synchronized(active) {
        if (active[fileName] !== reservation) throw IOException("Taildrop transfer superseded")
        reservation.handle = handle
      }
      return OutputStreamAdapter(
          Writer(ctx, tree, fileName, previous, offset, reservation, handle, fresh),
      )
    } catch (e: Exception) {
      synchronized(active) { active.remove(fileName, reservation) }
      throw e
    }
  }

  @Throws(IOException::class)
  override fun getFileURI(fileName: String): String =
      synchronized(active) {
        active[fileName]?.let {
          return it.handle ?: throw IOException("Taildrop file is in use")
        }
        partials[fileName]?.takeIf { it.tree == savedUri }?.uri?.toString()
            ?: throw IOException("Taildrop partial not found")
      }

  @Throws(IOException::class)
  override fun renameFile(oldPath: String, targetName: String): String {
    val ctx = appContext ?: throw IOException("App context not initialized")
    val writer: ClosedWriter
    val reservation: Reservation
    synchronized(active) {
      writer = closedWriters[oldPath] ?: throw IOException("Unknown Taildrop writer")
      reservation = reserve(writer.name, finalizing = true)
      closedWriters.values.removeAll { it.name == writer.name }
    }
    try {
      var partial = writer.partial
      if (partial == null || partial.version.size != writer.length) {
        // Only a successful empty retry can reach here. Honor its own offset.
        val file = openPartial(ctx, writer.tree, writer.name, partial, writer.length)
        file.close()
        partial = Partial(writer.tree, file.document, checkNotNull(file.finished))
        synchronized(active) { partials[writer.name] = partial }
      }
      if (partial.version.size != writer.length) {
        throw IOException("Taildrop partial changed before rename")
      }
      claimDocument(writer.name, partial.document)
      val result = finishFile(ctx, partial, targetName, writer)
      synchronized(active) {
        partials.remove(writer.name)
        observed.remove(writer.name)
      }
      return result
    } finally {
      synchronized(active) { active.remove(writer.name, reservation) }
    }
  }

  private fun finishFile(
      ctx: Context,
      partial: Partial,
      targetName: String,
      writer: ClosedWriter,
  ): String {
    val srcUri = partial.uri
    val source = partial.document.file.regularFile()
    val dir = root(ctx, partial.tree)

    // Even an empty destination can be a user's file.
    val existing = dir.findFile(targetName)
    val finalName = if (existing == null) targetName else generateNewFilename(targetName)
    if (!partial.matches(ctx)) throw IOException("Taildrop partial changed before rename")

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

    val dest =
        dir.createFile("application/octet-stream", finalName)?.regularFile()
            ?: throw IOException("Failed to create Taildrop destination")
    if (dest.uri == srcUri || dest.uri == existing?.uri) {
      throw IOException("Invalid Taildrop destination")
    }

    val destination = CreatedDocument(dest)
    claimDocument(writer.name, destination)
    val empty = fileVersion(ctx, dest.uri)
    if (empty.size != 0L) throw IOException("Taildrop destination is not empty")
    var output: OpenFile? = null
    try {
      partial.openReader(ctx).use { input ->
        // "w" may truncate a replacement on open. Verify the actual writable
        // descriptor against the newly created file before copying any bytes.
        val target = openWriterFD(ctx, destination, empty, 0)
        output = target
        target.use {
          if (input.copyTo(it.output) != writer.length)
              throw IOException("Incomplete Taildrop copy")
        }
        // Check what the provider actually kept before removing the source.
        val saved = checkNotNull(target.finished)
        if (saved.size != writer.length || !destination.matches(ctx, saved)) {
          throw IOException("Incomplete Taildrop destination")
        }
      }
    } catch (e: Exception) {
      // If the destination changed after close, even cleanup could destroy
      // someone else's file. Leave both documents in that case.
      val lastKnown = output?.finished ?: empty
      val removed = runCatching {
        dest.isFile && destination.matches(ctx, lastKnown) && dest.delete()
      }
          .getOrDefault(false)
      if (!removed) {
        TSLog.w("renameFile", "Could not delete incomplete Taildrop destination")
      }
      throw IOException("Could not copy Taildrop file", e)
    }
    // A long copy can outlive a provider-side replacement. Never delete a directory.
    // The file has arrived, so a leftover partial must not fail the transfer.
    val deleted = runCatching {
      source.isFile &&
          partial.matches(ctx) &&
          DocumentsContract.deleteDocument(ctx.contentResolver, srcUri)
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

  // The Go deleter queues just a basename. Its old timer may survive a successful
  // retry, and another attempt can now own the same name in another folder.
  private const val CLEANUP_DELAY_MS = 60 * 60 * 1000L

  @Throws(IOException::class)
  override fun deleteFile(uri: String) {
    val ctx = appContext ?: throw IOException("App context not initialized")
    if (uri.toUri().scheme != "content") throw IOException("Invalid Taildrop document")
    if ("#waymesh-writer=" in uri) throw IOException("Cannot delete a Taildrop writer handle")
    val name: String
    val partial: Partial
    val reservation: Reservation
    synchronized(active) {
      val entry = partials.entries.firstOrNull { it.value.uri.toString() == uri } ?: return
      name = entry.key
      partial = entry.value
      if (partial.tree != savedUri || !name.endsWith(".partial")) return
      // An early error tells Go to retry in an hour instead of discarding the timer.
      if (SystemClock.elapsedRealtime() - partial.idleSince < CLEANUP_DELAY_MS) {
        throw IOException("Taildrop partial still eligible for resume")
      }
      reservation = reserve(name)
      reservation.exclusive = true
      reservation.documents.add(partial.uri)
    }
    try {
      val doc = partial.document.file.regularFile()
      if (
          partial.document.displayName.endsWith(".partial") && partial.matches(ctx) && !doc.delete()
      ) {
        throw IOException("Could not delete Taildrop partial")
      }
      synchronized(active) {
        partials.remove(name)
        observed.remove(name)
        closedWriters.values.removeAll { it.name == name }
      }
    } finally {
      synchronized(active) { active.remove(name, reservation) }
    }
  }

  @Throws(IOException::class)
  override fun getFileInfo(fileName: String): String {
    val context = appContext ?: throw IOException("App context not initialized")
    val partial = ownedPartial(fileName)
    val modTime = partial.document.file.regularFile().lastModified()
    if (!partial.matches(context)) throw IOException("Taildrop partial changed before stat")
    val size = partial.version.size
    synchronized(active) { observed[fileName] = partial }
    return """{"name":${JSONObject.quote(fileName)},"size":$size,"modTime":$modTime}"""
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
        // Both cold-start cleanup and ordinary resume requests use this full
        // listing. Neither one establishes ownership of a user's .partial file.
        val known =
            synchronized(active) {
              partials.entries
                  .filter { entry -> entry.value.tree == root }
                  .associate { (name, partial) ->
                    (partial.uri.toString() to partial.document.displayName) to name
                  }
            }
        val names = mutableListOf<String>()
        while (it.moveToNext()) {
          val displayName = it.getString(index) ?: throw IOException("Missing Taildrop file name")
          val type = it.getString(mime)
          if (type.isNullOrBlank() || type == DocumentsContract.Document.MIME_TYPE_DIR) continue
          if (!displayName.endsWith(".partial")) {
            if (displayName.endsWith(suffix)) names.add(displayName)
            continue
          }
          val documentId = it.getString(id) ?: throw IOException("Missing Taildrop document ID")
          val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
          val name = known[uri.toString() to displayName] ?: continue
          if (name.endsWith(suffix)) names.add(name)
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
    val file = ownedPartial(name)
    val stream = file.openReader(context)
    synchronized(active) { observed[name] = file }
    return InputStreamAdapter(stream)
  }

  private fun Partial.openReader(ctx: Context): InputStream {
    val pfd =
        providerResult("Could not open Taildrop file for reading") {
          ctx.contentResolver.openFileDescriptor(uri, DOCUMENT_MODE)
        }
    try {
      // Hash or copy the same descriptor we checked. Opening the URI again
      // could expose the contents of a replacement to the sender.
      if (!document.matches(version, fileVersion(pfd.fileDescriptor))) {
        throw IOException("Taildrop partial changed before read")
      }
      return ParcelFileDescriptor.AutoCloseInputStream(pfd)
    } catch (e: Exception) {
      pfd.close()
      throw e
    }
  }

  // Publishes the root before waking waiters, so a resumed transfer never sees the old one.
  @Synchronized
  fun setUri(uri: String) {
    savedUri = uri
    directoryReady?.complete(Unit)
  }

  private class Writer(
      private val ctx: Context,
      private val tree: String,
      private val name: String,
      private val previous: Partial?,
      private val offset: Long,
      private val reservation: Reservation,
      private val handle: String,
      private var file: OpenFile?,
  ) : OutputStream() {
    private var length = offset
    private var failed = false
    private var closed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
      if (closed || failed) throw IOException("Taildrop writer is closed")
      if (len == 0) return
      try {
        if (file == null) {
          claim(name, reservation)
          file = openPartial(ctx, tree, name, previous, offset)
        }
        checkNotNull(file).output.write(b, off, len)
        length += len
      } catch (e: Exception) {
        failed = true
        throw e
      }
    }

    @Synchronized
    override fun close() {
      if (closed) return
      closed = true
      val opened = file
      var complete = false
      try {
        opened?.close()
        if (opened != null && opened.finished?.size != length) {
          throw IOException("Incomplete Taildrop write")
        }
        complete = !failed
      } finally {
        synchronized(active) {
          if (active.remove(name, reservation)) {
            var partial = previous
            if (opened != null) {
              // No older attempt can finalize bytes changed by this writer.
              closedWriters.values.removeAll { it.name == name }
              partials.remove(name)
              partial =
                  opened.finished
                      ?.takeIf { !failed && it.size == length }
                      ?.let { Partial(tree, opened.document, it) }
              if (partial != null) partials[name] = partial
            } else if (partial != null && complete) {
              // An empty resume may still be about to rename. Its older timer
              // cannot run between this close and that rename.
              partials[name] = partial.copy(idleSince = SystemClock.elapsedRealtime())
            }
            if (complete) closedWriters[handle] = ClosedWriter(name, tree, partial, length)
          }
        }
      }
    }
  }
}
