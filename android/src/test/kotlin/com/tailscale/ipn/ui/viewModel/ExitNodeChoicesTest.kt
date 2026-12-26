// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.dataSource.ExitNodePickerDataSource
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.RecoveryStep
import com.tailscale.ipn.ui.view.exitNodes
import com.tailscale.ipn.ui.view.mullvadCountryEnabled
import com.tailscale.ipn.ui.view.mullvadSingleCityExit
import com.tailscale.ipn.ui.view.recoveryStep
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.*
import org.junit.Test

class ExitNodeChoicesTest {
  private val routes = listOf("0.0.0.0/0", "::/0")
  private val exit =
      Tailcfg.Node(StableID = "exit", Name = "exit", AllowedIPs = routes, Online = true)
  private val laptop = Tailcfg.Node(StableID = "laptop", Name = "laptop", Online = true)

  private fun map(vararg peers: Tailcfg.Node) =
      Netmap.NetworkMap(Tailcfg.Node(StableID = "self"), peers.toList(), "test", emptyMap())

  private fun mullvad(id: String, city: String, priority: Int, online: Boolean = true) =
      exit.copy(
          StableID = id,
          Name = "$id.mullvad.ts.net.",
          Online = online,
          Hostinfo =
              Tailcfg.Hostinfo(
                  Location =
                      Tailcfg.Location(
                          Country = "Sweden",
                          CountryCode = "SE",
                          City = city,
                          Priority = priority,
                      ),
              ),
      )

  @Test
  fun missingOrRevokedExitNodeStaysActiveAndIsShownAsUnavailable() {
    val prefs = Ipn.Prefs(ExitNodeID = "exit")
    for (net in listOf(map(laptop), map(laptop, exit.copy(AllowedIPs = emptyList())))) {
      val choices = exitNodeChoices(net, prefs)
      assertTrue(choices.anyActive)
      assertTrue(choices.activeUnavailable)
    }
    val present = exitNodeChoices(map(exit), prefs)
    assertTrue(present.anyActive)
    assertFalse(present.activeUnavailable)
    assertTrue(present.tailnetNodes.single().selected)
  }

  @Test
  fun nothingIsReportedMissingBeforeTheNetworkMapLoads() {
    val choices = exitNodeChoices(null, Ipn.Prefs(ExitNodeID = "exit"))
    assertFalse(choices.loaded)
    assertTrue(choices.anyActive)
    assertFalse(choices.activeUnavailable)
    assertFalse(exitNodeChoices(map(exit), Ipn.Prefs()).anyActive)
  }

  @Test
  fun automaticSelectionWaitsInsteadOfReportingAnUnavailableNode() {
    val choices = exitNodeChoices(map(exit), Ipn.Prefs(ExitNodeID = "auto:any"))
    assertTrue(choices.anyActive)
    assertTrue(choices.waiting)
    assertFalse(choices.activeUnavailable)
    assertFalse(exitNodeChoices(map(exit), Ipn.Prefs(ExitNodeID = "exit")).waiting)
  }

  @Test
  fun connectionCheckUsesCurrentPrefsWhileExitStatusCatchesUp() {
    val auto = Ipn.Prefs(ExitNodeID = "auto:any")
    for (cached in
        listOf(
            NodeState.OFFLINE_ENABLED,
            NodeState.OFFLINE_MDM,
            NodeState.NONE,
            NodeState.WAITING,
        )) {
      assertEquals(
          RecoveryStep.WAIT_FOR_EXIT,
          recoveryStep(Ipn.State.Running, true, null, true, auto, cached),
      )
    }
    assertEquals(
        RecoveryStep.CONNECT,
        recoveryStep(Ipn.State.Running, false, null, true, auto, NodeState.WAITING),
    )
    for (cleared in listOf(null, Ipn.Prefs())) {
      assertEquals(
          RecoveryStep.CLEAR,
          recoveryStep(Ipn.State.Running, true, null, false, cleared, NodeState.WAITING),
      )
      assertEquals(
          RecoveryStep.REVIEW,
          recoveryStep(Ipn.State.Running, true, null, true, cleared, NodeState.OFFLINE_ENABLED),
      )
    }
  }

  @Test
  fun rebuildingFromAnUnrelatedPeerChangeYieldsEqualChoices() {
    val prefs = Ipn.Prefs()
    val nodes = arrayOf(exit, mullvad("se1", "Malmö", 1))
    assertEquals(
        exitNodeChoices(map(laptop, *nodes), prefs),
        exitNodeChoices(map(laptop.copy(Online = false), *nodes), prefs),
    )
  }

