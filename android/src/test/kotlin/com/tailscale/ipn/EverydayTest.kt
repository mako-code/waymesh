// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.net.Network
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.view.RecoveryStep
import com.tailscale.ipn.ui.view.recoveryStep
import com.tailscale.ipn.ui.viewModel.LoginStatus
import com.tailscale.ipn.ui.viewModel.transferRows
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock

class EverydayTest {
  @Test
  fun onlyNamedPrivateDnsOnUnmanagedSplitVpnInheritsResolver() {
    assertTrue(inheritPrivateDns(true, false, false, false))
    assertFalse(inheritPrivateDns(false, false, false, false))
    assertFalse(inheritPrivateDns(true, true, false, false))
    assertFalse(inheritPrivateDns(true, false, true, false))
    assertFalse(inheritPrivateDns(true, false, false, true))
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
    for (state in Ipn.State.entries.filter { it != Ipn.State.Stopped }) assertFalse(
        canResume(55, 55, "work", "work", state),
    )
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
    Everyday.networkChanged(cellular)
    Everyday.networkChanged(wifi)
    assertNull(Everyday.changes.value)
    // Nothing is reported while offline, so the first later network is a change.
    Everyday.baselineSettled()
    Everyday.networkChanged(cellular)
    assertSame(cellular, Everyday.changes.value)
    Everyday.cancelPendingConnection()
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
    assertEquals(
        RecoveryStep.APPROVE,
        recoveryStep(Ipn.State.NeedsMachineAuth, false, LoginStatus.Offline, true, true),
    )
    assertEquals(
        RecoveryStep.DNS,
        recoveryStep(Ipn.State.NeedsLogin, false, LoginStatus.ControlDns, false, false),
    )
    assertEquals(RecoveryStep.EXIT, recoveryStep(Ipn.State.Running, true, null, true, true))
  }

  @Test
  fun stoppedOrStartingNeverReportsHealthy() {
    assertEquals(RecoveryStep.CONNECT, recoveryStep(Ipn.State.Stopped, false, null, false, false))
    assertEquals(RecoveryStep.CONNECT, recoveryStep(Ipn.State.Running, false, null, false, false))
    assertEquals(RecoveryStep.WAIT, recoveryStep(Ipn.State.Starting, true, null, false, false))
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
