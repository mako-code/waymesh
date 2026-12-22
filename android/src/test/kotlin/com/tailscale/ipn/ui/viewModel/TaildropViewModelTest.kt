// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.FailedSend
import com.tailscale.ipn.ui.dataSource.FailedSends
import com.tailscale.ipn.ui.dataSource.TaildropDataSource
import com.tailscale.ipn.ui.dataSource.TaildropPeers
import com.tailscale.ipn.ui.dataSource.withFailedSends
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.ErrorDialogType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaildropViewModelTest {
  private class FakeSource(files: List<Ipn.OutgoingFile> = emptyList()) : TaildropDataSource {
    override val requestedTransfers = MutableStateFlow(files)
    override val state = MutableStateFlow(Ipn.State.Running)
    override val vpnActive = MutableStateFlow(true)
    override val outgoingFiles = MutableStateFlow<List<Ipn.OutgoingFile>?>(null)
    var loads = 0
    val sent = mutableListOf<Ipn.OutgoingFile>()
    lateinit var done: (String, Result<String>) -> Unit

    override fun loadPeers(
        scope: CoroutineScope,
        completionHandler: (Result<TaildropPeers>) -> Unit,
    ) {
      loads++
      completionHandler(Result.success(TaildropPeers(emptyList(), emptyList())))
    }

    override fun sendFiles(
        peer: Tailcfg.Node,
        files: List<Ipn.OutgoingFile>,
        completionHandler: (String, Result<String>) -> Unit,
    ) {
      sent += files
      done = completionHandler
    }

    override fun startVPN() = Unit
  }

  private fun file(name: String, size: Long = 1) =
      Ipn.OutgoingFile(Name = name, DeclaredSize = size).apply { uri = org.mockito.kotlin.mock() }

  private fun <T : ViewModel> test(vm: () -> T, block: suspend TestScope.(T) -> Unit) = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val model = vm()
    try {
      block(model)
    } finally {
      model.viewModelScope.cancel()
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
  fun retryToAnOfflineDeviceIsExplained() {
    val source = FakeSource(listOf(file("a.txt")))
    test({ TaildropViewModel(source) }) { vm ->
      runCurrent()
      val node = Tailcfg.Node(StableID = "peer", Online = true)
      vm.share(node)
      val id = source.sent.single().ID
      source.done(id, Result.failure(Exception()))
      runCurrent()
      vm.dismissDialog()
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
    fun row(id: String, started: String, done: Boolean = true) =
        file("same").copy(ID = id, Started = started, Finished = done, Succeeded = done)

    val rejected = row("rejected", "2026-03-01T12:00:00.5+02:00")
    val sent = row("sent", "2026-03-01T12:02:00+02:00")
    val unopened = row("unopened", "2026-03-01T10:01:00Z").copy(Succeeded = false)
    val failed =
        listOf(rejected.copy(Started = "2026-03-01T10:00:01Z", Succeeded = false), unopened).map {
          FailedSend("me", it)
        }

    val rows = withFailedSends(listOf(rejected, sent), failed, "me")

    assertEquals(listOf("rejected", "unopened", "sent"), rows.map { it.ID })
    assertEquals(listOf(false, false, true), rows.map { it.Succeeded })

    // Another account must not see the names, but a row the backend still has stays corrected.
    val other = withFailedSends(listOf(rejected, sent), failed, "other")
    assertEquals(listOf("rejected", "sent"), other.map { it.ID })
    assertEquals(listOf(false, true), other.map { it.Succeeded })
  }

  @Test
  fun onlyFailedSendsAreRecordedAndTheListIsBounded() = runTest {
    val failures = FailedSends()
    assertTrue(failures.track("me", file("sent")) { Result.success("") }.isSuccess)
    assertTrue(failures.sends.value.isEmpty())

    val rejected = file("rejected").prepare("peer")
    assertTrue(failures.track("me", rejected) { Result.failure(Exception()) }.isFailure)
    val recorded = failures.sends.value.single()
    assertEquals("me", recorded.sender)
    assertEquals(rejected.ID, recorded.file.ID)
    assertTrue(recorded.file.Finished)
    assertFalse(recorded.file.Succeeded)

    repeat(FailedSends.MAX) { failures.track("me", file("$it")) { Result.failure(Exception()) } }
    assertEquals(FailedSends.MAX, failures.sends.value.size)
    assertFalse(failures.sends.value.any { it.file.ID == rejected.ID })
  }
}
