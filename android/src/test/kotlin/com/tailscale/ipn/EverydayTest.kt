// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.net.Network
import android.net.VpnService
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.view.RecoveryStep
import com.tailscale.ipn.ui.view.recoveryStep
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import com.tailscale.ipn.ui.viewModel.LoginStatus
import com.tailscale.ipn.ui.viewModel.transferRows
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

class EverydayTest {
  private val prefs = MemoryPreferences()
  private val tools = EverydayTools { prefs }

  @Test
  fun unreadableToolsValuesSurviveWritesAndCanBeReadAgain() {
    val unsupported = """[{"time":4,"event":"UNKNOWN_FUTURE_EVENT"}]"""
    prefs
        .edit()
        .putString("config:a", "{")
        .putBoolean("history", true)
        .putString("events", unsupported)
        .apply()
    assertNull(tools.config("a"))
    assertNull(tools.history())
    tools.edit("a") { error("Cannot edit an unreadable config") }
    tools.log(Event.CONNECTED)
    assertEquals("{", prefs.getString("config:a", null))
    assertEquals(unsupported, prefs.getString("events", null))
    assertFalse(prefs.contains("rules:a"))
    tools.edit("b") { it.copy(wifi = true) }
    assertTrue(prefs.getBoolean("rules:b", false))
    assertEquals(ToolsConfig(wifi = true), tools.config("b"))

    prefs.edit().putString("config:a", """{"cellular":true}""").remove("events").apply()
    assertEquals(ToolsConfig(cellular = true), tools.config("a"))
    tools.log(Event.DISCONNECTED)
    assertEquals(Event.DISCONNECTED, EverydayTools { prefs }.history()?.single()?.event)
  }

