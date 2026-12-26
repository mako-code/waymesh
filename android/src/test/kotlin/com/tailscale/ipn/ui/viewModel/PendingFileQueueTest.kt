// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.InlineReceipts
import com.tailscale.ipn.ui.viewModel.PendingTaildropViewModel.PendingTaildropItem
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.PendingInlineShare
import org.junit.Assert.*
import org.junit.Test

class PendingFileQueueTest {
  private val queue = PendingFileQueue()
  private val file =
      Ipn.PartialFile(
          Name = "report.pdf",
          Started = "2026-03-01T10:00:00Z",
          DeclaredSize = 34,
          Received = 34,
          PartialPath = "content://files/report.partial",
          FinalPath = "content://files/report.pdf",
          Done = true,
      )

  private fun id(partial: Ipn.PartialFile) = PendingTaildropItem.File(partial).id

  private fun link(uri: String?) =
      PendingInlineShare(kind = InlineShare.Kind.URL, content = "https://example.com", uri = uri)

  @Test
  fun failedOpenSurvivesTransferRemovalAndCanBeRetried() {
    queue.observe(listOf(file))
    queue.consume(id(file)) { false }
    queue.observe(emptyList())
    assertEquals(listOf(file), queue.pending.value)
    queue.consume(id(file)) { true }
    assertTrue(queue.pending.value.isEmpty())
    queue.consume(id(file)) { error("Stale tap must not reopen an already consumed file") }
  }

  @Test
  fun openingFromTheNotificationClearsTheBanner() {
    val other =
        file.copy(Name = "b.pdf", PartialPath = "b.partial", FinalPath = "content://files/b")
    queue.observe(listOf(file, other))
    queue.consumeUri(file.FinalPath!!)
    assertEquals(listOf(other), queue.pending.value)
    queue.observe(listOf(file, other))
    assertEquals(listOf(other), queue.pending.value)
  }

  @Test
  fun duplicateSnapshotNeverResurrectsAConsumedFile() {
    queue.observe(listOf(file, file))
    assertEquals(listOf(file), queue.pending.value)
    queue.consume(id(file)) { true }
    queue.observe(listOf(file))
    assertTrue(queue.pending.value.isEmpty())
  }

  @Test
  fun receivingTheSamePathAgainCreatesANewItem() {
    val next = file.copy(Started = "2026-03-01T10:01:00Z")
    queue.observe(listOf(file))
    queue.consume(id(file)) { true }
    queue.observe(listOf(file, next))
    assertEquals(listOf(next), queue.pending.value)
    queue.consume(id(file)) { error("Old banner must not consume the new delivery") }
    queue.consume(id(next)) { true }
    assertTrue(queue.pending.value.isEmpty())
  }

  @Test
  fun completionWaitsForFinalPath() {
    val delayed = file.copy(FinalPath = null)
    queue.observe(listOf(delayed))
    assertTrue(queue.pending.value.isEmpty())
    queue.observe(listOf(delayed.copy(FinalPath = "  ")))
    assertTrue(queue.pending.value.isEmpty())
    queue.observe(listOf(file))
    assertEquals(listOf(file), queue.pending.value)
    queue.consume(id(delayed)) { it.FinalPath != null }
    assertTrue(queue.pending.value.isEmpty())
  }

  @Test
  fun anotherCompletionDuringAFailedRenameDoesNotLeaveAPhantomFile() {
    val failed = file.copy(Name = "0".repeat(32) + ".url", FinalPath = "")
    val saved =
        file.copy(Name = "b.pdf", PartialPath = "b.partial", FinalPath = "content://files/b")
    queue.observe(listOf(failed, saved))
    assertEquals(listOf(saved), queue.pending.value)
    queue.observe(emptyList())
    queue.consume(id(saved)) { true }
    assertTrue(queue.pending.value.isEmpty())
  }

  @Test
  fun sharedTextTooLargeToPreviewShowsAsAFile() {
    val large =
        file.copy(Name = "0".repeat(32) + ".txt", DeclaredSize = -1, Received = 64 * 1024 + 1)
    queue.observe(listOf(large))
    assertEquals(listOf(large), queue.pending.value)
  }

