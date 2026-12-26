// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.MemoryPreferences
import com.tailscale.ipn.ui.dataSource.FailedSend
import com.tailscale.ipn.ui.dataSource.FailedSends
import com.tailscale.ipn.ui.dataSource.TaildropAccount
import com.tailscale.ipn.ui.dataSource.TaildropDataSource
import com.tailscale.ipn.ui.dataSource.TaildropPeers
import com.tailscale.ipn.ui.dataSource.TaildropSender
import com.tailscale.ipn.ui.dataSource.currentTaildropSender
import com.tailscale.ipn.ui.dataSource.withFailedSends
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.util.TaildropUsageTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class TaildropViewModelTest {
  private class FakeSource(files: List<Ipn.OutgoingFile> = emptyList()) : TaildropDataSource {
    val self = Tailcfg.Node(StableID = "self", User = 1, Key = "nodekey:" + "a".repeat(64))
    override val netmap =
        MutableStateFlow<Netmap.NetworkMap?>(
            Netmap.NetworkMap(self, emptyList(), "test", emptyMap()),
        )
    override val requestedTransfers = MutableStateFlow(files)
    override val state = MutableStateFlow(Ipn.State.Running)
    override val vpnActive = MutableStateFlow(true)
    override val outgoingFiles = MutableStateFlow<List<Ipn.OutgoingFile>?>(null)
    var peers = TaildropPeers(netmap.currentTaildropSender()!!, emptyList(), emptyList())
    var failDiscovery = false
    var loads = 0
    val sent = mutableListOf<Ipn.OutgoingFile>()
    val senders = mutableListOf<TaildropSender>()
    lateinit var done: (String, Result<String>) -> Unit

    override fun loadPeers(
        scope: CoroutineScope,
        completionHandler: (Result<TaildropPeers>) -> Unit,
    ) {
      loads++
      if (failDiscovery) completionHandler(Result.failure(Exception("discovery failed")))
      else completionHandler(Result.success(peers))
    }

    override fun sendFiles(
        sender: TaildropSender,
        peer: Tailcfg.Node,
        files: List<Ipn.OutgoingFile>,
        completionHandler: (String, Result<String>) -> Unit,
    ) {
      senders += sender
      sent += files
      done = completionHandler
    }

    override fun startVPN() = Unit
  }

  private fun file(name: String, size: Long = 1) =
      Ipn.OutgoingFile(Name = name, DeclaredSize = size).apply { uri = org.mockito.kotlin.mock() }

  private val node = Tailcfg.Node(StableID = "peer", Online = true)

  private fun singleFileSource() =
      FakeSource(listOf(file("a.txt"))).apply { peers = peers.copy(other = listOf(node)) }

  private fun TestScope.failShare(vm: TaildropViewModel, source: FakeSource): String {
    vm.share(node, source.peers.sender)
    val id = source.sent.single().ID
    source.done(id, Result.failure(Exception()))
    runCurrent()
    assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
    vm.dismissDialog()
    return id
  }

  private fun cursor(name: String, size: Long): Cursor = mock {
    on { moveToFirst() } doReturn true
    on { getString(0) } doReturn name
    on { getLong(1) } doReturn size
  }

  private fun senderFor(id: String, user: Long) =
      TaildropSender(
          TaildropAccount(id, user, "nodekey:" + "a".repeat(64)),
          checkNotNull(AccountMutations.state.value.identity),
      )

  private fun <T : ViewModel> test(vm: () -> T, block: suspend TestScope.(T) -> Unit) = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    try {
      val model = vm()
      try {
        block(model)
      } finally {
        // Discovery and nested flow collectors can still resume on Main during cancellation.
        backgroundScope.coroutineContext.job.cancelAndJoin()
        model.viewModelScope.coroutineContext.job.cancelAndJoin()
      }
    } finally {
      Dispatchers.resetMain()
    }
  }

  @Test
  fun devicesNeedATunnelAndNotJustARunningBackend() {
    val source = FakeSource()
    source.vpnActive.value = false
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      assertFalse(vm.ready.value)
      assertEquals(0, source.loads)
      source.vpnActive.value = true
      runCurrent()
      assertTrue(vm.ready.value)
      assertEquals(1, source.loads)
    }
  }

  @Test
  fun shareAndRetryCheckTheTunnelAndBackendBeforeReadyUpdates() {
    val source = singleFileSource()
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      source.vpnActive.value = false
      assertTrue(vm.ready.value)
      vm.share(node, source.peers.sender)
      source.vpnActive.value = true
      source.state.value = Ipn.State.Stopped
      vm.share(node, source.peers.sender)
      assertTrue(source.sent.isEmpty())

      source.state.value = Ipn.State.Running
      vm.share(node, source.peers.sender)
      val id = source.sent.single().ID
      source.done(id, Result.failure(Exception()))
      runCurrent()

      source.vpnActive.value = false
      assertTrue(vm.ready.value)
      vm.retryFile(node, id)
      source.vpnActive.value = true
      source.state.value = Ipn.State.Stopped
      vm.retryFile(node, id)
      assertEquals(1, source.sent.size)

      source.state.value = Ipn.State.Running
      vm.retryFile(node, id)
      assertEquals(2, source.sent.size)
    }
  }

  @Test
  fun restoredDocumentRequiresTheOriginalPeerAndAttempt() {
    val source = singleFileSource()
    val resolver = mock<ContentResolver>()
    val uri = mock<Uri>()
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      vm.reselect(null, null, uri, resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      vm.dismissDialog()
      vm.reselect(node.StableID, "lost-attempt", uri, resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      vm.dismissDialog()

      vm.share(node, source.peers.sender)
      val id = source.sent.single().ID
      vm.reselect("another-peer", id, uri, resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      runCurrent()
      verifyNoInteractions(resolver)
      assertEquals(1, source.sent.size)
    }
  }

  @Test
  fun replacementStillRequiresMatchingMetadataAndRetriesOnlyTheFailedAttempt() {
    val source = singleFileSource()
    val uri = mock<Uri>()
    val resolver = mock<ContentResolver>()
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val wrongName = cursor("b.txt", 1)
    val wrongSize = cursor("a.txt", 2)
    val match = cursor("a.txt", 1)
    whenever(resolver.query(uri, columns, null, null, null)).thenReturn(wrongName, wrongSize, match)

    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      val id = failShare(vm, source)

      suspend fun reselect() {
        vm.reselect(node.StableID, id, uri, resolver)
        combine(vm.showDialog, vm.transfers, ::Pair).first { (error, files) ->
          error != null || files.any { it.ID != id }
        }
      }

      for (mismatch in listOf(wrongName, wrongSize)) {
        reselect()
        assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
        assertEquals(1, source.sent.size)
        verify(mismatch).close()
        vm.dismissDialog()
      }
      reselect()
      assertNull(vm.showDialog.value)
      verify(match).close()
      assertEquals(2, source.sent.size)
      assertEquals(node.StableID, source.sent.last().PeerID)
      assertSame(uri, source.sent.last().uri)
    }
  }

  @Test
  fun accountSwitchWhilePickerIsOpenInvalidatesPeersAndAttemptsEvenIfRefreshFails() {
    val source = FakeSource(listOf(file("a.txt")))
    val original = source.peers.sender
    source.peers = source.peers.copy(recent = listOf(node))
    val resolver = mock<ContentResolver>()
    val uri = mock<Uri>()
    test({ TaildropViewModel(source) }) { vm ->
      val discovery = backgroundScope.launch { vm.discover() }
      runCurrent()
      val id = failShare(vm, source)
      discovery.cancelAndJoin()

      source.netmap.value = source.netmap.value!!.copy(SelfNode = source.self.copy(User = 2))
      val next = source.netmap.currentTaildropSender()!!
      // The picker can deliver its result before either lifecycle or flow collectors restart.
      vm.retryFile(node, id)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      vm.dismissDialog()
      vm.reselect(node.StableID, id, uri, resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      runCurrent()
      verifyNoInteractions(resolver)
      assertNull(vm.peers.value)
      assertTrue(vm.transfers.value.isEmpty())
      assertEquals(1, source.loads)

      source.failDiscovery = true
      backgroundScope.launch { vm.discover() }
      runCurrent()
      assertTrue(vm.loadFailed.value)
      assertNull(vm.peers.value)
      source.failDiscovery = false
      source.peers = source.peers.copy(sender = next)
      vm.retryDiscovery()
      runCurrent()
      assertEquals(source.peers, vm.peers.value)
      vm.retryFile(node, id)
      vm.reselect(node.StableID, id, uri, resolver)
      vm.share(node, original)
      runCurrent()
      assertEquals(listOf(original), source.senders)
      verifyNoInteractions(resolver)

      // The same target is eligible for both accounts. A fresh explicit send is allowed.
      vm.share(node, next)
      assertEquals(listOf(original, next), source.senders)
    }
  }

  @Test
  fun quickSwitchBackCannotReviveAnAttemptEvenBeforeCollectorsRun() {
    val source = singleFileSource()
    val original = source.netmap.value!!
    val other = original.copy(SelfNode = source.self.copy(Key = "nodekey:" + "b".repeat(64)))
    val sender = source.peers.sender
    val resolver = mock<ContentResolver>()
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      val id = failShare(vm, source)

      // The main dispatcher and provider can both be blocked across two complete switches.
      val switches = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
      for (map in listOf(other, original)) {
        val operation =
            AccountMutations.start(switches) {
              assertNull(source.netmap.currentTaildropSender())
              source.netmap.value = map
              Result.success(Unit)
            }!!
        assertTrue(operation.isCompleted)
        operation.await().getOrThrow()
      }
      val returned = source.netmap.currentTaildropSender()!!
      assertNotEquals(sender, returned)
      assertEquals(sender.account, returned.account)
      val failed = FailedSend(sender, source.sent.single())
      assertEquals(listOf(failed.file), withFailedSends(emptyList(), listOf(failed), returned))
      assertEquals(1, source.loads)
      vm.retryFile(node, id)
      vm.reselect(node.StableID, id, mock(), resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      assertEquals(listOf(sender), source.senders)

      source.peers = source.peers.copy(sender = returned)
      runCurrent()
      verifyNoInteractions(resolver)
      assertTrue(vm.transfers.value.isEmpty())
      assertEquals(2, source.loads)
      assertEquals(source.peers, vm.peers.value)
      vm.share(node, sender)
      assertEquals(listOf(sender), source.senders)
      vm.share(node, returned)
      assertEquals(listOf(sender, returned), source.senders)
    }
  }

  @Test
  fun discoveryWaitsForAnIdleAndKnownSender() {
    val source = FakeSource()
    val original = source.netmap.value!!
    val done = CompletableDeferred<Unit>()
    test({ TaildropViewModel(source) }) { vm ->
      val operation =
          AccountMutations.start(this) {
            done.await()
            Result.success(Unit)
          }!!
      backgroundScope.launch { vm.discover() }
      runCurrent()
      assertNull(vm.peers.value)
      assertTrue(vm.loading.value)
      assertEquals(0, source.loads)
      source.netmap.value = original.copy(SelfNode = source.self.copy(Key = ""))
      done.complete(Unit)
      operation.await()
      runCurrent()
      assertTrue(vm.loadFailed.value)
      assertEquals(0, source.loads)
      source.netmap.value = original
      source.peers = source.peers.copy(sender = source.netmap.currentTaildropSender()!!)
      runCurrent()
      assertEquals(1, source.loads)
      assertEquals(source.peers, vm.peers.value)
    }
  }

  @Test
  fun aVanishedPreferredPeerDoesNotSendOrSelectADifferentTarget() {
    val source = FakeSource(listOf(file("a.txt")))
    val preferred = Tailcfg.Node(StableID = "phone", Online = true)
    val other = Tailcfg.Node(StableID = "laptop", Online = true)
    source.peers = source.peers.copy(recent = listOf(preferred), other = listOf(other))
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      val sender = source.peers.sender
      assertEquals(preferred, vm.peers.value?.find(preferred.StableID))

      source.peers = source.peers.copy(recent = emptyList())
      vm.retryDiscovery()
      runCurrent()
      assertNull(vm.peers.value?.find(preferred.StableID))
      assertEquals(other, vm.peers.value?.find(other.StableID))
      vm.share(preferred, sender)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.value)
      assertTrue(source.sent.isEmpty())
      vm.dismissDialog()
      vm.share(other, sender)
      assertEquals(other.StableID, source.sent.single().PeerID)
    }
  }

  @Test
  fun replacementChecksTheSenderAgainAfterReadingMatchingMetadata() {
    val source = singleFileSource()
    val uri = mock<Uri>()
    val resolver = mock<ContentResolver>()
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val metadata = cursor("a.txt", 1)
    whenever(resolver.query(uri, columns, null, null, null)).thenAnswer {
      source.netmap.value =
          source.netmap.value!!.copy(SelfNode = source.self.copy(StableID = "new"))
      metadata
    }
    test({ TaildropViewModel(source) }) { vm ->
      val discovery = backgroundScope.launch { vm.discover() }
      runCurrent()
      val id = failShare(vm, source)
      discovery.cancelAndJoin()
      vm.reselect(node.StableID, id, uri, resolver)
      assertEquals(ErrorDialogType.SHARE_FAILED, vm.showDialog.first { it != null })
      verify(metadata).close()
      assertEquals("new", source.netmap.value?.SelfNode?.StableID)
      assertEquals(1, source.sent.size)
    }
  }

  @Test
  fun retryToAnOfflineDeviceIsExplained() {
    val source = singleFileSource()
    test({ TaildropViewModel(source) }) { vm ->
      backgroundScope.launch { vm.discover() }
      runCurrent()
      val id = failShare(vm, source)
      vm.retryFile(node.copy(Online = false), id)
      assertEquals(ErrorDialogType.SHARE_DEVICE_NOT_CONNECTED, vm.showDialog.value)
      assertEquals(1, source.sent.size)
    }
  }

  @Test
  fun unknownFileSizeMakesTotalAndProgressUnknown() {
    val source = FakeSource(listOf(file("a", 10), file("b", -1)))
    test({ TaildropViewModel(source) }) { vm ->
      assertNull(vm.totalSize)
      assertNull(vm.transferStatusForPeer(source.requestedTransfers.value)!!.progress)
      source.requestedTransfers.value = listOf(file("a", 10), file("b", 5))
      assertEquals(15L, vm.totalSize)
    }
  }

  @Test
  fun newShareReplacesTheFilesInTheSameFlow() =
      test({ ShareRequestViewModel() }) { vm ->
        assertFalse(vm.hasRequest)
        val files = vm.files
        val slow = CompletableDeferred<List<Ipn.OutgoingFile>>()
        vm.read("peer") { slow.await() }
        runCurrent()
        assertTrue(vm.hasRequest)
        assertEquals("peer", vm.preferredPeer.value)

        val second = listOf(file("second"))
        vm.read(null) { second }
        slow.complete(listOf(file("first")))
        runCurrent()
        assertEquals(second, files.value)
        assertNull(vm.preferredPeer.value)
        assertFalse(vm.nothingToSend.value)

        vm.read(null) { emptyList() }
        runCurrent()
        assertTrue(vm.nothingToSend.value)
      }

  @Test
  fun failedSendsAreNotShownAsSent() {
    val sender = senderFor("me", 1)
    fun row(id: String, started: String) =
        file("same").copy(ID = id, Started = started, Finished = true, Succeeded = true)

    val rejected = row("rejected", "2026-03-01T12:00:00.5+02:00")
    val sent = row("sent", "2026-03-01T12:02:00+02:00")
    val unopened = row("unopened", "2026-03-01T10:01:00Z").copy(Succeeded = false)
    val failed =
        listOf(rejected.copy(Started = "2026-03-01T10:00:01Z", Succeeded = false), unopened).map {
          FailedSend(sender, it)
        }

    val rows = withFailedSends(listOf(rejected, sent), failed, sender)

    assertEquals(listOf("rejected", "unopened", "sent"), rows.map { it.ID })
    assertEquals(listOf(false, false, true), rows.map { it.Succeeded })

    // Another account must not see the names, but a row the backend still has stays corrected.
    val other = withFailedSends(listOf(rejected, sent), failed, senderFor("other", 1))
    assertEquals(listOf("rejected", "sent"), other.map { it.ID })
    assertEquals(listOf(false, true), other.map { it.Succeeded })
  }

  @Test
  fun recentRecipientsAreIsolatedWithoutReassigningNumericPreferencesOrSavingKeys() {
    val source = FakeSource()
    val sender = source.peers.sender
    val peer = Tailcfg.Node(StableID = "peer")
    val next = source.self.copy(Key = "nodekey:" + "b".repeat(64))
    source.netmap.value = source.netmap.value!!.copy(SelfNode = next)
    val other = source.netmap.currentTaildropSender()!!
    val context = mock<Context>()
    val prefs = MemoryPreferences()
    prefs.edit().putString("lastUsedByUser", """{"1":{"peer":123}}""").apply()
    whenever(context.getSharedPreferences("TaildropUsage", Context.MODE_PRIVATE)).thenReturn(prefs)
    fun recent(owner: TaildropSender) =
        TaildropUsageTracker.partitionByRecency(context, owner.account.recencyKey(), listOf(peer))
            .first

    assertTrue(recent(sender).isEmpty())
    TaildropUsageTracker.updateLastUsed(context, sender.account.recencyKey(), peer.StableID)
    assertEquals(listOf(peer), recent(sender))
    assertTrue(recent(other).isEmpty())
    val saved = checkNotNull(prefs.getString("lastUsedByUser", null))
    assertEquals(
        Json.parseToJsonElement("""{"peer":123}"""),
        Json.parseToJsonElement(saved).jsonObject["1"],
    )
    assertFalse(saved.contains(source.self.Key))
    assertFalse(sender.toString().contains(source.self.Key))
    assertFalse(sender.account.toString().contains(source.self.Key))
  }

  @Test
  fun deletingAnInactiveAccountDoesNotInterruptAQueuedBatch() = runTest {
    val source = FakeSource()
    val sender = source.peers.sender
    val files = List(3) { file("$it.txt").prepare("peer") }
    val finish = CompletableDeferred<Unit>()
    val sent = mutableListOf<String>()
    FailedSends().sendBatch(
        sender,
        files,
        currentSender = source.netmap::currentTaildropSender,
        completionHandler = { id, result ->
          result.getOrThrow()
          sent += id
        },
        recordUsage = {},
    ) { part, isCurrent ->
      when (part) {
        files.first() ->
            checkNotNull(
                AccountMutations.start(this, preserveIdentity = true) {
                  finish.await()
                  Result.success(Unit)
                },
            )
        files[1] -> {
          finish.complete(Unit)
          runCurrent()
        }
      }
      assertTrue(isCurrent())
      Result.success("")
    }
    assertEquals(files.map { it.ID }, sent)
    assertFalse(AccountMutations.state.value.busy)
  }

  @Test
  fun accountSwitchKeepsRecencyWithTheSenderAndFinishesEverySkippedFile() = runTest {
    val failures = FailedSends()
    val sender = senderFor("self", 1)
    var current = sender
    val files = List(3) { file("$it.txt").prepare("peer") }
    val sent = mutableListOf<String>()
    val results = mutableListOf<Pair<String, Boolean>>()
    val recorded = mutableListOf<TaildropAccount>()
    failures.sendBatch(
        sender,
        files,
        currentSender = { current },
        completionHandler = { id, result ->
          results += id to result.isSuccess
          if (result.isFailure) current = sender
        },
        recordUsage = { recorded += it },
    ) { file, _ ->
      sent += file.ID
      current = senderFor("self", 2)
      Result.success("ok")
    }
    assertEquals(listOf(files.first().ID), sent)
    assertEquals(listOf(sender.account), recorded)
    assertEquals(files.mapIndexed { i, file -> file.ID to (i == 0) }, results)
    assertEquals(files.drop(1).map { it.ID }, failures.sends.value.map { it.file.ID })
    val skipped = failures.sends.value
    assertEquals(
        files.drop(1).map { it.ID },
        withFailedSends(emptyList(), skipped, sender).map { it.ID },
    )
    assertTrue(withFailedSends(emptyList(), skipped, senderFor("self", 2)).isEmpty())
    assertTrue(withFailedSends(emptyList(), skipped, null).isEmpty())
  }

  @Test
  fun anUnknownSenderDoesNotOwnAnyHistory() = runTest {
    val source = FakeSource()
    val map = source.netmap.value!!
    assertEquals(source.peers.sender, source.netmap.currentTaildropSender())
    for (invalid in
        listOf(
            source.self.copy(StableID = ""),
            source.self.copy(User = 0),
            source.self.copy(Key = ""),
            source.self.copy(Key = "nodekey:" + "0".repeat(64)),
        )) {
      source.netmap.value = map.copy(SelfNode = invalid)
      assertNull(source.netmap.currentTaildropSender())
    }
    val failures = FailedSends()
    val file = file("private.txt").prepare("peer")
    val completed = mutableListOf<String>()
    failures.sendBatch(
        null,
        listOf(file),
        currentSender = { null },
        completionHandler = { id, result ->
          assertTrue(result.isFailure)
          completed += id
        },
        recordUsage = { error("Unexpected recency write") },
    ) { _, _ ->
      error("Unexpected send")
    }
    assertEquals(listOf(file.ID), completed)
    assertTrue(failures.sends.value.isEmpty())
  }

  @Test
  fun aChangedOrMissingSenderPreventsEvenTheFirstQueuedSend() = runTest {
    val sender = senderFor("self", 1)
    val files = List(2) { file("$it.txt").prepare("peer") }
    for (current in listOf(senderFor("other", 1), null)) {
      val rejected = mutableListOf<String>()
      FailedSends().sendBatch(
          sender,
          files,
          currentSender = { current },
          completionHandler = { id, result ->
            assertTrue(result.isFailure)
            rejected += id
          },
          recordUsage = { error("Unexpected recency write") },
      ) { _, _ ->
        error("Unexpected send")
      }
      assertEquals(files.map { it.ID }, rejected)
    }
  }

  @Test
  fun onlyFailedSendsAreRecordedAndTheListIsBounded() = runTest {
    val failures = FailedSends()
    val sender = senderFor("me", 1)
    assertTrue(failures.track(sender, file("sent")) { Result.success("") }.isSuccess)
    assertTrue(failures.sends.value.isEmpty())

    val rejected = file("rejected").prepare("peer")
    assertTrue(failures.track(sender, rejected) { Result.failure(Exception()) }.isFailure)
    val recorded = failures.sends.value.single()
    assertEquals(sender, recorded.sender)
    assertEquals(rejected.ID, recorded.file.ID)
    assertTrue(recorded.file.Finished)
    assertFalse(recorded.file.Succeeded)

    repeat(FailedSends.MAX) { failures.track(sender, file("$it")) { Result.failure(Exception()) } }
    assertEquals(FailedSends.MAX, failures.sends.value.size)
    assertFalse(failures.sends.value.any { it.file.ID == rejected.ID })
  }
}