  @Test
  fun automaticDispatchPreservesTheTimedResumeForARetry() {
    prefs.edit().putLong("resume", 55).putString("owner", "account").apply()
    tools.onTunnelRequested(automatic = true)
    assertTrue(canResume(55, tools.deadline(), "account", tools.pauseOwner(), Ipn.State.Stopped))
    assertFalse(canResume(55, tools.deadline(), "other", tools.pauseOwner(), Ipn.State.Stopped))
    tools.clearPause(expected = 11, cancelWork = false)
    assertEquals(55L, tools.deadline())
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun timedResumeNeedsAnEstablishedTunnelEvenOnWorkerReentry() = runTest {
    val active = MutableStateFlow(false)
    var dispatches = 0
    assertFalse(
        awaitTimedResume(Ipn.State.Stopped, active, requested = false) {
          dispatches++
          true
        },
    )
    assertEquals(12_000L, testScheduler.currentTime)
    assertFalse(
        awaitTimedResume(Ipn.State.Starting, active, requested = true) {
          error("Already starting")
        },
    )
    assertEquals(24_000L, testScheduler.currentTime)
    val resumed = async {
      awaitTimedResume(Ipn.State.Running, active, requested = true) { error("Already running") }
    }
    yield()
    assertFalse(resumed.isCompleted)
    active.value = true
    assertTrue(resumed.await())
    assertEquals(1, dispatches)
    assertFalse(awaitTimedResume(Ipn.State.Stopped, active, requested = false) { false })
  }

  @Test
  fun timedResumeReattachesALostServiceEvenIfTheEngineStillWantsToRun() = runTest {
    for (state in listOf(Ipn.State.Starting, Ipn.State.Running)) {
      val active = MutableStateFlow(false)
      assertTrue(canResume(55, 55, "work", "work", state))
      assertTrue(
          awaitTimedResume(state, active, requested = false) {
            active.value = true
            true
          },
      )
      assertTrue(awaitTimedResume(state, active, requested = false) { error("Already up") })
    }
  }

  @Test
  fun onlyAnExplicitRequestClearsAnEarlierManualStop() {
    tools.holdAutomation(true)
    tools.onTunnelRequested(automatic = true)
    assertTrue(tools.held())
    tools.onTunnelRequested(automatic = false)
    assertFalse(tools.held())
  }

  @Test
  fun stayDisconnectedCancelsOnlyTheMatchingInFlightResumeAndCanRetry() {
    prefs.edit().putLong("resume", 55).apply()
    val app = mock<App>()
    whenever(app.tunnelRequested).thenReturn(MutableStateFlow(true))
    whenever(app.stopVPN()).thenReturn(false, true)

    assertTrue(tools.stayDisconnected(app, 11))
    verify(app, never()).stopVPN()
    assertFalse(tools.stayDisconnected(app, 55))
    assertEquals(55L, tools.deadline())
    assertTrue(tools.stayDisconnected(app, 55))
    verify(app, times(2)).stopVPN()
  }

  @Test
  fun onlyNamedPrivateDnsOnUnmanagedSplitVpnInheritsResolver() {
    fun checkDns(
        named: Boolean,
        managed: Boolean,
        exit: Boolean,
        defaultRoute: Boolean,
        expected: Int,
    ) {
      val builder = mock<VpnService.Builder>()
      val policy = builderPolicy(null, null, named, managed, exit = exit)
      val vpn = VPNServiceBuilder(builder, policy.inheritNamedDns)
      vpn.addDNSServer("100.100.100.100")
      vpn.addSearchDomain("test.ts.net")
      if (defaultRoute) vpn.addRoute("0.0.0.0", 0)
      vpn.establish()
      verify(builder, times(expected)).addDnsServer("100.100.100.100")
      verify(builder, times(expected)).addSearchDomain("test.ts.net")
      if (defaultRoute) verify(builder).addRoute("0.0.0.0", 0)
      verify(builder).establish()
      verifyNoMoreInteractions(builder)
    }
    checkDns(named = true, managed = false, exit = false, defaultRoute = false, expected = 0)
    checkDns(named = false, managed = false, exit = false, defaultRoute = false, expected = 1)
    checkDns(named = true, managed = true, exit = false, defaultRoute = false, expected = 1)
    checkDns(named = true, managed = false, exit = true, defaultRoute = false, expected = 1)
    checkDns(named = true, managed = false, exit = false, defaultRoute = true, expected = 1)
  }

  @Test
  fun delayedAutomationCannotOverrideUserChoice() {
    assertTrue(allowAutomaticStart(false, 0, 0))
    assertTrue(allowAutomaticStart(false, 55, 55))
    assertFalse(allowAutomaticStart(true, 0, 0))
    assertFalse(allowAutomaticStart(true, 55, 55))
    assertFalse(allowAutomaticStart(false, 0, 55))
    assertFalse(allowAutomaticStart(false, 55, 0))
    assertFalse(allowAutomaticStart(false, 66, 55))
  }

  @Test
  fun anUpdateReconnectsOnlyAnUninterruptedTunnel() {
    assertTrue(canReconnectAfterUpdate(true, true, false, 0, false))
    assertFalse(canReconnectAfterUpdate(false, true, false, 0, false))
    assertFalse(canReconnectAfterUpdate(true, false, false, 0, false))
    assertFalse(canReconnectAfterUpdate(true, true, true, 0, false))
    assertFalse(canReconnectAfterUpdate(true, true, false, 55, false))
    assertFalse(canReconnectAfterUpdate(true, true, false, 0, true))
  }

  @Test
  fun onlyCurrentPausedAccountMayResume() {
    assertTrue(canResume(55, 55, "work", "work", Ipn.State.Stopped))
    assertFalse(canResume(55, 56, "work", "work", Ipn.State.Stopped))
    assertFalse(canResume(55, 0, "work", "work", Ipn.State.Stopped))
    assertFalse(canResume(55, 55, "home", "work", Ipn.State.Stopped))
    for (state in Ipn.State.entries) {
      assertFalse(canResume(55, 55, "home", "work", state))
      assertEquals(
          state in listOf(Ipn.State.Stopped, Ipn.State.Starting, Ipn.State.Running),
          canResume(55, 55, "work", "work", state),
      )
    }
  }

  private val rules = ToolsConfig(cellular = true, wifi = true, exceptWifi = "House")
  private val profile = RoutePreset("Home", "server", true, true, setOf("org.example"))

  @Test
  fun bookmarkNeverHoldsAPasswordOrRunsCode() {
    for (s in
        listOf(
            "https://home.local:8080/photos",
            "http://100.64.0.2",
            "http://[::1]:8000",
            "https://nas",
            "ssh://emre@nas:2222",
            "sftp://nas.example.ts.net",
            "smb://nas/photos",
            "vnc://100.64.0.2:5900",
        )) assertTrue(s, validBookmark(s))
    for (s in
        listOf(
            "javascript:alert(0)",
            "file:///tmp/x",
            "intent://home",
            "https://name:password@home.local",
            "https://name@home.local",
            "ssh://name:password@nas",
            "ssh://name%3Apassword@nas",
            "ssh:nas",
            "tel:123",
            "https://:80",
            "https://home:65536",
            "https://home\n",
        )) assertFalse(s, validBookmark(s))
  }

  @Test
  fun pauseOverridesBothNetworkActions() {
    assertNull(networkAction(rules, true, false, null, true))
    assertNull(networkAction(rules, false, true, null, true))
  }

  @Test
  fun wifiExceptionRequiresExactKnownName() {
    assertNull(networkAction(rules, false, true, "House", false))
    assertEquals(Event.WIFI, networkAction(rules, false, true, "house", false))
  }

  @Test
  fun unreadableWifiNameNeverConnectsWhileANetworkIsSkipped() {
    assertNull(networkAction(rules, false, true, null, false))
    assertEquals(Event.WIFI, networkAction(rules.copy(exceptWifi = ""), false, true, null, false))
  }

  @Test
  fun networkRulesDefaultToNoAction() {
    assertNull(networkAction(ToolsConfig(), true, true, null, false))
    assertNull(networkAction(rules, false, false, null, false))
    assertEquals(Event.CELLULAR, networkAction(rules, true, false, null, false))
  }

  @Test
  fun networksPresentAtLaunchAreNotASwitch() {
    val cellular = mock<Network>()
    val wifi = mock<Network>()
    tools.networkChanged(cellular)
    tools.networkChanged(wifi)
    assertNull(tools.changes.value)
    // Nothing is reported while offline, so the first later network is a change.
    tools.baselineSettled()
    tools.networkChanged(cellular)
    assertSame(cellular, tools.changes.value)
    tools.cancelPendingConnection()
    assertNull(tools.changes.value)
  }

  @Test
  fun historyDropsOldestAndKeepsNoNetworkPayload() {
    val items =
        (0L..100).fold(emptyList<HistoryItem>()) { list, n ->
          addEvent(list, HistoryItem(n, Event.WIFI))
        }
    assertEquals(50, items.size)
    assertEquals(100L, items.first().time)
    assertEquals(51L, items.last().time)
    // A history entry must never gain room for a network name, host or address.
    assertEquals(
        setOf("time", "event"),
        HistoryItem.serializer().descriptor.elementNames.toSet(),
    )
  }

  @Test
  fun profileNeedsAnAvailableExitAndNonEmptyInclusion() {
    assertFalse(routeAllowed(profile, emptySet()))
    assertFalse(routeAllowed(profile.copy(packages = emptySet()), setOf("server")))
    assertTrue(routeAllowed(profile, setOf("server")))
    assertTrue(
        routeAllowed(profile.copy(exit = "", include = false, packages = emptySet()), emptySet()),
    )
  }

  @Test
  fun confirmBothDnsAndActiveExit() {
    assertFalse(profile.matches(Ipn.Prefs(InternalExitNodePrior = "server", CorpDNS = true)))
    assertFalse(profile.matches(Ipn.Prefs(ExitNodeID = "server", CorpDNS = false)))
    assertTrue(profile.matches(Ipn.Prefs(ExitNodeID = "server", CorpDNS = true)))
  }

  @Test
  fun roundTripSettingsWithBookmarksExitsAndRules() {
    val c =
        rules.copy(
            links = mapOf("nas" to listOf(Bookmark("Photos", "https://nas"))),
            exits = setOf("nas"),
            profiles = listOf(profile),
        )
    assertEquals(c, Json.decodeFromString<ToolsConfig>(Json.encodeToString(c)))
  }

  @Test
  fun approvalTakesPrecedenceOverNetworkAndExitIssues() {
    val prefs = Ipn.Prefs(ExitNodeID = "server")
    assertEquals(
        RecoveryStep.APPROVE,
        recoveryStep(
            Ipn.State.NeedsMachineAuth,
            false,
            LoginStatus.Offline,
            true,
            prefs,
            NodeState.OFFLINE_ENABLED,
        ),
    )
    assertEquals(
        RecoveryStep.DNS,
        recoveryStep(Ipn.State.NeedsLogin, false, LoginStatus.ControlDns, false),
    )
    assertEquals(
        RecoveryStep.EXIT,
        recoveryStep(Ipn.State.Running, true, null, true, prefs, NodeState.OFFLINE_ENABLED),
    )
  }

  @Test
  fun stoppedOrStartingNeverReportsHealthy() {
    assertEquals(RecoveryStep.CONNECT, recoveryStep(Ipn.State.Stopped, false, null, false))
    assertEquals(RecoveryStep.CONNECT, recoveryStep(Ipn.State.Running, false, null, false))
    assertEquals(RecoveryStep.WAIT, recoveryStep(Ipn.State.Starting, true, null, false))
  }

  @Test
  fun sameNamedFilesRetryIndependentlyAndIgnoreLateUpdates() {
    val a = Ipn.OutgoingFile(ID = "a", Name = "item", PeerID = "peer", DeclaredSize = 1)
    val b = a.copy(ID = "b")
    val success = a.copy(Finished = true, Succeeded = true)
    val rows =
        transferRows(
            mapOf("a" to a, "b" to b),
            listOf(success, b.copy(Finished = true, Succeeded = true)),
            setOf("b"),
        )
    assertTrue(rows[0].Succeeded)
    assertTrue(rows[1].Finished && !rows[1].Succeeded)
    val replacement = b.copy(ID = "c")
    assertEquals(
        listOf(success, replacement),
        transferRows(mapOf("a" to a, "c" to replacement), rows, setOf("b")),
    )
  }

  @Test
  fun staleTransferFromAnotherPeerCannotClaimSuccess() {
    val a = Ipn.OutgoingFile(ID = "a", Name = "item", PeerID = "peer", DeclaredSize = 1)
    assertFalse(
        transferRows(
                mapOf("a" to a),
                listOf(a.copy(PeerID = "other", Finished = true, Succeeded = true)),
                emptySet(),
            )
            .single()
            .Finished,
    )
  }
}
