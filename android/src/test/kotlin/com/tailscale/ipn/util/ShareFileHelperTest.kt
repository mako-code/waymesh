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
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import android.system.StructStat
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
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
  private val dir = directory(partial)
  private val other = directory(otherPartial)
  private val log = mock<TSLog.LibtailscaleWrapper>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val storage = mutableMapOf<Uri, File>()
  private val descriptors = mutableMapOf<FileDescriptor, File>()
  private val inodes = mutableMapOf<File, Long>()
  private val devices = mutableMapOf<FileDescriptor, Long>()
  private var metadataChange = 0L
  private val openFiles = mutableListOf<RandomAccessFile>()
  private lateinit var writerDescriptor: ParcelFileDescriptor
  private var providerBytes: ByteArray? = null
  private var afterWriteClose: (() -> Unit)? = null
  private var now = 0L
  private val hour = 3_600_000L

  @Test(timeout = 10_000)
  fun transferWaitingForDirectoryUsesPickedDirectory() =
      withHelper(internalDir) {
        // Static mocks are thread-local. Only the picker runs on another thread.
        var rootAtWake: Any? = null
        val picker = scope.async {
          try {
            withTimeout(5_000) { ShareFileHelper.taildropPrompt.first() }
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

  @Test
  fun timingOutTheSharedPickerReleasesLaterWaiters() =
      withHelper(internalDir) {
        runTest {
          val first = async { runCatching { ShareFileHelper.waitUntilTaildropDirReady() } }
          advanceTimeBy(60_000)
          val second = async { runCatching { ShareFileHelper.waitUntilTaildropDirReady() } }
          advanceTimeBy(60_000)
          assertFalse(first.isCompleted)
          assertFalse(second.isCompleted)
          runCurrent()
          assertTrue(first.isCompleted)
          assertTrue("The later waiter was detached from the picker", second.isCompleted)
          assertTrue(first.await().exceptionOrNull() is IOException)
          assertTrue(second.await().exceptionOrNull() is IOException)
        }
      }

  @Test
  fun resumePastEndOfDescriptorFailsWithoutChangingThePartial() = withHelper {
    // Metadata can be stale by the time the transfer opens the descriptor.
    whenever(partial.length()).thenReturn(100L)
    receive("abc")
    val file = stored()
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 4) }
    assertEquals("abc", file.readText())

    // The failed open must not leave a pending URI that blocks a legitimate retry.
    withWriter(3) { writer -> assertEquals(1L, writer.write("d".toByteArray())) }
    assertEquals("abcd", file.readText())
  }

  @Test
  fun missingPartialCannotBeResumed() = withHelper {
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("missing.partial", 1) }
    verify(dir, never()).createFile(any(), any())
  }

  @Test
  fun existingUserPartialCannotBeResumedOrOverwritten() = withHelper { contract ->
    val fresh = fakeUri("$pickedDir/document/fresh.partial")
    val created = regularFile(fresh, "fresh.partial")
    whenever(dir.findFile("a.partial")).thenReturn(partial)
    whenever(dir.createFile(any(), any())).thenReturn(created)
    val original = stored().apply { writeText("user") }
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 2) }
    receive("ab")
    assertEquals("ab", readPartial())
    receive("cd", 2)
    assertEquals("user", original.readText())
    assertEquals("abcd", stored(fresh).readText())
    verify(resolver, never()).openFileDescriptor(src, "rw")
    // The provider exposes both the user's original and our temporary file.
    // Only ours maps back to the logical name used by Go for resume/removal.
    val cursor = listing()
    whenever(cursor.moveToNext()).thenReturn(true, true, false)
    whenever(cursor.getString(0)).thenReturn("a.partial", "fresh.partial")
    whenever(cursor.getString(2)).thenReturn("a.partial", "fresh-id")
    contract
        .`when`<Uri> { DocumentsContract.buildDocumentUriUsingTree(tree, "fresh-id") }
        .thenReturn(fresh)
    assertEquals(listOf("a.partial"), ShareFileHelper.listPartialFiles("a.partial").toList())
    assertEquals(fresh.toString(), ShareFileHelper.getFileURI("a.partial"))
  }

  @Test
  fun zeroOffsetRetryLeavesARenamedPartialAlone() = withHelper {
    receive("data")
    // The provider preserves the URI, inode, timestamps and size across a rename.
    whenever(partial.name).thenReturn("kept.pdf")
    val fresh = regularFile(fakeUri("$pickedDir/document/new-id"), "a (1).partial")
    whenever(dir.createFile("application/octet-stream", "a.partial")).thenReturn(fresh)

    receive("new")
    assertEquals("data", stored().readText())
    assertEquals("new", stored(fresh.uri).readText())
    assertEquals("new", readPartial())
  }

  @Test
  fun retryCannotReclaimARenamedEmptyPartialAsANewFile() = withHelper {
    receive("")
    whenever(partial.name).thenReturn("kept.partial")
    // createFile returns the same document even though the old name is free.
    withWriter(0) { writer -> assertEquals(-1L, writer.write("new".toByteArray())) }
    assertEquals(0L, stored().length())
    verify(partial, never()).delete()
  }

  @Test
  fun renamedPartialCannotBeListedForResumeReadOrStat() = withHelper {
    receive("data")
    whenever(partial.name).thenReturn("kept.partial")
    val cursor = listing()
    whenever(cursor.moveToNext()).thenReturn(true, false)
    whenever(cursor.getString(0)).thenReturn("kept.partial")
    assertTrue(ShareFileHelper.listPartialFiles(".partial").isEmpty())
    assertThrows(IOException::class.java) { readPartial() }
    mockStatic(org.json.JSONObject::class.java).use {
      assertThrows(IOException::class.java) { ShareFileHelper.getFileInfo("a.partial") }
    }
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 2) }
    assertTrue(openFiles.all { !it.fd.valid() })
  }

  @Test
  fun missingOrInvalidNameCannotEstablishOwnership() = withHelper {
    for (invalid in listOf(null, "   ", ".", "..", "dir/a.partial", "bad\u0000.partial")) {
      whenever(partial.name).thenReturn(invalid)
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
    }
    verify(resolver, never()).openFileDescriptor(any(), any())
    verify(partial, never()).delete()
  }

  @Test
  fun providerCannotReturnAnExistingEmptyDocumentForANewPartial() = withHelper {
    whenever(dir.findFile("a.partial")).thenReturn(partial)
    whenever(dir.createFile(any(), any())).thenReturn(partial)
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
    verify(resolver, never()).openFileDescriptor(any(), any())
    verify(partial, never()).delete()
  }

  @Test
  fun startupListingDoesNotGrantOwnershipOfAnUnrelatedPartial() = withHelper {
    listOnePartial(children)
    listOnePartial(children, "a.partial")
    whenever(partial.delete()).thenReturn(true)
    ShareFileHelper.deleteFile(src.toString())
    verify(partial, never()).delete()
    verify(resolver, never()).openFileDescriptor(src, "rw")
  }

  @Test
  fun hashOfOnePartialCannotResumeAnotherOfTheSameLength() = withHelper {
    receive("abc")
    assertEquals("abc", readPartial())
    verify(resolver, never()).openInputStream(src)
    ShareFileHelper.setUri(otherDir)

    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 3) }
    verify(resolver, never()).openFileDescriptor(replacement, "rw")
    assertThrows(IOException::class.java) { readPartial() }

    // Receiving and checksumming a new partial in this folder enables a valid retry.
    receive("xyz")
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 3) }
    assertEquals("xyz", readPartial())
    withWriter(3) { writer -> assertEquals(1L, writer.write("d".toByteArray())) }
    assertEquals("xyzd", stored(replacement).readText())
  }

  @Test
  fun statCannotBeUsedToResumeAReplacementInTheSameFolder() = withHelper {
    receive("abc")
    mockStatic(org.json.JSONObject::class.java).use { ShareFileHelper.getFileInfo("a.partial") }
    // SAF providers with path-based IDs can reuse the exact same URI.
    storage[src] = files.newFile().apply { writeText("xyz") }
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 3) }
    assertThrows(IOException::class.java) { readPartial() }
    assertTrue(openFiles.all { !it.fd.valid() })
    assertEquals("xyz", stored().readText())
  }

  @Test
  fun writerSurvivesDuplicateAndCleanupAfterUriHandoff() = withHelper {
    val file = stored()
    withWriter(0) { writer ->
      val uri = ShareFileHelper.getFileURI("a.partial")
      assertEquals(3L, writer.write("abc".toByteArray()))
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
      assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(uri) }
      verify(partial, never()).delete()
      assertEquals("abc", file.readText())
      assertEquals(1L, writer.write("d".toByteArray()))
    }
    assertEquals("abcd", file.readText())
  }

  @Test
  fun duplicateOpeningAfterCloseCannotShortenTheWinnersFile() =
      finishAfterSecondOpen("abcd", 0, firstWins = true, expected = "abcd")

  @Test
  fun duplicateStillOpenAtRenameCannotBlockTheWinner() = withHelper { contract ->
    val winner = receive("abcd")
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    // Go opens a duplicate and fetches its handle before checking incomingFiles.
    // The winner can reach Rename before the rejected duplicate's deferred Close.
    withWriter(2) { duplicate ->
      ShareFileHelper.getFileURI("a.partial")
      assertTrue(openFiles.all { !it.fd.valid() })
      withNotificationFailure {
        assertEquals(src.toString(), ShareFileHelper.renameFile(winner, "a.pdf"))
      }
      assertEquals(-1L, duplicate.write("!".toByteArray()))
    }
    assertEquals("abcd", stored().readText())
    assertTrue(openFiles.all { !it.fd.valid() })
  }

  @Test
  fun winnerCanRenameDuringTheDuplicatesFirstProviderQuery() = withHelper { contract ->
    val winner = receive("abcd")
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    var opening = true
    doAnswer {
          if (opening) {
            opening = false
            withNotificationFailure { ShareFileHelper.renameFile(winner, "a.pdf") }
          }
          openDescriptor(src, "rw")
        }
        .whenever(resolver)
        .openFileDescriptor(src, "rw")

    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 2) }
    contract.verify { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
    assertEquals("abcd", stored().readText())
  }

  @Test
  fun resumedWriterSupersedesAnInterruptedBodyEvenBeforeClose() = withHelper { contract ->
    val interrupted = receive("ab")
    val retry =
        withWriter(2) { writer ->
          val handle = ShareFileHelper.getFileURI("a.partial")
          assertEquals(2L, writer.write("cd".toByteArray()))
          assertThrows(IOException::class.java) { ShareFileHelper.renameFile(interrupted, "a.pdf") }
          handle
        }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(interrupted, "a.pdf") }
    val dest = copyTarget(-1, "abcd")
    contract.`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }.thenReturn(true)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(retry, "a.pdf"))
    }
    assertEquals("abcd", stored().readText())
  }

  @Test
  fun changedDescriptorBetweenResumeAndFirstWriteCannotBeTruncated() = withHelper { contract ->
    receive("data")
    val handle =
        withWriter(2) { writer ->
          val handle = ShareFileHelper.getFileURI("a.partial")
          storage[src] = files.newFile().apply { writeText("user") }
          assertEquals(-1L, writer.write("!".toByteArray()))
          handle
        }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
    assertEquals("user", stored().readText())
  }

  @Test
  fun renameBetweenRetryOpenAndFirstWritePreventsTruncation() = withHelper { contract ->
    receive("data")
    val handle =
        withWriter(0) { writer ->
          val handle = ShareFileHelper.getFileURI("a.partial")
          whenever(partial.name).thenReturn("kept.pdf")
          assertEquals(-1L, writer.write("!".toByteArray()))
          handle
        }
    assertEquals("data", stored().readText())
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
    assertTrue(openFiles.all { !it.fd.valid() })
  }

  @Test
  fun emptyRetryCannotTruncateAPartialRenamedBeforeFinalization() = withHelper { contract ->
    receive("data")
    val handle = receive("", 2)
    whenever(partial.name).thenReturn("kept.partial")
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    assertEquals("data", stored().readText())
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
  }

  @Test
  fun finalizationUsesTheNameAtCreationEvenAfterARenameDuringTheTransfer() =
      withHelper { contract ->
        val handle =
            withWriter(0) { writer ->
              assertEquals(4L, writer.write("data".toByteArray()))
              whenever(partial.name).thenReturn("kept.pdf")
              ShareFileHelper.getFileURI("a.partial")
            }
        assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
        contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
        verify(dir, never()).createFile("application/octet-stream", "a.pdf")
      }

  @Test
  fun aShortWriteAtCloseCannotBePublishedOrUsedAsProofForCleanup() = withHelper { contract ->
    val writer = ShareFileHelper.openFileWriter("a.partial", 0)
    val handle = ShareFileHelper.getFileURI("a.partial")
    assertEquals(4L, writer.write("data".toByteArray()))
    RandomAccessFile(stored(), "rw").use { it.setLength(2) }
    assertThrows(IOException::class.java) { writer.close() }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    now += hour
    ShareFileHelper.deleteFile(src.toString())
    verify(partial, never()).delete()
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
  }

  @Test
  fun changingMetadataAtCloseDoesNotInvalidateAnUnchangedFile() = withHelper { contract ->
    afterWriteClose = { metadataChange++ }
    val handle = receive("data")
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    withNotificationFailure { ShareFileHelper.renameFile(handle, "a.pdf") }
    assertEquals("data", stored().readText())
  }

  @Test
  fun replacementAtWriterCloseIsNotAdoptedEvenWithIdenticalLength() = withHelper { contract ->
    afterWriteClose = { storage[src] = files.newFile().apply { writeText("user") } }
    assertThrows(IOException::class.java) {
      val handle = receive("data")
      ShareFileHelper.renameFile(handle, "a.pdf")
    }
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
    now += hour
    ShareFileHelper.deleteFile(src.toString())
    verify(partial, never()).delete()
    assertEquals("user", stored().readText())
  }

  @Test
  fun laterEditsOfTheSameFileAreProtectedEvenWhenTheSizeIsUnchanged() = withHelper {
    receive("data")
    val file = stored()
    val altered = file.lastModified() + 10_000
    file.writeText("user")
    assertTrue(file.setLastModified(altered))
    assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 2) }
    now += hour
    ShareFileHelper.deleteFile(src.toString())
    verify(partial, never()).delete()
    assertEquals("user", file.readText())
  }

  @Test
  fun rawDocumentUriIsNeverACompletedWriterHandle() = withHelper { contract ->
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(src.toString(), "a.pdf") }
    receive("data")
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(src.toString(), "a.pdf") }
    contract.verify({ DocumentsContract.renameDocument(any(), any(), any()) }, never())
    assertEquals("data", stored().readText())
  }

  @Test
  fun aSecondLogicalNameCannotClaimAnAlreadyOpenDocument() = withHelper {
    whenever(dir.createFile("application/octet-stream", "b.partial")).thenReturn(partial)
    withWriter(0) { writer ->
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("b.partial", 0) }
      verify(resolver, times(1)).openFileDescriptor(src, "rw")
      assertEquals(4L, writer.write("data".toByteArray()))
    }
    assertEquals("data", stored().readText())
  }

  @Test
  fun oldTimerDoesNotDeleteAnEmptyResumeBetweenCloseAndRename() = withHelper { contract ->
    receive("abcd")
    now += hour
    val handle = receive("", 2)
    assertThrows(IOException::class.java) {
      ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    }
    val dest = copyTarget(-1, "ab")
    contract.`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }.thenReturn(true)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
    }
    verify(partial, never()).delete()
    assertEquals("ab", stored().readText())
  }

  @Test
  fun copyCannotDeleteARegularFileThatReplacedTheSource() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "data")
    afterWriteClose = { storage[src] = files.newFile().apply { writeText("user") } }
    withNotificationFailure { ShareFileHelper.renameFile(handle, "a.pdf") }
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    assertEquals("data", stored(dest.uri).readText())
    assertEquals("user", stored().readText())
  }

  @Test
  fun copyCannotDeleteASourceRenamedDuringTheCopy() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "data")
    afterWriteClose = { whenever(partial.name).thenReturn("kept.partial") }
    withNotificationFailure { ShareFileHelper.renameFile(handle, "a.pdf") }
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    assertEquals("data", stored(dest.uri).readText())
  }

  @Test
  fun shortCopyCannotDeleteARenamedDestination() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "ab")
    afterWriteClose = { whenever(dest.name).thenReturn("kept.pdf") }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    verify(dest, never()).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    assertEquals("data", stored().readText())
  }

  @Test
  fun copyCannotWriteToADestinationRenamedAfterCreation() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "data")
    whenever(dest.name).thenReturn("a (1).pdf", "kept.pdf")
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    assertEquals(0L, stored(dest.uri).length())
    verify(dest, never()).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun silentDestinationTruncationPreservesTheCompleteSource() = withHelper { contract ->
    val handle = resumeTwoMoreBytes()
    val dest = copyTarget(-1, "abcd")
    afterWriteClose = { stored(dest.uri).writeText("ab") }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    assertEquals("abcd", stored().readText())
    // The destination changed externally after close, so cleanup must leave it alone.
    verify(dest, never()).delete()
  }

  @Test
  fun aReplacementAtTheDestinationSurvivesFailedCopyCleanup() = withHelper { contract ->
    val handle = receive("abcd")
    val dest = copyTarget(-1, "ab")
    afterWriteClose = { storage[dest.uri] = files.newFile().apply { writeText("user") } }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    verify(dest, never()).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    assertEquals("user", stored(dest.uri).readText())
  }

  @Test
  fun replacementBetweenDestinationCheckAndOpenCannotBeOverwritten() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "data")
    val uri = dest.uri
    val userFile = files.newFile().apply { writeText("user") }
    doAnswer {
          val checked = openDescriptor(uri, "rw")
          storage[uri] = userFile
          checked
        }
        .whenever(resolver)
        .openFileDescriptor(uri, "rw")
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    assertEquals("user", userFile.readText())
    verify(dest, never()).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun aFailedRenameCannotCopyAReplacementAtTheOriginalUri() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "user")
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenAnswer {
          storage[src] = files.newFile().apply { writeText("user") }
          null
        }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    assertEquals("user", stored().readText())
    assertEquals(0L, stored(dest.uri).length())
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun abandonedAttemptsReleaseDescriptorsAndKeepBoundedState() = withHelper { contract ->
    receive("data")
    var last = ""
    repeat(300) { last = receive("", 2) }
    assertTrue(openFiles.all { !it.fd.valid() })
    assertTrue((getStatic("active") as Map<*, *>).isEmpty())
    assertTrue((getStatic("closedWriters") as Map<*, *>).size < 300)
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    withNotificationFailure { ShareFileHelper.renameFile(last, "a.pdf") }
    assertTrue((getStatic("partials") as Map<*, *>).isEmpty())
    assertTrue((getStatic("closedWriters") as Map<*, *>).isEmpty())
  }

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
    receive("original")
    // Go opens a duplicate before rejecting it. Only the successful request calls rename.
    val first = receive(data)
    val second = receive("", offset)
    assertEquals(data.ifEmpty { "original" }, stored().readText())
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    withNotificationFailure {
      val result = ShareFileHelper.renameFile(if (firstWins) first else second, "a.pdf")
      assertEquals(src.toString(), result)
    }
    assertEquals(expected, stored().readText())
  }

  @Test
  fun providerErrorsSentToGoDoNotIncludeTheDocumentPath() = withHelper {
    receive("data")
    ShareFileHelper.setUri(otherDir)
    val failure = SecurityException("Access denied for $src")
    doThrow(failure).whenever(resolver).openFileDescriptor(src, "rw")
    doThrow(failure).whenever(resolver).openFileDescriptor(replacement, "rw")
    whenever(other.createFile("application/octet-stream", "b.partial")).thenReturn(otherPartial)
    val write =
        assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("b.partial", 0) }
    ShareFileHelper.setUri(pickedDir)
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
    withWriter(0) {
      ShareFileHelper.setUri(otherDir)
      assertTrue(ShareFileHelper.getFileURI("a.partial").startsWith("$src#"))
    }
    // No writer owns the namesake in the new folder.
    assertThrows(IOException::class.java) { ShareFileHelper.getFileURI("a.partial") }
  }

  @Test
  fun delayedCleanupNeverFollowsAFailedUploadIntoAnotherFolder() = withHelper {
    receive("failed")
    now += hour - 1
    ShareFileHelper.setUri(otherDir)
    listOnePartial(otherChildren, "a.partial")
    val handle =
        withWriter(0) { writer ->
          val uri = ShareFileHelper.getFileURI("a.partial")
          assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(uri) }
          ShareFileHelper.setUri(pickedDir)
          assertEquals(uri, ShareFileHelper.getFileURI("a.partial"))
          assertEquals(4L, writer.write("new!".toByteArray()))
          uri
        }
    assertEquals("new!", stored(replacement).readText())
    ShareFileHelper.setUri(otherDir)
    now++
    // The old timer can run after a new upload of the same name has started.
    assertThrows(IOException::class.java) {
      ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    }
    assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(handle) }
    verify(otherPartial, never()).delete()
    verify(partial, never()).delete()
  }

  @Test
  fun coldStartCleanupCannotClaimAPartialInEitherFolder() = withHelper {
    listOnePartial(children)
    ShareFileHelper.setUri(otherDir)
    listOnePartial(otherChildren)
    now += hour
    ShareFileHelper.deleteFile(replacement.toString())
    verify(otherPartial, never()).delete()
  }

  @Test
  fun staleCleanupAfterSuccessfulRetryCannotClaimAReplacement() = withHelper { contract ->
    receive("failed")
    listOnePartial(children, known = true)
    val uri = receive("data")
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenReturn(src)
    withNotificationFailure { ShareFileHelper.renameFile(uri, "a.pdf") }

    now += hour
    ShareFileHelper.setUri(otherDir)
    // PartialFiles also calls ListFiles with an empty suffix before filtering by sender.
    listOnePartial(otherChildren)
    listOnePartial(otherChildren, "a.partial")
    ShareFileHelper.deleteFile(replacement.toString())
    verify(otherPartial, never()).delete()
  }

  @Test
  fun cleanupRemovesAnIdleKnownPartial() = withHelper {
    receive("failed")
    listOnePartial(children, known = true)
    now += hour
    whenever(partial.delete()).thenReturn(true)
    ShareFileHelper.deleteFile(ShareFileHelper.getFileURI("a.partial"))
    verify(partial).delete()
  }

  @Test
  fun delayedCleanupLeavesARenamedPartialWithTheSameSuffixAlone() = withHelper {
    receive("data")
    val uri = ShareFileHelper.getFileURI("a.partial")
    now += hour
    whenever(partial.name).thenReturn("kept.partial")
    whenever(partial.delete()).thenReturn(true)
    ShareFileHelper.deleteFile(uri)
    verify(partial, never()).delete()
    assertEquals("data", stored().readText())
  }

  @Test
  fun cleanupPreservesAReplacementEvenIfItsUriAndLengthAreIdentical() = withHelper {
    receive("data")
    val uri = ShareFileHelper.getFileURI("a.partial")
    storage[src] = files.newFile().apply { writeText("user") }
    now += hour
    ShareFileHelper.deleteFile(uri)
    verify(partial, never()).delete()
    assertEquals("user", stored().readText())
  }

  @Test
  fun activeRenameBlocksDuplicateWriterAndDeletion() = withHelper { contract ->
    val handle = receive("data")
    whenever(partial.isFile).thenAnswer {
      // Even the first provider query can block before the name is known.
      assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
      assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(src.toString()) }
      verify(resolver, times(1)).openFileDescriptor(src, "rw")
      true
    }
    contract
        .`when`<Uri> { DocumentsContract.renameDocument(resolver, src, "a.pdf") }
        .thenAnswer {
          assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
          assertThrows(IOException::class.java) { ShareFileHelper.deleteFile(src.toString()) }
          ShareFileHelper.setUri(otherDir)
          assertThrows(IOException::class.java) { ShareFileHelper.openFileWriter("a.partial", 0) }
          verify(partial, never()).delete()
          assertTrue(openFiles.all { !it.fd.valid() })
          src
        }
    withNotificationFailure {
      assertEquals(src.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
    }
  }

  @Test
  fun failedCloseReleasesThePartialForImmediateRetry() = withHelper {
    val writer = ShareFileHelper.openFileWriter("a.partial", 0)
    val handle = ShareFileHelper.getFileURI("a.partial")
    doThrow(IOException("provider close failed")).whenever(writerDescriptor).close()
    assertEquals(3L, writer.write("abc".toByteArray()))
    assertThrows(IOException::class.java) { writer.close() }
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    withWriter(3) { retry -> assertEquals(1L, retry.write("d".toByteArray())) }
    assertEquals("abcd", stored().readText())
  }

  @Test
  fun emptyDestinationIsPreservedEvenWhenTheProviderRenamesInPlace() = withHelper { contract ->
    val handle = receive("")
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
      assertEquals(src.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
    }
    assertTrue(finalName.startsWith("a-") && finalName.endsWith(".pdf"))
    verify(existing, never()).delete()
    verify(dir).createFile(any(), any())
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun copyFallbackAfterFolderChangeStaysInTheOriginalTreeAndReportsFailedCleanup() =
      withHelper { contract ->
        val handle = receive("data")
        val destUri = fakeUri("$pickedDir/document/a.pdf")
        val dest = regularFile(destUri, "a.pdf")
        val saved = stored(destUri)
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
          assertEquals(destUri.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
        }
        assertEquals("data", saved.readText())
        verify(dir).findFile("a.pdf")
        verifyNoInteractions(other)
        contract.verify { DocumentsContract.deleteDocument(resolver, src) }
        verify(log).sendLog("renameFile", "Could not rename Taildrop file, falling back to copy")
        verify(log).sendLog("renameFile", "Could not delete Taildrop partial")
      }

  @Test
  fun shortFallbackCopyOnlyDeletesTheIncompleteDestination() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(4, "ab")
    whenever(dest.name).thenReturn("a (1).pdf")
    whenever(dest.delete()).thenReturn(true)
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    verify(dest).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
    verifyNoInteractions(log)
  }

  @Test
  fun resumedCopyUsesTheCompletedLengthWhenTheProviderStillReportsTheOffset() =
      withHelper { contract ->
        val handle = resumeTwoMoreBytes()
        val dest = copyTarget(-1, "abcd")
        whenever(partial.length()).thenReturn(2L)
        contract
            .`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }
            .thenReturn(true)
        withNotificationFailure {
          assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
        }
        verify(dest, never()).delete()
        contract.verify { DocumentsContract.deleteDocument(resolver, src) }
      }

  @Test
  fun shortResumedCopyWithUnknownLengthsPreservesTheSource() = withHelper { contract ->
    val handle = resumeTwoMoreBytes()
    val dest = copyTarget(-1, "ab")
    whenever(dest.delete()).thenReturn(true)
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    verify(dest).delete()
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  private fun resumeTwoMoreBytes(): String {
    receive("ab")
    val handle =
        withWriter(2) { writer ->
          val handle = ShareFileHelper.getFileURI("a.partial")
          assertEquals(1L, writer.write("c".toByteArray()))
          assertEquals(1L, writer.write("d".toByteArray()))
          handle
        }
    assertEquals("abcd", stored().readText())
    return handle
  }

  @Test
  fun shortCopyIsRejectedEvenWithAnUnknownDescriptorLength() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(-1, "ab")
    whenever(partial.length()).thenReturn(4L)
    assertThrows(IOException::class.java) { ShareFileHelper.renameFile(handle, "a.pdf") }
    verify(dest).delete()
    verify(log).sendLog("renameFile", "Could not delete incomplete Taildrop destination")
    contract.verify({ DocumentsContract.deleteDocument(resolver, src) }, never())
  }

  @Test
  fun emptyFallbackCopyIsComplete() = withHelper { contract ->
    val handle = receive("")
    val dest = copyTarget(0, "")
    contract.`when`<Boolean> { DocumentsContract.deleteDocument(resolver, src) }.thenReturn(true)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
    }
    verify(dest, never()).delete()
    contract.verify { DocumentsContract.deleteDocument(resolver, src) }
  }

  @Test
  fun fallbackDoesNotDeleteADirectoryThatReplacedTheSource() = withHelper { contract ->
    val handle = receive("data")
    val dest = copyTarget(4, "data")
    whenever(partial.isFile).thenReturn(true, false)
    withNotificationFailure {
      assertEquals(dest.uri.toString(), ShareFileHelper.renameFile(handle, "a.pdf"))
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
    receive("data")
    val cursor = listing()
    whenever(cursor.moveToNext()).thenReturn(true, true, false)
    whenever(cursor.getString(0)).thenReturn("a.pdf", "a.partial")
    assertEquals(listOf("a.partial"), ShareFileHelper.listPartialFiles(".partial").toList())
    verify(cursor).close()
  }

  @Test
  fun listingExcludesDirectoriesAndUnknownTypesEvenIfTheirNamesMatch() = withHelper {
    receive("data")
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
    ShareFileHelper.deleteFile(src.toString())
    verify(partial, never()).delete()
    verify(resolver, never()).openFileDescriptor(any(), any())
  }

  @Test
  fun cleanupRejectsLocalPaths() = withHelper {
    val file = files.newFile()
    val error =
        assertThrows(IOException::class.java) { ShareFileHelper.deleteFile("file://${file.path}") }
    assertEquals("Invalid Taildrop document", error.message)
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

  private fun regularFile(location: Uri, displayName: String = "a.partial"): DocumentFile = mock {
    on { uri } doReturn location
    on { isFile } doReturn true
    on { name } doReturn displayName
  }

  private fun directory(partial: DocumentFile): DocumentFile = mock {
    on { exists() } doReturn true
    on { canWrite() } doReturn true
    on { createFile("application/octet-stream", "a.partial") } doReturn partial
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
    val dest = regularFile(destUri, "a.pdf")
    val afd = mock<AssetFileDescriptor> { on { length } doReturn size }
    whenever(resolver.openAssetFileDescriptor(src, "r")).thenReturn(afd)
    providerBytes = contents.toByteArray()
    whenever(dir.createFile("application/octet-stream", "a.pdf")).thenReturn(dest)
    return dest
  }

  private fun listOnePartial(location: Uri, suffix: String = "", known: Boolean = false) {
    val cursor = listing(location = location)
    whenever(cursor.moveToNext()).thenReturn(true, false)
    whenever(cursor.getString(0)).thenReturn("a.partial")
    val expected = if (known) listOf("a.partial") else emptyList()
    assertEquals(expected, ShareFileHelper.listPartialFiles(suffix).toList())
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

  private fun <T> withWriter(offset: Long, test: (libtailscale.OutputStream) -> T): T {
    val writer = ShareFileHelper.openFileWriter("a.partial", offset)
    return try {
      test(writer)
    } finally {
      writer.close()
    }
  }

  private fun stored(location: Uri = src): File = storage.getOrPut(location) { files.newFile() }

  private fun receive(data: String, offset: Long = 0): String =
      withWriter(offset) { writer ->
        val handle = ShareFileHelper.getFileURI("a.partial")
        if (data.isNotEmpty()) assertEquals(data.length.toLong(), writer.write(data.toByteArray()))
        handle
      }

  private fun openDescriptor(location: Uri, mode: String): ParcelFileDescriptor {
    val file = stored(location)
    val before = file.length()
    val owner = RandomAccessFile(file, mode)
    openFiles.add(owner)
    descriptors[owner.fd] = file
    // ExternalStorageProvider exposed different mounts on API 33 and 37.
    devices[owner.fd] = if (mode == "rw") 95L else 65058L
    val pfd = mock<ParcelFileDescriptor> { on { fileDescriptor } doReturn owner.fd }
    doAnswer {
          owner.close()
          if (mode == "rw" && file.length() != before) afterWriteClose?.invoke()
          Unit
        }
        .whenever(pfd)
        .close()
    if (mode == "rw") writerDescriptor = pfd
    return pfd
  }

  private fun stat(fd: FileDescriptor): StructStat {
    val file = descriptors.getValue(fd)
    val result = mock<StructStat>()
    // Android's stub constructors don't set these public final fields on the JVM.
    fun field(name: String, value: Long) =
        StructStat::class.java.getField(name).apply { isAccessible = true }.setLong(result, value)
    field("st_dev", devices.getValue(fd))
    field("st_ino", inodes.getOrPut(file) { inodes.size + 1L })
    field("st_ctime", file.lastModified() + metadataChange)
    field("st_mtime", file.lastModified())
    field("st_size", file.length())
    return result
  }

  private fun withPlatformMocks(test: () -> Unit) {
    whenever(resolver.openFileDescriptor(any(), any())).thenAnswer {
      openDescriptor(it.getArgument(0), it.getArgument(1))
    }
    mockStatic(Os::class.java).use { os ->
      os.`when`<StructStat> { Os.fstat(any()) }.thenAnswer { stat(it.getArgument(0)) }
      mockStatic(SystemClock::class.java).use { clock ->
        clock.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { now }
        mockStatic(Log::class.java).use {
          mockConstruction(ParcelFileDescriptor.AutoCloseInputStream::class.java) { input, ctor ->
                val pfd = ctor.arguments().single() as ParcelFileDescriptor
                val file = descriptors.getValue(pfd.fileDescriptor)
                val bytes = (providerBytes ?: file.readBytes()).inputStream()
                whenever(input.read(any<ByteArray>())).thenAnswer {
                  bytes.read(it.getArgument<ByteArray>(0))
                }
                doAnswer { pfd.close() }.whenever(input).close()
              }
              .use { test() }
        }
      }
    }
  }

  private fun withHelper(
      root: String = pickedDir,
      test: (MockedStatic<DocumentsContract>) -> Unit,
  ) {
    val original =
        listOf("appContext", "savedUri", "scope", "directoryReady").associateWith(::getStatic)
    val logWrapper = TSLog.libtailscaleWrapper
    @Suppress("UNCHECKED_CAST") val prompt = getStatic("_taildropPrompt") as MutableSharedFlow<Unit>
    val replay = prompt.replayCache
    @Suppress("UNCHECKED_CAST")
    val caches =
        listOf("active", "partials", "observed", "closedWriters").map {
          val cache = getStatic(it) as MutableMap<String, Any>
          cache to cache.toMap()
        }
    try {
      TSLog.libtailscaleWrapper = log
      setStatic("appContext", ctx)
      setStatic("savedUri", root)
      setStatic("scope", scope)
      setStatic("directoryReady", null)
      prompt.resetReplayCache()
      caches.forEach { (cache, _) -> cache.clear() }
      withPlatformMocks {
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
              fun stubTree(tree: Uri, id: String, children: Uri, document: Uri) {
                contract.`when`<String> { DocumentsContract.getTreeDocumentId(tree) }.thenReturn(id)
                contract
                    .`when`<Uri> { DocumentsContract.buildChildDocumentsUriUsingTree(tree, id) }
                    .thenReturn(children)
                contract
                    .`when`<Uri> {
                      DocumentsContract.buildDocumentUriUsingTree(tree, "a.partial")
                    }
                    .thenReturn(document)
              }
              val id = "primary:Download"
              stubTree(tree, id, children, src)
              stubTree(otherTree, "primary:Other", otherChildren, replacement)
              test(contract)
            }
          }
        }
      }
    } finally {
      openFiles.forEach { it.close() }
      runBlocking { scope.coroutineContext.job.cancelAndJoin() }
      original.forEach(::setStatic)
      caches.forEach { (cache, cached) ->
        cache.clear()
        cache.putAll(cached)
      }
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
