// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.MockedStatic
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class ShareFileHelperTest {
  @get:Rule val files = TemporaryFolder()

  private val internalDir = "/data/user/0/com.tailscale.ipn/files"
  private val authority = "com.android.externalstorage.documents"
  private val pickedDir = "content://$authority/tree/primary%3ADownload"
  private val otherDir = "content://$authority/tree/primary%3AOther"
  private val tree = fakeUri(pickedDir)
  private val src = fakeUri("$pickedDir/document/a.partial")
  private val replacement = fakeUri("$otherDir/document/a.partial")
  private val otherTree = fakeUri(otherDir)
  private val children = fakeUri("$pickedDir/document/primary%3ADownload/children")
  private val otherChildren = fakeUri("$otherDir/document/primary%3AOther/children")
  private val resolver = mock<ContentResolver>()
  private val ctx = mock<Context> { on { contentResolver } doReturn resolver }
  private val partial = regularFile(src)
  private val otherPartial = regularFile(replacement)
  private val dir =
      mock<DocumentFile> {
        on { exists() } doReturn true
        on { canWrite() } doReturn true
        on { findFile("a.partial") } doReturn partial
      }
  private val other =
      mock<DocumentFile> {
        on { exists() } doReturn true
        on { canWrite() } doReturn true
        on { findFile("a.partial") } doReturn otherPartial
      }
  private val log = mock<TSLog.LibtailscaleWrapper>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  @Test(timeout = 10_000)
  fun transferWaitingForDirectoryUsesPickedDirectory() =
      withHelper(internalDir) {
        whenever(dir.findFile("a.partial")).thenReturn(null)
        whenever(dir.createFile("application/octet-stream", "a.partial")).thenReturn(partial)
        withDescriptor {
          // Static mocks are thread-local. Only the picker runs on another thread.
          var rootAtWake: Any? = null
          val picker = scope.async {
            try {
              withTimeout(5_000) { ShareFileHelper.observeTaildropPrompt().first() }
              // Completion handlers run inside complete(), so this sees the root at wake-up.
              (getStatic("directoryReady") as Job).invokeOnCompletion {
                rootAtWake = getStatic("savedUri")
              }
              ShareFileHelper.setUri(pickedDir)
            } catch (failure: Throwable) {
              ShareFileHelper.cancelDirectoryPicker()
              throw failure
            }
          }

          val result = runCatching { ShareFileHelper.openFileWriter("a.partial", 0).close() }
          runBlocking { picker.await() }
          result.getOrThrow()
          assertEquals(pickedDir, rootAtWake)
        }
      }

  @Test
  fun timingOutTheSharedPickerReleasesLaterWaiters() =
      withHelper(internalDir) {
        runTest {
          val first = async { runCatching { ShareFileHelper.waitUntilTaildropDirReady() } }
          advanceTimeBy(60_000)
          val second = async { runCatching { ShareFileHelper.waitUntilTaildropDirReady() } }
          advanceTimeBy(60_000)
          runCurrent()
          assertTrue(first.await().exceptionOrNull() is IOException)
          assertTrue("The later waiter was detached from the picker", second.isCompleted)
          assertTrue(second.await().exceptionOrNull() is IOException)
        }
      }

  @Test
  fun resumePastEndOfDescriptorFailsWithoutChangingThePartial() = withHelper {
    // Metadata can be stale by the time the transfer opens the descriptor.
    whenever(partial.length()).thenReturn(100L)
    withDescriptor("abc") { file ->
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 4) }
      assertEquals("abc", file.readText())

      // The failed open must not leave a pending URI that blocks a legitimate retry.
      val writer = ShareFileHelper.openFileWriter("a.partial", 3)
      try {
        assertEquals(1L, writer.write("d".toByteArray()))
      } finally {
        writer.close()
      }
      assertEquals("abcd", file.readText())
    }
  }

  @Test
  fun missingPartialCannotBeResumed() = withHelper {
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("missing.partial", 1) }
    verify(dir, never()).createFile(any(), any())
  }

  @Test
  fun hashOfOnePartialCannotResumeAnotherOfTheSameLength() = withHelper {
    whenever(resolver.openInputStream(src)).thenReturn("abc".byteInputStream())
    whenever(resolver.openInputStream(replacement)).thenReturn("xyz".byteInputStream())
    assertEquals("abc", readPartial())
    ShareFileHelper.setUri(otherDir)

    withDescriptor("xyz", replacement) { file ->
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 3) }
      verify(resolver, never()).openFileDescriptor(replacement, "rw")
      assertEquals("xyz", file.readText())

      // Recomputing the checksums in the new folder enables a valid retry.
      assertEquals("xyz", readPartial())
      val writer = ShareFileHelper.openFileWriter("a.partial", 3)
      try {
        assertEquals(1L, writer.write("d".toByteArray()))
      } finally {
        writer.close()
      }
      assertEquals("xyzd", file.readText())
    }
  }

  @Test
  fun statCannotBeUsedToResumeAReplacementInTheSameFolder() = withHelper {
    mockStatic(org.json.JSONObject::class.java).use { ShareFileHelper.getFileInfo("a.partial") }
    val replacement = fakeUri("$pickedDir/document/new-partial")
    val newFile = regularFile(replacement)
    whenever(dir.findFile("a.partial")).thenReturn(newFile)
    withDescriptor("xyz", replacement) {
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 3) }
      verify(resolver, never()).openFileDescriptor(replacement, "rw")
    }
  }

  @Test
  fun writerSurvivesDuplicateAndCleanupAfterUriHandoff() = withHelper {
    withDescriptor { file ->
      val writer = ShareFileHelper.openFileWriter("a.partial", 0)
      try {
        val uri = ShareFileHelper.getFileURI("a.partial")
        assertEquals(3L, writer.write("abc".toByteArray()))
        assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
        assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(uri) }
        verify(partial, never()).delete()
        assertEquals("abc", file.readText())
        assertEquals(1L, writer.write("d".toByteArray()))
      } finally {
        writer.close()
      }
      assertEquals("abcd", file.readText())
    }
  }

  @Test
  fun duplicateOpeningAfterCloseCannotShortenTheWinnersFile() =
      finishAfterSecondOpen("abcd", 0, firstWins = true, expected = "abcd")

  @Test
  fun emptyRetryCanReplaceAFailedTransferAtTheSameOffset() =
      finishAfterSecondOpen("abcd", 0, firstWins = false, expected = "")

  @Test
  fun duplicateResumeCannotShortenTheWinnersFile() =
      finishAfterSecondOpen("abcd", 2, firstWins = true, expected = "abcd")

  @Test
  fun emptyResumedRetryCompletesAtTheRequestedOffset() =
      finishAfterSecondOpen("abcd", 2, firstWins = false, expected = "ab")

  @Test
  fun emptyWinnerKeepsItsOwnOffsetDespiteALaterDuplicate() =
      finishAfterSecondOpen("", 2, firstWins = true, expected = "")

  private fun finishAfterSecondOpen(
      data: String,
      offset: Long,
      firstWins: Boolean,
      expected: String,
  ) = withHelper { contract ->
    val file = files.newFile().apply { writeText("original") }
    val owners = mutableListOf<RandomAccessFile>()
    whenever(resolver.openFileDescriptor(src, "rw")).thenAnswer {
      val owner = RandomAccessFile(file, "rw")
      owners.add(owner)
      mock<ParcelFileDescriptor> { on { fileDescriptor } doReturn owner.fd }
    }
    fun attempt(at: Long, body: String): String {
      val writer = ShareFileHelper.openFileWriter("a.partial", at)
      val uri = ShareFileHelper.getFileURI("a.partial")
      try {
        if (body.isNotEmpty()) assertEquals(body.length.toLong(), writer.write(body.toByteArray()))
      } finally {
        writer.close()
      }
      return uri
    }
    try {
      // Go opens a duplicate before rejecting it. Only the successful request calls rename.
      val first = attempt(0, data)
      val second = attempt(offset, "")
      assertEquals(data.ifEmpty { "original" }, file.readText())
      contract
          .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
          .thenReturn(src)
      withNotificationFailure {
        val result = ShareFileHelper.renameFile(if (firstWins) first else second, "a.pdf")
        assertEquals(src.toString(), result)
      }
      assertEquals(expected, file.readText())
    } finally {
      owners.forEach { it.close() }
    }
  }

  @Test
  fun providerErrorsSentToGoDoNotIncludeTheDocumentPath() = withHelper {
    val failure = SecurityException("Access denied for $src")
    whenever(resolver.openFileDescriptor(src, "rw")).thenThrow(failure)
    whenever(resolver.openInputStream(src)).thenThrow(failure)
    val write =
        assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
    val read = assertThrows(IOException::class.java) { ShareFileHelper.openFileReader("a.partial") }
    for (error in listOf(write, read)) {
      assertFalse(error.message.orEmpty().contains(pickedDir))
      assertFalse(error.message.orEmpty().contains("a.partial"))
    }
    ShareFileHelper.setUri(internalDir)
    val stat = assertThrows(IOException::class.java) { ShareFileHelper.getFileInfo("a.partial") }
    assertFalse(stat.message.orEmpty().contains(internalDir))
  }

  @Test
  fun changingFoldersBetweenBridgeCallsKeepsTheOpenedDocument() = withHelper {
    withDescriptor {
      val writer = ShareFileHelper.openFileWriter("a.partial", 0)
      try {
        ShareFileHelper.setUri(otherDir)
        assertEquals(src.toString(), ShareFileHelper.getFileURI("a.partial"))
      } finally {
        writer.close()
      }
    }
    // Only the writer's lookup was pinned. A fresh lookup uses the new folder.
    assertEquals(replacement.toString(), ShareFileHelper.getFileURI("a.partial"))
  }

  @Test
  fun delayedCleanupNeverFollowsAFailedUploadIntoAnotherFolder() = withHelper {
    withDescriptor {
      val writer = ShareFileHelper.openFileWriter("a.partial", 0)
      ShareFileHelper.getFileURI("a.partial")
      writer.close() // A failed receive closes the writer without renaming.
    }
    ShareFileHelper.setUri(otherDir)
    listOnePartial(otherChildren, "a.partial")
    withDescriptor("new", replacement) { file ->
      val writer = ShareFileHelper.openFileWriter("a.partial", 3)
      try {
        // Maintenance can run between OpenFileWriter and GetFileURI.
        val uri = ShareFileHelper.getFileURI("a.partial")
        assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(uri) }
        ShareFileHelper.setUri(pickedDir)
        assertEquals(replacement.toString(), ShareFileHelper.getFileURI("a.partial"))
        assertEquals(1L, writer.write("!".toByteArray()))
      } finally {
        writer.close()
      }
      assertEquals("new!", file.readText())
    }
    ShareFileHelper.setUri(otherDir)
    ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    verify(otherPartial, never()).delete()
    verify(partial, never()).delete()
  }

  @Test
  fun coldStartCleanupIsBoundToTheFirstListedPartial() = withHelper {
    listOnePartial(children)
    ShareFileHelper.setUri(otherDir)
    listOnePartial(otherChildren)
    ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    verify(otherPartial, never()).delete()
  }

  @Test
  fun staleCleanupAfterSuccessfulRetryCannotClaimAReplacement() = withHelper { contract ->
    listOnePartial(children)
    withDescriptor {
      val writer = ShareFileHelper.openFileWriter("a.partial", 0)
      val uri = ShareFileHelper.getFileURI("a.partial")
      writer.close()
      contract
          .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
          .thenReturn(src)
      withNotificationFailure { ShareFileHelper.renameFile(uri, "a.pdf") }
    }

    ShareFileHelper.setUri(otherDir)
    listOnePartial(otherChildren, "a.partial")
    ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    verify(otherPartial, never()).delete()
  }

  @Test
  fun cleanupRemovesAnIdleKnownPartial() = withHelper {
    listOnePartial(children)
    whenever(partial.delete()).thenReturn(true)
    ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    verify(partial).delete()
  }

  @Test
  fun activeRenameBlocksDuplicateWriterAndDeletion() = withHelper { contract ->
    whenever(partial.name).thenAnswer {
      // Even the first provider query can block before the name is known.
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
      assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(src.toString()) }
      verify(resolver, never()).openFileDescriptor(any(), any())
      "a.partial"
    }
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenAnswer {
          assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
          assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(src.toString()) }
          verify(partial, never()).delete()
          verify(resolver, never()).openFileDescriptor(any(), any())
          src
        }
    withNotificationFailure {
      assertEquals(src.toString(), ShareFileHelper.renameFile(src.toString(), "a.pdf"))
    }
  }

  @Test
  fun failedCloseReleasesThePartialForImmediateRetry() = withHelper {
    withDescriptor {
      val pfd = checkNotNull(resolver.openFileDescriptor(src, "rw"))
      doThrow(IOException("provider close failed")).whenever(pfd).close()
      val writer = ShareFileHelper.openFileWriter("a.partial", 0)
      assertEquals(src.toString(), ShareFileHelper.getFileURI("a.partial"))
      assertEquals(3L, writer.write("abc".toByteArray()))
      assertThrows(IOException::class.java) { writer.close() }
    }
    withDescriptor("abc") { file ->
      val retry = ShareFileHelper.openFileWriter("a.partial", 3)
      try {
        assertEquals(1L, retry.write("d".toByteArray()))
      } finally {
        retry.close()
      }
      assertEquals("abcd", file.readText())
    }
  }

  @Test
  fun emptyDestinationIsPreservedEvenWhenTheProviderRenamesInPlace() = withHelper { contract ->
    val existingUri = fakeUri("$pickedDir/document/a.pdf")
    val existing = mock<DocumentFile> { on { uri } doReturn existingUri }
    val empty = mock<AssetFileDescriptor> { on { length } doReturn 0L }
    whenever(dir.findFile("a.pdf")).thenReturn(existing)
    whenever(resolver.openAssetFileDescriptor(existingUri, "r")).thenReturn(empty)
    var finalName = ""
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(any(), any(), any()) }
        .thenAnswer {
          finalName = it.getArgument(2)
          src
        }

    withNotificationFailure {
      assertEquals(src.toString(), ShareFileHelper.renameFile(src.toString(), "a.pdf"))
    }
    assertTrue(finalName.startsWith("a-") && finalName.endsWith(".pdf"))
    verify(existing, never()).delete()
    verify(dir, never()).createFile(any(), any())
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun copyFallbackAfterFolderChangeStaysInTheOriginalTreeAndReportsFailedCleanup() =
      withHelper { contract ->
        val destUri = fakeUri("$pickedDir/document/a.pdf")
        val dest = regularFile(destUri)
        val saved = ByteArrayOutputStream()
        whenever(resolver.openInputStream(src)).thenReturn("data".byteInputStream())
        whenever(resolver.openOutputStream(destUri, "w")).thenReturn(saved)
        whenever(dir.createFile("application/octet-stream", "a.pdf")).thenReturn(dest)
        contract
            .`when`<Uri> { DocumentsContract.renameDocument(any(), any(), any()) }
            .thenThrow(
                UnsupportedOperationException(
                    "Rename not supported for $pickedDir/document/a.partial",
                ),
            )
        contract
            .`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }
            .thenReturn(false)

        ShareFileHelper.setUri(otherDir)
        withNotificationFailure {
          assertEquals(destUri.toString(), ShareFileHelper.renameFile(src.toString(), "a.pdf"))
        }
        assertEquals("data", saved.toString())
        verify(dir).findFile("a.pdf")
        verifyNoInteractions(other)
        contract.verify { DocumentsContract.deleteDocument(resolver, src) }
        verify(log).sendLog("renameFile", "Could not rename Taildrop file, falling back to copy")
        verify(log).sendLog("renameFile", "Could not delete Taildrop partial")
      }

  @Test
  fun shortFallbackCopyOnlyDeletesTheIncompleteDestination() = withHelper { contract ->
    val dest = copyTarget(4, "ab")
    whenever(dest.delete()).thenReturn(true)
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(src.toString(), "a.pdf") }
    verify(dest).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    verifyNoInteractions(log)
  }

  @Test
  fun shortCopyUsesDocumentSizeWhenTheDescriptorHasNoLength() = withHelper { contract ->
    val dest = copyTarget(-1, "ab")
    whenever(partial.length()).thenReturn(4L)
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(src.toString(), "a.pdf") }
    verify(dest).delete()
    verify(log).sendLog("renameFile", "Could not delete incomplete Taildrop destination")
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun emptyFallbackCopyIsComplete() = withHelper { contract ->
    val dest = copyTarget(0, "")
    contract.`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }.thenReturn(true)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(src.toString(), "a.pdf"))
    }
    verify(dest, never()).delete()
    contract.verify { DocumentsContract.deleteDocument(resolver, src) }
  }

  @Test
  fun fallbackDoesNotDeleteADirectoryThatReplacedTheSource() = withHelper { contract ->
    val dest = copyTarget(4, "data")
    whenever(partial.isFile).thenReturn(true, false)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(src.toString(), "a.pdf"))
    }
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    verify(log).sendLog("renameFile", "Could not delete Taildrop partial")
  }

  @Test
  fun preselectionAndEmptyDirectoriesHaveNoFiles() =
      withHelper(internalDir) {
        assertTrue(ShareFileHelper.listPartialFiles("").isEmpty())
        verifyNoInteractions(resolver)
        ShareFileHelper.setUri(pickedDir)
        val cursor = listing()
        assertTrue(ShareFileHelper.listPartialFiles("").isEmpty())
        verify(cursor).close()
      }

  @Test
  fun listingFiltersBySuffixAndClosesTheCursor() = withHelper {
    val cursor = listing()
    whenever(cursor.moveToNext()).thenReturn(true, true, false)
    whenever(cursor.getString(0)).thenReturn("a.pdf", "a.partial")
    assertEquals(listOf("a.partial"), ShareFileHelper.listPartialFiles(".partial").toList())
    verify(cursor).close()
  }

  @Test
  fun listingExcludesDirectoriesAndUnknownTypesEvenIfTheirNamesMatch() = withHelper {
    val cursor = listing()
    whenever(cursor.moveToNext()).thenReturn(true, true, true, false)
    whenever(cursor.getString(0)).thenReturn("archive.partial", "unknown.partial", "a.partial")
    whenever(cursor.getString(1))
        .thenReturn(DocumentsContract.Document.MIME_TYPE_DIR, null, "application/octet-stream")
    assertEquals(listOf("a.partial"), ShareFileHelper.listPartialFiles("").toList())
    verify(cursor).close()
  }

  @Test
  fun directoryOrUnknownDocumentCannotBeWrittenOrDeleted() = withHelper {
    whenever(partial.isFile).thenReturn(false)
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
    assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(src.toString()) }
    verify(partial, never()).delete()
    verify(resolver, never()).openFileDescriptor(any(), any())
  }

  @Test
  fun cleanupRejectsLocalPaths() = withHelper {
    val file = files.newFile()
    assertThrows(IOException::class.java) { ShareFileHelper.deleteFile("file://${file.path}") }
    assertTrue(file.exists())
  }

  @Test
  fun failedOrIncompleteProviderQueriesAreNotEmptyListings() = withHelper {
    assertThrows(IOException::class.java) { ShareFileHelper.listFilesJSON("") }
    val extras = mock<Bundle> { on { getBoolean(DocumentsContract.EXTRA_LOADING) } doReturn true }
    val cursor = listing(extras)
    assertThrows(IOException::class.java) { ShareFileHelper.listFilesJSON("") }
    verify(cursor).close()
    whenever(queryChildren()).thenThrow(SecurityException("Access revoked for $pickedDir"))
    val error = assertThrows(IOException::class.java) { ShareFileHelper.listFilesJSON("") }
    assertTrue(error.cause is SecurityException)
  }

  private fun withNotificationFailure(test: () -> Unit) {
    // Fail while TaildropNotifier is preparing the notification's tap intent.
    mockConstruction(Intent::class.java) { _, _ ->
          throw SecurityException("Cannot notify about $pickedDir/document/a.pdf")
        }
        .use { test() }
    verify(log).sendLog("ShareFileHelper", "Failed to notify about received Taildrop file")
  }

  private fun regularFile(location: Uri): DocumentFile = mock {
    on { uri } doReturn location
    on { isFile } doReturn true
    on { name } doReturn "a.partial"
  }

  private fun readPartial(): String {
    val reader = ShareFileHelper.openFileReader("a.partial")
    return try {
      checkNotNull(reader.read()).decodeToString()
    } finally {
      reader.close()
    }
  }

  private fun copyTarget(size: Long, contents: String): DocumentFile {
    val destUri = fakeUri("$pickedDir/document/a.pdf")
    val dest = regularFile(destUri)
    val afd = mock<AssetFileDescriptor> { on { length } doReturn size }
    whenever(resolver.openAssetFileDescriptor(src, "r")).thenReturn(afd)
    whenever(resolver.openInputStream(src)).thenReturn(contents.byteInputStream())
    whenever(resolver.openOutputStream(destUri, "w")).thenReturn(ByteArrayOutputStream())
    whenever(dir.createFile("application/octet-stream", "a.pdf")).thenReturn(dest)
    return dest
  }

  private fun listOnePartial(location: Uri, suffix: String = "") {
    val cursor = listing(location = location)
    whenever(cursor.moveToNext()).thenReturn(true, false)
    whenever(cursor.getString(0)).thenReturn("a.partial")
    assertEquals(listOf("a.partial"), ShareFileHelper.listPartialFiles(suffix).toList())
  }

  private fun queryChildren(location: Uri = children): Cursor? =
      resolver.query(
          location,
          arrayOf(
              DocumentsContract.Document.COLUMN_DISPLAY_NAME,
              DocumentsContract.Document.COLUMN_MIME_TYPE,
              DocumentsContract.Document.COLUMN_DOCUMENT_ID,
          ),
          null,
          null,
          null,
      )

  private fun listing(metadata: Bundle = mock(), location: Uri = children): Cursor {
    val cursor = mock<Cursor> { on { extras } doReturn metadata }
    whenever(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE))
        .thenReturn(1)
    whenever(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
        .thenReturn(2)
    whenever(cursor.getString(1)).thenReturn("application/octet-stream")
    whenever(cursor.getString(2)).thenReturn("a.partial")
    whenever(queryChildren(location)).thenReturn(cursor)
    return cursor
  }

  private fun withDescriptor(contents: String = "", location: Uri = src, test: (File) -> Unit) {
    val file = files.newFile().apply { writeText(contents) }
    RandomAccessFile(file, "rw").use { owner ->
      val pfd = mock<ParcelFileDescriptor> { on { fileDescriptor } doReturn owner.fd }
      whenever(resolver.openFileDescriptor(location, "rw")).thenReturn(pfd)
      test(file)
    }
  }

  private fun withHelper(
      root: String = pickedDir,
      test: (MockedStatic<DocumentsContract>) -> Unit,
  ) {
    val original =
        listOf("appContext", "savedUri", "scope", "directoryReady").associateWith(::getStatic)
    val logWrapper = TSLog.libtailscaleWrapper
    val prompt = ShareFileHelper.taildropPrompt
    val replay = prompt.replayCache
    @Suppress("UNCHECKED_CAST")
    val caches =
        listOf("currentUri", "resumeUri", "cleanupUri", "writtenRestart").map {
          val cache = getStatic(it) as MutableMap<String, String>
          cache to cache.toMap()
        }
    @Suppress("UNCHECKED_CAST") val busy = getStatic("busyDocuments") as MutableSet<String>
    val originalBusy = busy.toSet()
    try {
      TSLog.libtailscaleWrapper = log
      setStatic("appContext", ctx)
      setStatic("savedUri", root)
      setStatic("scope", scope)
      setStatic("directoryReady", null)
      prompt.resetReplayCache()
      caches.forEach { (cache, _) -> cache.clear() }
      busy.clear()
      mockStatic(Log::class.java).use {
        mockStatic(Uri::class.java).use { uris ->
          uris
              .`when`<Uri> { Uri.parse(any()) }
              .thenAnswer {
                when (val value = it.getArgument<String>(0)) {
                  pickedDir -> tree
                  otherDir -> otherTree
                  src.toString() -> src
                  replacement.toString() -> replacement
                  else -> fakeUri(value)
                }
              }
          mockStatic(DocumentFile::class.java).use { docs ->
            docs.`when`<DocumentFile> { DocumentFile.fromSingleUri(ctx, src) }.thenReturn(partial)
            docs
                .`when`<DocumentFile> { DocumentFile.fromSingleUri(ctx, replacement) }
                .thenReturn(otherPartial)
            docs
                .`when`<DocumentFile> { DocumentFile.fromTreeUri(any(), any()) }
                .thenAnswer {
                  when (val value = it.getArgument<Uri>(1).toString()) {
                    pickedDir -> dir
                    otherDir -> other
                    else -> throw IllegalArgumentException("Invalid tree URI: $value")
                  }
                }
            mockStatic(DocumentsContract::class.java).use { contract ->
              val id = "primary:Download"
              contract.`when`<String> { DocumentsContract.getTreeDocumentId(src) }.thenReturn(id)
              contract.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }.thenReturn(id)
              contract
                  .`when`<Uri> { DocumentsContract.buildTreeDocumentUri(authority, id) }
                  .thenReturn(tree)
              contract
                  .`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(tree, id) }
                  .thenReturn(children)
              contract
                  .`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(tree, "a.partial") }
                  .thenReturn(src)
              contract
                  .`when`<String> { DocumentsContract.getTreeDocumentId(otherTree) }
                  .thenReturn("primary:Other")
              contract
                  .`when`<Uri> {
                    DocumentsContract.buildChildDocumentsUriUsingTree(otherTree, "primary:Other")
                  }
                  .thenReturn(otherChildren)
              contract
                  .`when`<Uri> {
                    DocumentsContract.buildDocumentUriUsingTree(otherTree, "a.partial")
                  }
                  .thenReturn(replacement)
              test(contract)
            }
          }
        }
      }
    } finally {
      runBlocking { scope.coroutineContext.job.cancelAndJoin() }
      original.forEach(::setStatic)
      caches.forEach { (cache, cached) ->
        cache.clear()
        cache.putAll(cached)
      }
      busy.clear()
      busy.addAll(originalBusy)
      prompt.resetReplayCache()
      replay.forEach { prompt.tryEmit(it) }
      TSLog.libtailscaleWrapper = logWrapper
    }
  }

  private fun fakeUri(s: String): Uri = mock {
    on { scheme } doReturn s.substringBefore("://", "")
    on { authority } doReturn this@ShareFileHelperTest.authority
    if (s.startsWith("file://")) on { path } doReturn s.removePrefix("file://")
    on { toString() } doReturn s
  }

  private fun getStatic(name: String): Any? =
      ShareFileHelper::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null)

  private fun setStatic(name: String, value: Any?) {
    ShareFileHelper::class
        .java
        .getDeclaredField(name)
        .apply { isAccessible = true }
        .set(null, value)
  }
}
