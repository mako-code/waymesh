// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.PeerDetailsDataSource
import com.tailscale.ipn.ui.model.Favorites
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.PeerSet
import com.tailscale.ipn.ui.util.flag
import com.tailscale.ipn.ui.util.withPinnedSection
import com.tailscale.ipn.ui.view.refreshPeerTimes
import com.tailscale.ipn.ui.view.showExitNodeAction
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

class DeviceListUpdatesTest {
  private val self = Tailcfg.Node(ID = 1, StableID = "self")
  private val peer = Tailcfg.Node(ID = 2, StableID = "peer", Name = "server", Online = true)
  private val initial = Netmap.NetworkMap(self, listOf(peer), "test", emptyMap())

  @Test
  fun homeFiltersKeepPinOrderAndExcludeThisPhoneWithoutChangingTvGroups() {
    val offline = peer.copy(StableID = "offline", Online = false)
    val unknown = peer.copy(StableID = "unknown", Online = null)
    val groups =
        listOf(PeerSet(1, null, listOf(self, peer, unknown, offline)))
            .withPinnedSection(listOf("self", "offline", "missing", "peer"))
    val devices = HomeDevices(self.StableID, groups)
    assertEquals(listOf(offline, peer, unknown), devices.all)
    assertEquals(listOf(peer), devices.online)
    assertEquals(setOf("offline", "peer"), devices.pinned)
    assertEquals(self, devices.groups.first().nodes.first())
  }

  @Test
  fun homeSnapshotDoesNotReuseRowsWhenTheSameNetworkChangesIdentity() {
    val groups = listOf(PeerSet(1, null, listOf(self, peer)))
    val original = HomeDevices(self.StableID, groups)
    val changed = HomeDevices(peer.StableID, groups)
    assertNotEquals(original, changed)
    assertEquals(listOf(self), changed.all)
    assertEquals(listOf(peer), original.all)
    assertTrue(HomeDevices(null, emptyList()).all.isEmpty())
  }

  @Test
  fun searchResultsBelongToTheProfileThatBuiltTheIndex() {
    val groups = listOf(PeerSet(1, null, listOf(peer)))
    val results = SearchPeers(self.StableID, groups)
    assertSame(groups, results.groupsFor(self.StableID))
    assertTrue(results.groupsFor(null).isEmpty())
    assertTrue(results.groupsFor("other").isEmpty())
    // StateFlow must publish the new identity even with identical matching rows.
    val switched = SearchPeers("other", groups)
    assertNotEquals(results, switched)
    assertSame(groups, switched.groupsFor("other"))
  }

