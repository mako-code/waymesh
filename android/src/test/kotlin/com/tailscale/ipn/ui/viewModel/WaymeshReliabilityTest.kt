// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.places.Place
import com.tailscale.ipn.places.PlaceAction
import com.tailscale.ipn.ui.dataSource.*
import com.tailscale.ipn.ui.model.*
import com.tailscale.ipn.util.readPreview
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WaymeshReliabilityTest {
  private val sender = MutableStateFlow<Netmap.NetworkMap?>(shareMap()).currentTaildropSender()!!

  private fun shareMap() =
      Netmap.NetworkMap(
          Tailcfg.Node(StableID = "self", User = 1, Key = "nodekey:" + "a".repeat(64)),
          emptyList(),
          "test",
          emptyMap(),
          false,
      )

  @Test
  fun singleRetryKeepsSuccessfulSiblingAndIgnoresDoubleTap() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val node = Tailcfg.Node(StableID = "peer", Online = true)
    val batches = mutableListOf<List<Ipn.OutgoingFile>>()
    val callbacks = mutableListOf<(String, Result<String>) -> Unit>()
    val originals =
        List(2) {
          Ipn.OutgoingFile(Name = "same.txt", DeclaredSize = 32).apply {
            uri = org.mockito.kotlin.mock()
          }
        }
    val source =
        object : TaildropDataSource {
          override val netmap = MutableStateFlow<Netmap.NetworkMap?>(shareMap())
          override val state = MutableStateFlow(Ipn.State.Running)
          override val vpnActive = MutableStateFlow(true)
          override val requestedTransfers = MutableStateFlow(originals)
          override val outgoingFiles = MutableStateFlow<List<Ipn.OutgoingFile>?>(null)

          override fun loadPeers(
              scope: CoroutineScope,
              completionHandler: (Result<TaildropPeers>) -> Unit,
          ) = completionHandler(Result.success(TaildropPeers(sender, emptyList(), listOf(node))))

          override fun startVPN() = Unit

          override fun sendFiles(
              sender: TaildropSender,
              peer: Tailcfg.Node,
              files: List<Ipn.OutgoingFile>,
              completionHandler: (String, Result<String>) -> Unit,
          ) {
            batches += files
            callbacks += completionHandler
          }
        }
    val vm = TaildropViewModel(source)
    val discovery = backgroundScope.launch { vm.discover() }
    try {
      runCurrent()
      vm.share(node, sender)
      val (ok, bad) = batches.single()
      source.outgoingFiles.value =
          listOf(
              ok.copy(Finished = true, Succeeded = true),
              bad.copy(Finished = true, Succeeded = true),
          )
      callbacks.first()(ok.ID, Result.success("ok"))
      callbacks.first()(bad.ID, Result.failure(Exception()))
      runCurrent()
      source.outgoingFiles.value = emptyList()
      runCurrent()
      vm.retryFile(node, ok.ID)
      vm.retryFile(node, bad.ID)
      vm.retryFile(node, bad.ID)
      assertEquals(2, batches.size)
      val retry = batches.last().single()
      assertSame(originals[1].uri, retry.uri)
      assertNotEquals(bad.ID, retry.ID)
      callbacks.last()(retry.ID, Result.success("ok"))
      source.outgoingFiles.value = listOf(retry.copy(Finished = true, Succeeded = true))
      runCurrent()
      assertEquals(setOf(ok.ID, retry.ID), vm.transfers.value.map { it.ID }.toSet())
      assertTrue(vm.transfers.value.all { it.Succeeded })
    } finally {
      discovery.cancelAndJoin()
      vm.viewModelScope.coroutineContext.job.cancelAndJoin()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun placeActionsOnlyRunAtNewCrossings() {
    val home = Place("one", "Home", 0.0, 0.0, 250, PlaceAction.DISCONNECT, PlaceAction.CONNECT)
    assertEquals(PlaceAction.CONNECT, home.actionFor(false))
    assertEquals(PlaceAction.DISCONNECT, home.actionFor(true))
    assertEquals(PlaceAction.KEEP, home.copy(inside = true).actionFor(true))
    assertEquals(PlaceAction.KEEP, home.copy(inside = false).actionFor(false))
    assertEquals(PlaceAction.KEEP, home.copy(enabled = false).actionFor(true))
    assertEquals(PlaceAction.KEEP, home.copy(enabled = false).actionFor(false))
  }

  @Test
  fun subnetPrefixLengthsAreBoundedByAddressFamily() {
    assertTrue(SubnetRoutingViewModel.isValidCIDR("192.0.2.0/24"))
    assertTrue(SubnetRoutingViewModel.isValidCIDR("2001:db8::/32"))
    assertFalse(SubnetRoutingViewModel.isValidCIDR("192.0.2.0/33"))
    assertFalse(SubnetRoutingViewModel.isValidCIDR("2001:db8::/129"))
  }

  @Test
  fun openingSubnetsIsReadOnlyAndFailedToggleStaysOff() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    var writes = 0
    val data =
        object : SubnetRoutingDataSource {
          override val prefs = MutableStateFlow<Ipn.Prefs?>(null)

          override fun reloadPrefs(scope: CoroutineScope, callback: (Result<Ipn.Prefs>) -> Unit) =
              error("Unexpected read")

          override fun editPrefs(
              scope: CoroutineScope,
              prefsOut: Ipn.MaskedPrefs,
              callback: (Result<Ipn.Prefs>) -> Unit,
          ) {
            writes++
            callback(Result.failure(Exception("rejected")))
          }
        }
    val vm = SubnetRoutingViewModel(data)
    try {
      runCurrent()
      data.prefs.value = Ipn.Prefs(RouteAll = false)
      runCurrent()
      assertEquals(0, writes)
      vm.toggleUseSubnets(true)
      assertEquals(1, writes)
      assertFalse(vm.routeAll.value)
      assertEquals("rejected", vm.currentError.value)
    } finally {
      vm.viewModelScope.cancel()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun previewLimitsApplyEvenIfTheProviderUnderreportsLength() {
    val limit = 65536
    val bytes = ByteArray(limit) { it.toByte() }
    assertArrayEquals(bytes, bytes.inputStream().readPreview(limit))
    val large = ByteArray(limit * 4).inputStream()
    assertNull(large.readPreview(limit))
    assertEquals(limit * 3 - 1, large.available())
  }

  @Test
  fun changingModeNeverReversesAnExistingSelection() {
    val initial = AppRules(false, setOf("one"))
    val draft = initial.toggle("two").toggle("one")
    assertEquals(setOf("two"), draft.packages)
    assertEquals(setOf("one"), initial.packages)
    val included = draft.changeMode()
    assertTrue(included.include)
    assertTrue(included.packages.isEmpty())
    assertFalse(included.valid)
    assertTrue(included.toggle("one").valid)
    assertTrue(included.changeMode().valid)
  }

  @Test
  fun failureToSaveExitNodeIsReported() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val writes = mutableListOf<Ipn.MaskedPrefs>()
    val source =
        object : ExitNodePickerDataSource {
          override val netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
          override val prefs = MutableStateFlow<Ipn.Prefs?>(null)

          override fun editPrefs(
              scope: CoroutineScope,
              prefsOut: Ipn.MaskedPrefs,
              callback: (Result<Ipn.Prefs>) -> Unit,
          ) {
            writes += prefsOut
            callback(Result.failure(IllegalStateException("rejected")))
          }
        }
    val vm = ExitNodePickerViewModel(source)
    val observer =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.choices.collect {} }
    try {
      assertEquals("no prefs", vm.toggleAllowLANAccess(true).exceptionOrNull()?.message)
      assertTrue(writes.isEmpty())

      val exit =
          Tailcfg.Node(
              StableID = "id",
              Name = "label",
              Online = true,
              AllowedIPs = listOf("0.0.0.0/0", "::/0"),
          )
      source.prefs.value = Ipn.Prefs(ExitNodeAllowLANAccess = false)
      source.netmap.value =
          Netmap.NetworkMap(
              Tailcfg.Node(StableID = "self"),
              listOf(exit),
              "test",
              emptyMap(),
              false,
          )
      val available = vm.choices.first { it.loaded }.tailnetNodes.single()
      val result = vm.setExitNode(available)
      assertEquals("rejected", result.exceptionOrNull()?.message)
      assertEquals("id", writes.single().ExitNodeID)
      assertFalse(vm.choices.value.anyActive)

      val lan = vm.toggleAllowLANAccess(true)
      assertEquals("rejected", lan.exceptionOrNull()?.message)
      assertEquals(2, writes.size)
      assertEquals(true, writes.last().ExitNodeAllowLANAccessSet)
      assertEquals(true, writes.last().ExitNodeAllowLANAccess)
      assertEquals(false, source.prefs.value?.ExitNodeAllowLANAccess)
    } finally {
      observer.cancel()
      vm.viewModelScope.cancel()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun reloadKeepsShownPeersWithoutProgressOrErrors() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val requests = mutableListOf<(Result<TaildropPeers>) -> Unit>()
    val source =
        object : TaildropDataSource {
          override val netmap = MutableStateFlow<Netmap.NetworkMap?>(shareMap())
          override val requestedTransfers = MutableStateFlow<List<Ipn.OutgoingFile>>(emptyList())
          override val outgoingFiles = MutableStateFlow<List<Ipn.OutgoingFile>?>(null)
          override val state = MutableStateFlow(Ipn.State.Running)
          override val vpnActive = MutableStateFlow(true)

          override fun loadPeers(
              scope: CoroutineScope,
              completionHandler: (Result<TaildropPeers>) -> Unit,
          ) {
            requests += completionHandler
          }

          override fun sendFiles(
              sender: TaildropSender,
              peer: Tailcfg.Node,
              files: List<Ipn.OutgoingFile>,
              completionHandler: (String, Result<String>) -> Unit,
          ) = error("Unexpected transfer")

          override fun startVPN() = error("Unexpected restart")
        }
    val phone = Tailcfg.Node(StableID = "phone", Online = true)
    val laptop = Tailcfg.Node(StableID = "laptop", Online = false)
    val vm = TaildropViewModel(source)
    val job = backgroundScope.launch { vm.discover() }
    try {
      runCurrent()
      assertTrue(vm.loading.value)
      val peers = TaildropPeers(sender, listOf(phone), listOf(laptop))
      requests[0](Result.success(peers))
      runCurrent()
      assertFalse(vm.loading.value)

      source.netmap.value = shareMap().copy(Peers = listOf(phone))
      runCurrent()
      assertFalse(vm.loading.value)
      requests[1](Result.failure(Exception("backend busy")))
      runCurrent()
      assertFalse(vm.loadFailed.value)
      assertEquals(peers, vm.peers.value)

      source.state.value = Ipn.State.Stopped
      runCurrent()
      source.state.value = Ipn.State.Running
      runCurrent()
      assertTrue(vm.loading.value)
      requests[2](Result.failure(Exception("backend busy")))
      runCurrent()
      assertTrue(vm.loadFailed.value)
    } finally {
      job.cancelAndJoin()
      vm.viewModelScope.coroutineContext.job.cancelAndJoin()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun shareTargetsTrackPresenceAndMembershipButIgnoreEndpoints() = runTest {
    val phone = Tailcfg.Node(ID = 2, StableID = "phone", Online = true)
    val map =
        Netmap.NetworkMap(
            SelfNode = Tailcfg.Node(StableID = "self"),
            Peers = listOf(phone),
            Domain = "example.ts.net",
            UserProfiles = emptyMap(),
            TKAEnabled = false,
        )
    val changes =
        flowOf(
                map,
                map.copy(Peers = listOf(phone.copy(Endpoints = listOf("[::1]:41641")))),
                map.copy(Peers = listOf(phone.copy(Online = false))),
                map.copy(Peers = listOf(phone.copy(Online = false), Tailcfg.Node(StableID = "pc"))),
            )
            .fileTargetChanges()
            .toList()
    assertEquals(
        listOf(
            mapOf("phone" to true),
            mapOf("phone" to false),
            mapOf("phone" to false, "pc" to null),
        ),
        changes,
    )
  }

  @Test
  fun shareTargetsReloadForDisplayAndAccountChangesWithUnchangedPresence() = runTest {
    val self = shareMap().SelfNode
    val phone = Tailcfg.Node(StableID = "phone", Name = "old", Online = true, User = 1)
    val renamed = phone.copy(ComputedName = "new")
    val updated = renamed.copy(Hostinfo = Tailcfg.Hostinfo(OS = "Android"))
    val map = Netmap.NetworkMap(self, listOf(phone), "test", emptyMap(), false)
    val changes =
        flowOf(
                map,
                map.copy(Peers = listOf(renamed)),
                map.copy(Peers = listOf(updated)),
                map.copy(Peers = listOf(updated.copy(User = 2))),
                map.copy(Peers = listOf(updated.copy(User = 2)), SelfNode = self.copy(User = 2)),
                map.copy(
                    Peers = listOf(updated.copy(User = 2)),
                    SelfNode = self.copy(User = 2, StableID = "new-self"),
                ),
                map.copy(
                    Peers = listOf(updated.copy(User = 2)),
                    SelfNode =
                        self.copy(
                            User = 2,
                            StableID = "new-self",
                            Key = "nodekey:" + "b".repeat(64),
                        ),
                ),
            )
            .fileTargetChanges()
            .toList()
    assertEquals(List(7) { mapOf("phone" to true) }, changes)
  }

  @Test
  fun discoverySleepsUntilAnEventAndCancelsStaleRequests() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val requests = mutableListOf<(Result<TaildropPeers>) -> Unit>()
    val source =
        object : TaildropDataSource {
          override val netmap = MutableStateFlow<Netmap.NetworkMap?>(shareMap())
          override val requestedTransfers = MutableStateFlow<List<Ipn.OutgoingFile>>(emptyList())
          override val outgoingFiles = MutableStateFlow<List<Ipn.OutgoingFile>?>(null)
          override val state = MutableStateFlow(Ipn.State.Running)
          override val vpnActive = MutableStateFlow(true)

          override fun loadPeers(
              scope: CoroutineScope,
              completionHandler: (Result<TaildropPeers>) -> Unit,
          ) {
            requests += completionHandler
          }

          override fun sendFiles(
              sender: TaildropSender,
              peer: Tailcfg.Node,
              files: List<Ipn.OutgoingFile>,
              completionHandler: (String, Result<String>) -> Unit,
          ) = error("Unexpected transfer")

          override fun startVPN() = error("Unexpected restart")
        }
    val vm = TaildropViewModel(source)
    val job = backgroundScope.launch { vm.discover() }
    try {
      runCurrent()
      assertEquals(1, requests.size)
      val peers = TaildropPeers(sender, emptyList(), emptyList())
      requests[0](Result.success(peers))
      runCurrent()
      advanceTimeBy(600_000)
      assertEquals(1, requests.size)
      source.netmap.value = shareMap().copy(Peers = listOf(Tailcfg.Node(StableID = "phone")))
      runCurrent()
      vm.retryDiscovery()
      runCurrent()
      assertEquals(3, requests.size)
      requests[2](Result.success(peers))
      requests[1](Result.failure(Exception("stale")))
      runCurrent()
      assertFalse(vm.loadFailed.value)
      assertFalse(vm.loading.value)
      source.state.value = Ipn.State.Stopped
      runCurrent()
      vm.retryDiscovery()
      runCurrent()
      assertEquals(3, requests.size)
      job.cancelAndJoin()
      source.state.value = Ipn.State.Running
      runCurrent()
      assertEquals(3, requests.size)
    } finally {
      job.cancelAndJoin()
      vm.viewModelScope.coroutineContext.job.cancelAndJoin()
      Dispatchers.resetMain()
    }
  }
}
