// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.viewModel.PendingTaildropViewModel.PendingTaildropItem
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
  fun finalPathRefreshDoesNotCreateDuplicateRows() {
    val delayed = file.copy(FinalPath = null)
    queue.observe(listOf(delayed))
    queue.observe(listOf(file))
    assertEquals(listOf(file), queue.pending.value)
    queue.consume(id(delayed)) { it.FinalPath != null }
    assertTrue(queue.pending.value.isEmpty())
  }

  @Test
  fun sharedTextTooLargeToPreviewShowsAsAFile() {
    val text = file.copy(Name = "0".repeat(32) + ".txt", DeclaredSize = -1, Received = 64 * 1024)
    queue.observe(listOf(text))
    assertTrue(queue.pending.value.isEmpty())
    val large = text.copy(Received = 64 * 1024 + 1)
    queue.observe(listOf(large))
    assertEquals(listOf(large), queue.pending.value)
  }

  @Test
  fun progressInlineAndPartialFilesStayOutOfTheFileQueue() {
    queue.observe(
        listOf(
            file.copy(Done = false),
            file.copy(Name = "0".repeat(32) + ".txt"),
            file.copy(Name = "test.partial"),
        ),
    )
    assertTrue(queue.pending.value.isEmpty())
  }
}