  @Test
  fun malformedShortcutWithAnInlineFilenameStaysInTheFileQueue() {
    val name = "0".repeat(32) + ".url"
    val bytes = "[InternetShortcut]\nOtherURL=https://example.com".toByteArray()
    assertNull(InlineShare.decode(name, bytes))
    val fallback = file.copy(Name = name, FinalPath = "content://files/$name")
    val receipts = InlineReceipts()
    receipts.register(link("content://other/$name"))
    queue.observe(receipts.filesOnly(listOf(fallback)))
    assertEquals(listOf(fallback), queue.pending.value)
  }

  @Test
  fun inlineCompletionStaysOutOfNewQueuesAfterNotificationConsumption() {
    val shortcut = file.copy(Name = "0".repeat(32) + ".url", FinalPath = "content://files/link")
    val receipts = InlineReceipts()
    // The notification can be consumed before either the bus or a screen observes the file.
    receipts.register(link(shortcut.FinalPath))
    queue.observe(receipts.filesOnly(listOf(shortcut.copy(FinalPath = null))))
    assertTrue(queue.pending.value.isEmpty())
    val snapshot = receipts.filesOnly(listOf(shortcut))
    queue.observe(snapshot)
    assertTrue(queue.pending.value.isEmpty())
    val reopened = PendingFileQueue()
    reopened.observe(snapshot)
    reopened.observe(receipts.filesOnly(listOf(shortcut)))
    assertTrue(reopened.pending.value.isEmpty())

    // A malformed delivery can reuse the URI, even while the old receipt remains unread.
    val next = shortcut.copy(Started = "2026-03-01T10:01:00Z")
    reopened.observe(receipts.filesOnly(listOf(shortcut, next)))
    assertEquals(listOf(next), reopened.pending.value)
  }

  @Test
  fun delayedCompletionsConsumeOneInlineReceiptPerTransferAtTheSameUri() {
    val receipts = InlineReceipts()
    val first = file.copy(Name = "0".repeat(32) + ".url", FinalPath = "content://files/link")
    val second = first.copy(Started = "2026-03-01T10:01:00Z")
    val ordinary = first.copy(Started = "2026-03-01T10:02:00Z")
    receipts.register(link(first.FinalPath))
    receipts.register(link(second.FinalPath))

    // Neither repeated rows nor an overlapping snapshot should spend the second receipt.
    assertTrue(receipts.filesOnly(listOf(first, first)).isEmpty())
    assertTrue(receipts.filesOnly(listOf(first, second)).isEmpty())
    assertEquals(listOf(ordinary), receipts.filesOnly(listOf(second, ordinary)))
  }

  @Test
  fun repeatedUrisCountTowardsThePendingReceiptLimit() {
    val receipts = InlineReceipts()
    val oldest = file.copy(Name = "0".repeat(32) + ".url", FinalPath = "content://files/old")
    val repeated = oldest.copy(PartialPath = "link.partial", FinalPath = "content://files/link")
    receipts.register(link(oldest.FinalPath))
    repeat(128) { receipts.register(link(repeated.FinalPath)) }
    assertEquals(listOf(oldest), receipts.filesOnly(listOf(oldest, repeated)))
  }

  @Test
  fun aMissingBusCompletionCannotHideAnOrdinaryFileReusingItsUri() {
    val receipts = InlineReceipts()
    val uri = file.FinalPath!!
    receipts.register(link(uri))
    receipts.register(link(uri))
    receipts.receivedFile(uri)
    queue.observe(receipts.filesOnly(listOf(file)))
    assertEquals(listOf(file), queue.pending.value)
  }

  @Test
  fun progressInlineAndPartialFilesStayOutOfTheFileQueue() {
    val progress = file.copy(Done = false)
    val text =
        file.copy(
            Name = "0".repeat(32) + ".txt",
            PartialPath = "content://files/text.partial",
            FinalPath = "content://files/text",
        )
    val partial = file.copy(Name = "test.partial", PartialPath = "content://files/test.partial")
    val receipts = InlineReceipts()
    receipts.register(
        PendingInlineShare(kind = InlineShare.Kind.TEXT, content = "text", uri = text.FinalPath),
    )
    val files = receipts.filesOnly(listOf(progress, text, partial))
    assertEquals(listOf(progress, partial), files)
    queue.observe(files)
    assertTrue(queue.pending.value.isEmpty())
  }
}