  @Test
  fun pendingDeviceActionsRecheckTheRawMapBeforeTheListRecomposes() {
    val state = MutableStateFlow(Ipn.State.Running)
    val map = MutableStateFlow<Netmap.NetworkMap?>(initial)
    val vm =
        mock<MainViewModel> {
          on { ipnState } doReturn state
          on { netmap } doReturn map
          on { selfNode } doReturn MutableStateFlow(self)
          on { isVpnActive } doReturn MutableStateFlow(false)
        }
    val renderedId = self.StableID
    val select = { vm.peerForAction(renderedId, peer.StableID) }
    assertSame(peer, select())
    assertSame(self, vm.peerForAction(renderedId, self.StableID))
    assertNull(vm.peerForAction(null, peer.StableID))

    state.value = Ipn.State.NoState
    assertNull(select())
    map.value = initial.copy(SelfNode = self.copy(StableID = "another"))
    state.value = Ipn.State.Running
    assertNull(select())
    map.value = null
    assertNull(select())
    map.value = initial.copy(Peers = emptyList())
    assertNull(select())
    val updated = peer.copy(Name = "renamed")
    map.value = initial.copy(Peers = listOf(updated))
    assertSame(updated, select())
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun logoutClearsRowsBeforeTheNextProfileEvenIfTheBusRetainsItsSnapshot() = runTest {
    val state = MutableStateFlow(Ipn.State.Running)
    val map = MutableStateFlow<Netmap.NetworkMap?>(initial)
    val rows = mutableListOf<Netmap.NetworkMap?>()
    backgroundScope.launch { state.runningNetworkMap(map).deviceListUpdates().toList(rows) }
    runCurrent()
    assertEquals(listOf(initial), rows)
    state.value = Ipn.State.NeedsLogin
    runCurrent()
    assertEquals(listOf(initial, null), rows)
    assertEquals(0, map.subscriptionCount.value)
    val other = initial.copy(SelfNode = self.copy(StableID = "another"), Peers = emptyList())
    map.value = other
    state.value = Ipn.State.Starting
    runCurrent()
    assertEquals(listOf(initial, null), rows)
    state.value = Ipn.State.Running
    runCurrent()
    assertEquals(listOf(initial, null, other), rows)
  }

  @Test
  fun transportUpdatesSkipSortingAndNextMeaningfulUpdateRetainsLatestPeer() = runTest {
    val moved = peer.copy(Endpoints = listOf("192.0.2.1:2345"))
    val remote = initial.copy(Peers = listOf(moved))
    val local = remote.copy(SelfNode = self.copy(LastSeen = "2026-03-01T10:00:00Z"))
    val offline = local.copy(Peers = listOf(moved.copy(Online = false)))
    val input = listOf(null, initial, remote, local, offline, null)
    val results = input.asFlow().deviceListUpdates().toList()
    assertEquals(listOf(null, initial, offline, null), results)
    assertSame(offline, results[2])
    assertNull(initial.Peers!!.single().Endpoints)
  }

  @Test
  fun transportChangeNeverMasksIdentityAccessOrDisplayChanges() = runTest {
    val moved = peer.copy(LastSeen = "2026-03-01T10:00:00Z")
    val changes =
        listOf(
            initial.copy(SelfNode = self.copy(StableID = "new")),
            initial.copy(SelfNode = self.copy(KeyExpiry = "2026-04-10T12:00:00Z")),
            initial.copy(Peers = listOf(moved.copy(Key = "rotated"))),
            initial.copy(Peers = listOf(moved.copy(CapMap = mapOf("test" to null)))),
            initial.copy(Peers = listOf(moved.copy(Addresses = listOf("192.0.2.2")))),
            initial.copy(Peers = listOf(moved.copy(ComputedName = "new-name"))),
            initial.copy(Peers = emptyList()),
            initial.copy(UserProfiles = mapOf("1" to Tailcfg.UserProfile(ID = 1))),
            initial.copy(Domain = "other"),
        )
    for (change in changes) {
      val pair = listOf(initial, change)
      assertEquals(pair, pair.asFlow().deviceListUpdates().toList())
    }
  }

  @Test
  fun exitLabelsAndStateFollowActivePriorManagedAndMissingPeers() {
    val peer = peer.copy(AllowedIPs = listOf("0.0.0.0/0", "::/0"))
    val initial = initial.copy(Peers = listOf(peer))
    val active = Ipn.Prefs(ExitNodeID = peer.StableID)
    val prior = Ipn.Prefs(InternalExitNodePrior = peer.StableID)
    val offline = initial.copy(Peers = listOf(peer.copy(Online = false)))
    assertEquals(
        ExitStatus(NodeState.ACTIVE_AND_RUNNING, "server", exitID = "peer", selfID = "self"),
        resolveExitStatus(active, initial, false),
    )
    val selected = resolveExitStatus(prior, initial, false)
    assertEquals(
        ExitStatus(
            NodeState.ACTIVE_NOT_RUNNING,
            displayName = "server",
            exitID = "peer",
            selfID = "self",
        ),
        selected,
    )
    val renamed = initial.copy(Peers = listOf(peer.copy(Name = "renamed")))
    val updated = resolveExitStatus(prior, renamed, false)
    assertNotEquals(selected, updated)
    assertNull(updated?.name)
    assertEquals("renamed", updated?.displayName)
    assertEquals("server", resolveExitStatus(prior, offline, true)?.displayName)
    assertEquals(NodeState.OFFLINE_ENABLED, resolveExitStatus(active, offline, false)?.state)
    assertEquals(NodeState.OFFLINE_DISABLED, resolveExitStatus(prior, offline, false)?.state)
    assertEquals(NodeState.OFFLINE_MDM, resolveExitStatus(active, offline, true)?.state)
    assertNull(resolveExitStatus(active, null, false))
    assertNull(resolveExitStatus(null, initial, false))
    assertEquals(ExitStatus(NodeState.NONE), resolveExitStatus(Ipn.Prefs(), initial, false))
    val auto = Ipn.Prefs(ExitNodeID = "auto:any")
    assertEquals(
        ExitStatus(NodeState.WAITING, exitID = "auto:any", selfID = "self"),
        resolveExitStatus(auto, initial, true),
    )
    val gone = initial.copy(Peers = emptyList())
    val revoked = initial.copy(Peers = listOf(peer.copy(AllowedIPs = null)))
    assertNull(resolveExitStatus(active, gone, false)?.displayName)
    assertEquals("server", resolveExitStatus(active, revoked, false)?.displayName)
    for (lost in listOf(gone, revoked)) {
      assertEquals(NodeState.OFFLINE_ENABLED, resolveExitStatus(active, lost, false)?.state)
      assertEquals(NodeState.OFFLINE_MDM, resolveExitStatus(active, lost, true)?.state)
    }
    assertEquals(ExitStatus(NodeState.NONE), resolveExitStatus(prior, gone, false))
    val advertising = Ipn.Prefs(AdvertiseRoutes = listOf("0.0.0.0/0", "::/0"))
    assertEquals(
        ExitStatus(NodeState.RUNNING_AS_EXIT_NODE, selfID = "self"),
        resolveExitStatus(advertising, initial, false),
    )
  }

  @Test
  fun advertisingTakesPrecedenceOverEverySavedExitOnTvAndPhone() {
    val defaults = listOf("0.0.0.0/0", "::/0")
    val prefs = Ipn.Prefs(InternalExitNodePrior = peer.StableID, AdvertiseRoutes = defaults)
    val gateway = peer.copy(AllowedIPs = defaults)
    for (saved in listOf(gateway, gateway.copy(Online = false), peer)) {
      val map = initial.copy(Peers = listOf(saved))
      for (policy in listOf(null, "forced")) {
        val status = resolveExitStatus(prefs, map, policy != null)!!
        assertEquals(NodeState.RUNNING_AS_EXIT_NODE, status.state)
        assertNull(status.name)
        assertNull(status.displayName)
        assertTrue(showExitNodeAction(status.state, policy))
        assertEquals(ExitAction.STOP, status.actionFor(prefs, map, policy != null))
        assertNull(status.actionFor(prefs.copy(AdvertiseRoutes = null), map, false))
        assertNull(status.actionFor(prefs, map.copy(SelfNode = self.copy(StableID = "new")), false))
      }
    }
  }

  @Test
  fun aSavedPeerMustStillOfferExitRoutesAndBeOnlineToEnableIt() {
    val prefs = Ipn.Prefs(InternalExitNodePrior = peer.StableID)
    val gateway = peer.copy(AllowedIPs = listOf("0.0.0.0/0", "::/0"))
    val revoked = resolveExitStatus(prefs, initial, false)!!
    assertEquals(NodeState.NONE, revoked.state)
    assertNull(revoked.name)
    assertNull(revoked.displayName)
    assertFalse(showExitNodeAction(revoked.state, null))

    for (online in listOf(false, null)) {
      val map = initial.copy(Peers = listOf(gateway.copy(Online = online)))
      val prior = resolveExitStatus(prefs, map, false)!!
      assertEquals(NodeState.OFFLINE_DISABLED, prior.state)
      assertNull(prior.name)
      assertEquals("server", prior.displayName)
      assertFalse(showExitNodeAction(prior.state, null))
      assertNull(prior.actionFor(prefs, map, false))
      assertFalse(exitNodeChoices(map, prefs).tailnetNodes.single().online)
    }
  }

  @Test
  fun tvTapRechecksIdentityEligibilityAndDirectionAgainstTheCurrentMap() {
    val defaults = listOf("0.0.0.0/0", "::/0")
    val gateway = peer.copy(AllowedIPs = defaults)
    val other = gateway.copy(ID = 3, StableID = "other")
    val prefs = Ipn.Prefs(InternalExitNodePrior = gateway.StableID)
    val map = initial.copy(Peers = listOf(gateway, other))
    val saved = resolveExitStatus(prefs, map, false)!!
    assertEquals(ExitAction.ENABLE, saved.actionFor(prefs, map, false))
    assertTrue(showExitNodeAction(saved.state, null))
    assertNull(saved.actionFor(prefs, map, true))
    assertNull(saved.actionFor(prefs, null, false))
    assertNull(saved.actionFor(prefs, initial, false))
    assertNull(saved.actionFor(prefs.copy(AdvertiseRoutes = defaults), map, false))
    assertNull(saved.actionFor(prefs.copy(InternalExitNodePrior = other.StableID), map, false))
    assertNull(saved.actionFor(prefs, map.copy(SelfNode = self.copy(StableID = "new")), false))
    val offline = map.copy(Peers = listOf(gateway.copy(Online = false)))
    assertNull(saved.actionFor(prefs, offline, false))

    val active = prefs.copy(ExitNodeID = gateway.StableID)
    assertNull(saved.actionFor(active, map, false))
    val enabled = resolveExitStatus(active, map, false)!!
    assertNull(enabled.actionFor(prefs, map, false))
    assertNull(enabled.actionFor(active.copy(ExitNodeID = other.StableID), map, false))
    assertNull(enabled.actionFor(active, map, true))

    // Missing presence information does not invalidate an already active peer.
    val unknown = map.copy(Peers = listOf(gateway.copy(Online = null)))
    assertEquals(enabled, resolveExitStatus(active, unknown, false))
    for (current in listOf(map, unknown, offline, initial, map.copy(Peers = emptyList()))) {
      val status = resolveExitStatus(active, current, false)!!
      assertTrue(showExitNodeAction(status.state, null))
      assertEquals(ExitAction.DISABLE, status.actionFor(active, current, false))
    }
    val waiting = active.copy(ExitNodeID = "auto:any")
    assertEquals(
        ExitAction.DISABLE,
        resolveExitStatus(waiting, map, false)!!.actionFor(waiting, map, false),
    )
  }

  @Test
  fun deviceActionsComeFromTheSameMapAsTheSelectedPeer() {
    val mine = initial.selectionFor(peer.StableID)!!
    assertTrue(mine.sameOwner)
    assertFalse(mine.isSelf)
    assertTrue(initial.selectionFor(self.StableID)!!.isSelf)
    val switched = initial.copy(SelfNode = self.copy(User = 123))
    assertFalse(switched.selectionFor(peer.StableID)!!.sameOwner)
    assertNull(switched.copy(Peers = emptyList()).selectionFor(peer.StableID))
    assertNull(null.selectionFor(peer.StableID))
  }

  @Test
  fun selfRequiresALiveTunnelEvenWhenTheRetainedMapSaysOnline() {
    val retained = initial.copy(SelfNode = self.copy(Online = true))
    val local = retained.selectionFor(self.StableID)!!
    assertTrue(local.connected(Ipn.State.Running, true))
    assertFalse(local.connected(Ipn.State.Stopped, true))
    assertFalse(local.connected(Ipn.State.Running, false))
    assertTrue(initial.selectionFor(self.StableID)!!.connected(Ipn.State.Running, true))
    assertTrue(retained.selectionFor(peer.StableID)!!.connected(Ipn.State.Stopped, false))
    val offline = initial.copy(Peers = listOf(peer.copy(Online = false)))
    assertFalse(offline.selectionFor(peer.StableID)!!.connected(Ipn.State.Running, true))
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun relativeTimesRefreshEachMinuteAndImmediatelyOnResume() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val owner =
        object : LifecycleOwner {
          override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
    Dispatchers.setMain(dispatcher)
    try {
      var refreshes = 0
      launch(dispatcher) { owner.lifecycle.refreshPeerTimes { refreshes++ } }
      owner.lifecycle.currentState = Lifecycle.State.RESUMED
      assertEquals(1, refreshes)
      advanceTimeBy(60_000)
      runCurrent()
      assertEquals(2, refreshes)
      owner.lifecycle.currentState = Lifecycle.State.STARTED
      advanceTimeBy(120_000)
      runCurrent()
      assertEquals(2, refreshes)
      owner.lifecycle.currentState = Lifecycle.State.RESUMED
      assertEquals(3, refreshes)
    } finally {
      try {
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
          owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        } else {
          // An initialized lifecycle can't be destroyed. Stop its observer before resetting Main.
          coroutineContext.cancelChildren()
        }
      } finally {
        Dispatchers.resetMain()
      }
    }
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun homeKeepsItsRowsWhileTheAppIsInTheBackground() = runTest {
    val rows = MutableStateFlow("rows").stateIn(backgroundScope, RetainedDevices, "")
    val screen = launch { rows.collect {} }
    runCurrent()
    screen.cancel()
    advanceTimeBy(60_000)
    runCurrent()
    assertEquals("rows", rows.value)
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun stalledStartIsForgottenOnceTheEngineMovesOn() = runTest {
    val state = MutableStateFlow(Ipn.State.Starting)
    val stalled = state.startStalled().stateIn(backgroundScope, SharingStarted.Eagerly, false)
    advanceTimeBy(11_999)
    runCurrent()
    assertFalse(stalled.value)
    advanceTimeBy(1)
    runCurrent()
    assertTrue(stalled.value)
    state.value = Ipn.State.Running
    runCurrent()
    assertFalse(stalled.value)
    advanceTimeBy(60_000)
    assertFalse(stalled.value)
    // The next start gets its own full wait.
    state.value = Ipn.State.Starting
    advanceTimeBy(11_999)
    runCurrent()
    assertFalse(stalled.value)
    advanceTimeBy(1)
    runCurrent()
    assertTrue(stalled.value)
  }

  private class DetailsSource(initial: Netmap.NetworkMap? = null) : PeerDetailsDataSource {
    override val netmap = MutableStateFlow(initial)
    override val state = MutableStateFlow(Ipn.State.Running)
    override val vpnActive = MutableStateFlow(true)
    override val favorites = MutableStateFlow<Favorites?>(null)
    override val isWritingFavorites = MutableStateFlow(false)

    override fun toggleFavorite(id: String) = Unit
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun missingDeviceIsNotReportedBeforeTheMapArrives() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = DetailsSource()
    val vm = PeerDetailsViewModel(peer.StableID, mock(), source)
    try {
      assertNull(vm.selection.value)
      assertFalse(vm.hasMap.value)
      source.netmap.value = initial
      runCurrent()
      assertEquals(peer, vm.selection.value?.node)
      source.netmap.value = initial.copy(Peers = emptyList())
      runCurrent()
      assertNull(vm.selection.value)
      assertTrue(vm.hasMap.value)
    } finally {
      vm.viewModelScope.cancel()
      Dispatchers.resetMain()
    }
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun offlineDetailsAcceptLastSeenPatchesButIgnoreEndpointChanges() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val offline = peer.copy(Online = false, LastSeen = "2026-03-01T10:00:00Z")
    val before = initial.copy(Peers = listOf(offline))
    val source = DetailsSource(before)
    val vm = PeerDetailsViewModel(peer.StableID, mock(), source)
    try {
      val updated = offline.copy(LastSeen = "2026-03-01T10:05:00Z")
      val after = before.copy(Peers = listOf(updated))
      source.netmap.value = after
      runCurrent()
      assertSame(updated, vm.selection.value?.node)
      assertEquals(listOf(before), listOf(before, after).asFlow().deviceListUpdates().toList())

      val moved = updated.copy(Endpoints = listOf("192.0.2.1:2345"))
      source.netmap.value = after.copy(Peers = listOf(moved))
      runCurrent()
      assertSame(updated, vm.selection.value?.node)
    } finally {
      vm.viewModelScope.cancel()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun missingOrMalformedCountryCodeCannotBreakExitLabels() {
    assertEquals("🇩🇪", "de".flag())
    assertEquals("🇨🇭", "CH".flag())
    for (code in listOf("", "A", "123", "A1", "ß", "🇺🇸")) assertEquals("🌐", code.flag())
    val location = Tailcfg.Location(Country = "Sweden", CountryCode = "", City = "Malmö")
    val gateway = peer.copy(Hostinfo = Tailcfg.Hostinfo(Location = location))
    assertEquals("🌐 Sweden: Malmö", gateway.exitNodeName)
  }
}