  @Test
  fun mullvadOffersTheSelectedOrBestOnlineNodePerCity() {
    val net =
        map(
            mullvad("sto", "Stockholm", 5),
            mullvad("mal1", "Malmö", 1),
            mullvad("mal2", "Malmö", 9),
            mullvad("got", "Gothenburg", 20, online = false),
        )
    val free = exitNodeChoices(net, Ipn.Prefs())
    assertEquals(listOf("mal2", "sto"), free.mullvadNodesByCountryCode["SE"]?.map { it.id })
    assertEquals("mal2", free.mullvadBestByCountry["SE"]?.id)
    assertEquals(3, free.mullvadCount)
    val chosen = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "mal1"))
    assertEquals(listOf("mal1", "sto"), chosen.mullvadNodesByCountryCode["SE"]?.map { it.id })
    assertEquals("mal2", chosen.mullvadBestByCountry["SE"]?.id)
    assertFalse(chosen.activeUnavailable)

    val offline = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "got"))
    assertTrue(
        offline.mullvadNodesByCountryCode.getValue("SE").any { it.id == "got" && it.selected },
    )
    assertEquals("mal2", offline.mullvadBestByCountry["SE"]?.id)
  }

  @Test
  fun oneCityKeepsTheOfflineSelectionVisibleAndOffersAnOnlineReplacement() {
    val net =
        map(
            mullvad("offline", "Malmö", 20, online = false),
            mullvad("other", "Malmö", 2),
            mullvad("best", "Malmö", 9),
        )
    val choices = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "offline"))
    val cities = choices.mullvadNodesByCountryCode.getValue("SE")
    val best = choices.mullvadBestByCountry.getValue("SE")
    assertTrue(cities.single().selected)
    assertFalse(cities.single().online)
    assertEquals("best", mullvadSingleCityExit(cities, best)?.id)
    assertTrue(mullvadCountryEnabled(cities, null, false, best))
    assertFalse(mullvadCountryEnabled(cities, "forced", false, best))
    assertFalse(mullvadCountryEnabled(cities, null, true, best))
    assertFalse(mullvadCountryEnabled(cities, null, false, best.copy(online = false)))

    val online = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "other"))
    assertEquals(
        "other",
        mullvadSingleCityExit(online.mullvadNodesByCountryCode.getValue("SE"), best)?.id,
    )
  }

  @Test
  fun anOfflineSelectionAloneIsNeverBestOrSelectable() {
    val net = map(mullvad("got", "Gothenburg", 20, online = false))
    val choices = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "got"))
    val nodes = choices.mullvadNodesByCountryCode.getValue("SE")
    assertTrue(nodes.single().selected)
    assertFalse(mullvadCountryEnabled(nodes, null, false, choices.mullvadBestByCountry["SE"]))
    assertNull(choices.mullvadBestByCountry["SE"])
  }

  @Test
  fun singleCityRespectsExitPolicyButMultipleCitiesCanStillBeBrowsed() {
    val net = map(mullvad("mal", "Malmö", 1), mullvad("sto", "Stockholm", 2))
    val cities = exitNodeChoices(net, Ipn.Prefs()).mullvadNodesByCountryCode.getValue("SE")
    val single = cities.take(1)
    assertTrue(mullvadCountryEnabled(single, null, false, single.first()))
    assertFalse(mullvadCountryEnabled(single, "forced", false, single.first()))
    assertFalse(mullvadCountryEnabled(single, null, true, single.first()))
    assertTrue(mullvadCountryEnabled(cities, "forced", true, null))
  }

  @Test
  fun mullvadInfoNeedsKnownHostedControlAndAdminAccess() {
    val admin =
        map()
            .copy(
                SelfNode =
                    Tailcfg.Node(Capabilities = listOf("https://tailscale.com/cap/is-admin")),
            )
    fun info(url: String) = exitNodeChoices(admin, Ipn.Prefs(ControlURL = url)).showMullvadInfo
    assertTrue(info(""))
    assertTrue(info("https://controlplane.tailscale.com/"))
    assertTrue(info("https://login.tailscale.com"))
    assertFalse(info("https://example.org/a.tailscale.com"))
    assertFalse(exitNodeChoices(admin, null).showMullvadInfo)
    assertFalse(exitNodeChoices(map(), Ipn.Prefs()).showMullvadInfo)
  }

  private class PickerSource(initialPrefs: Ipn.Prefs? = null) : ExitNodePickerDataSource {
    override val netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
    override val prefs = MutableStateFlow(initialPrefs)
    val writes = mutableListOf<Ipn.MaskedPrefs>()
    var reply = Result.failure<Ipn.Prefs>(IllegalStateException("rejected"))

    override fun editPrefs(
        scope: CoroutineScope,
        prefsOut: Ipn.MaskedPrefs,
        callback: (Result<Ipn.Prefs>) -> Unit,
    ) {
      writes += prefsOut
      callback(reply)
    }
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun aStalePickerRowCannotEnableAnUnavailablePeerOrOverrideAdvertising() = runViewModelTest {
    val source = PickerSource(Ipn.Prefs(InternalExitNodePrior = exit.StableID))
    source.netmap.value = map(exit)
    val vm = ExitNodePickerViewModel(source)
    try {
      val row = vm.choices.value.tailnetNodes.single()
      assertTrue(row.online)
      for (peer in
          listOf(
              exit.copy(Online = false),
              exit.copy(Online = null),
              exit.copy(AllowedIPs = null),
          )) {
        source.netmap.value = map(peer)
        assertTrue(vm.setExitNode(row).isFailure)
      }
      source.netmap.value = map(exit)
      source.prefs.value = Ipn.Prefs(AdvertiseRoutes = routes)
      assertTrue(vm.setExitNode(row).isFailure)
      assertTrue(source.writes.isEmpty())

      source.netmap.value = map()
      source.prefs.value = Ipn.Prefs(ExitNodeID = exit.StableID)
      source.reply = Result.success(Ipn.Prefs())
      assertTrue(vm.setExitNode(row.copy(id = null, label = "None")).isSuccess)
      assertEquals(true, source.writes.single().ExitNodeIDSet)
      assertNull(source.writes.single().ExitNodeID)
    } finally {
      vm.stopAndJoin()
    }
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun failureToSaveExitNodeIsReported() = runViewModelTest {
    val source = PickerSource()
    val vm = ExitNodePickerViewModel(source)
    val observer =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.choices.collect {} }
    try {
      assertEquals("no prefs", vm.toggleAllowLANAccess(true).exceptionOrNull()?.message)
      assertTrue(source.writes.isEmpty())

      source.prefs.value = Ipn.Prefs(ExitNodeAllowLANAccess = false)
      source.netmap.value = map(exit.copy(StableID = "id", Name = "label"))
      val available = vm.choices.first { it.loaded }.tailnetNodes.single()
      val result = vm.setExitNode(available)
      assertEquals("rejected", result.exceptionOrNull()?.message)
      assertEquals("id", source.writes.single().ExitNodeID)
      assertFalse(vm.choices.value.anyActive)

      val lan = vm.toggleAllowLANAccess(true)
      assertEquals("rejected", lan.exceptionOrNull()?.message)
      assertEquals(2, source.writes.size)
      assertEquals(true, source.writes.last().ExitNodeAllowLANAccessSet)
      assertEquals(true, source.writes.last().ExitNodeAllowLANAccess)
      assertEquals(false, source.prefs.value?.ExitNodeAllowLANAccess)
    } finally {
      vm.stopAndJoin(observer)
    }
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun lanSwitchWritesAndChecksTheRequestedValueEvenIfPrefsHaveAlreadyChanged() = runViewModelTest {
    val source = PickerSource(Ipn.Prefs(AdvertiseRoutes = routes))
    val vm = ExitNodePickerViewModel(source)
    try {
      assertTrue(vm.isRunningExitNode.value)
      for (allow in listOf(true, false)) {
        source.prefs.value = Ipn.Prefs(ExitNodeAllowLANAccess = allow)
        assertEquals("rejected", vm.toggleAllowLANAccess(allow).exceptionOrNull()?.message)
        assertEquals(true, source.writes.last().ExitNodeAllowLANAccessSet)
        assertEquals(allow, source.writes.last().ExitNodeAllowLANAccess)
      }
      assertEquals(2, source.writes.size)
      for (allow in listOf(true, false)) {
        source.reply = Result.success(Ipn.Prefs(ExitNodeAllowLANAccess = !allow))
        assertTrue(vm.toggleAllowLANAccess(allow).isFailure)
        source.reply = Result.success(Ipn.Prefs(ExitNodeAllowLANAccess = allow))
        assertSame(source.reply.getOrThrow(), vm.toggleAllowLANAccess(allow).getOrThrow())
      }
    } finally {
      vm.stopAndJoin()
    }
  }

  @Test
  fun connectionControlsListExitNodesOnceByName() {
    val net = map(exit.copy(StableID = "b", Name = "beta"), laptop, exit, exit)
    assertEquals(listOf("beta", "exit"), net.exitNodes().map { it.exitNodeName })
    assertTrue(null.exitNodes().isEmpty())
  }
}
