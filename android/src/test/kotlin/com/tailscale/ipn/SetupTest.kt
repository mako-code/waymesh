// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn.State
import com.tailscale.ipn.ui.view.SetupStep
import com.tailscale.ipn.ui.view.setupStep
import com.tailscale.ipn.ui.viewModel.validControlServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SetupTest {
  private fun TestScope.session(initial: State, applied: Job? = null) =
      MutableStateFlow(initial).let { it to async { it.awaitSessionEnd(initial, applied) } }

  @Test
  fun aSessionEndsOnLogoutOrStopButNotOnRefreshOrApproval() = runTest {
    for (end in listOf(State.NeedsLogin, State.InUseOtherUser, State.Stopped)) {
      val (state, session) = session(State.Stopped)
      runCurrent()
      for (next in listOf(State.Starting, State.Running, State.Starting, State.NeedsMachineAuth)) {
        state.value = next
        advanceTimeBy(60_000)
      }
      state.value = State.Running
      runCurrent()
      assertTrue(session.isActive)
      state.value = end
      advanceTimeBy(2_001)
      assertTrue(session.isCompleted)
      assertFalse(session.await())
    }
  }

  @Test
  fun aLateStopFromThePreviousSessionDoesNotEndTheNewOne() = runTest {
    val applied = Job()
    val (state, session) = session(State.Running, applied)
    runCurrent()
    state.value = State.Stopped
    advanceTimeBy(30_000)
    assertTrue(session.isActive)
    applied.complete()
    runCurrent()
    state.value = State.Starting
    advanceTimeBy(60_000)
    state.value = State.Running
    advanceTimeBy(60_000)
    assertTrue(session.isActive)
    session.cancel()
  }

  @Test
  fun aStartThatNeedsSignInEndsAndSaysSo() = runTest {
    for (initial in listOf(State.Stopped, State.NoState)) {
      val (state, session) = session(initial)
      runCurrent()
      state.value = State.Starting
      runCurrent()
      state.value = State.NeedsLogin
      advanceTimeBy(2_001)
      assertTrue(session.isCompleted)
      assertTrue(session.await())
    }
  }

  @Test
  fun aRunningStateFromThePreviousSessionDoesNotHideASignInFailure() = runTest {
    val applied = Job()
    val (state, session) = session(State.Running, applied)
    runCurrent()
    state.value = State.Stopped
    runCurrent()
    applied.complete()
    state.value = State.Starting
    runCurrent()
    state.value = State.NeedsLogin
    advanceTimeBy(2_001)
    assertTrue(session.await())
  }

  @Test
  fun aStartBeforeSignInWaitsForIt() = runTest {
    val (state, session) = session(State.NeedsLogin)
    advanceTimeBy(600_000)
    assertTrue(session.isActive)
    state.value = State.Running
    runCurrent()
    state.value = State.NeedsLogin
    runCurrent()
    assertFalse(session.await())
  }

  @Test
  fun anUnknownStateKeepsTheStoredAnswer() {
    assertNull(ableToStartVpn(State.NoState))
    for (state in
        listOf(State.InUseOtherUser, State.NeedsLogin, State.NeedsMachineAuth)) assertEquals(
        false,
        ableToStartVpn(state),
    )
    for (state in listOf(State.Stopped, State.Starting, State.Running)) assertEquals(
        true,
        ableToStartVpn(state),
    )
  }

  @Test
  fun onlyARequestedTunnelIsStarting() {
    for (state in listOf(State.Starting, State.Running)) {
      assertEquals(StatusUpdate.Starting, statusUpdate(state, false, true, false))
      assertEquals(StatusUpdate.Clear, statusUpdate(state, false, false, false))
    }
    assertEquals(StatusUpdate.Connected, statusUpdate(State.Running, true, true, false))
    assertEquals(StatusUpdate.Starting, statusUpdate(State.Starting, true, true, false))
    assertEquals(StatusUpdate.Approval, statusUpdate(State.NeedsMachineAuth, false, false, false))
    assertEquals(StatusUpdate.Approved, statusUpdate(State.Running, false, false, true))
    assertEquals(StatusUpdate.Starting, statusUpdate(State.Running, false, true, true))
    assertEquals(StatusUpdate.None, statusUpdate(State.NoState, false, false, false))
  }

  @Test
  fun timerAndChipAreIndependentAndOffByDefault() {
    val off = ConnectionDisplay()
    assertFalse(off.timer || off.chip)
    val existing = off.withOption(StatusOption.Timer, true)
    assertTrue(existing.timer)
    assertFalse(existing.chip)
    val both = existing.withOption(StatusOption.Chip, true)
    assertEquals(existing, both.withOption(StatusOption.Chip, false))
    assertEquals(ConnectionDisplay(chip = true), both.withOption(StatusOption.Timer, false))
    assertEquals("liveStatus", StatusOption.Timer.preference)
    assertNotEquals(StatusOption.Timer.preference, StatusOption.Chip.preference)
  }

  @Test
  fun onlyPromoteAnActiveSupportedSessionAndRespectDismissal() {
    val both = ConnectionDisplay(timer = true, chip = true)
    assertEquals(ConnectionDisplay(), both.forSession(null, true))
    assertEquals(ConnectionDisplay(timer = true), both.forSession(100, false))
    assertEquals(both, both.forSession(100, true))
    assertEquals(ConnectionDisplay(), both.forSession(100, true, dismissedSession = 100))
    assertEquals(both, both.forSession(200, true, dismissedSession = 100))
  }

  @Test
  fun alternateServerHasAnExplicitHostAndValidPort() {
    listOf("https://control.example.com", "http://127.0.0.1:50562", "https://[::1]:443/base/")
        .forEach { assertTrue(it, validControlServer(it)) }
    listOf(
            "httpx://typo",
            "https:///empty",
            "https://host:99999",
            "https://user@host",
            "https://host:",
            "https://host?key=value",
        )
        .forEach { assertFalse(it, validControlServer(it)) }
  }

  @Test
  fun consentAndSignInAreDistinct() {
    assertEquals(
        SetupStep.Welcome,
        setupStep(false, false, State.NeedsLogin, false, needsLogin = true),
    )
    assertEquals(
        SetupStep.Permission,
        setupStep(true, false, State.NeedsLogin, false, needsLogin = true),
    )
    assertEquals(
        SetupStep.SignIn,
        setupStep(true, true, State.NeedsLogin, false, needsLogin = true),
    )
    assertEquals(
        SetupStep.Permission,
        setupStep(true, false, State.Running, false, needsLogin = false),
    )
  }

  @Test
  fun onlyAnApprovedLiveTunnelCompletesSetup() {
    for (state in State.entries) {
      for (active in listOf(false, true)) {
        assertEquals(
            active && state == State.Running,
            setupStep(true, true, state, active, needsLogin = false) == SetupStep.Ready,
        )
      }
    }
    assertEquals(
        SetupStep.Approval,
        setupStep(true, true, State.NeedsMachineAuth, true, needsLogin = false),
    )
    assertEquals(
        SetupStep.Connecting,
        setupStep(true, true, State.Running, false, needsLogin = false),
    )
    assertEquals(SetupStep.Ready, setupStep(false, true, State.Running, true, needsLogin = false))
  }

  @Test
  fun manualStopDoesNotLookLikeAFirstLogin() {
    assertEquals(SetupStep.Paused, setupStep(true, true, State.Stopped, false, needsLogin = false))
    assertEquals(SetupStep.SignIn, setupStep(true, true, State.Stopped, false, needsLogin = true))
  }

  @Test
  fun setupOffersConnectWhenAnAutomaticStartIsBlocked() {
    assertEquals(
        SetupStep.Paused,
        setupStep(true, true, State.Running, false, needsLogin = false, autoBlocked = true),
    )
    assertEquals(
        SetupStep.Ready,
        setupStep(true, true, State.Running, true, needsLogin = false, autoBlocked = true),
    )
    assertEquals(
        SetupStep.Connecting,
        setupStep(true, true, State.Starting, false, needsLogin = false, autoBlocked = true),
    )
  }

  @Test
  fun elapsedTimeBelongsToTheTunnel() {
    assertNull(connectionStart(null, State.Starting, true, 20))
    assertNull(connectionStart(null, State.Running, false, 30))
    val since = connectionStart(null, State.Running, true, 100)
    assertEquals(100L, since)
    assertEquals(since, connectionStart(since, State.Running, true, 900))
    assertNull(connectionStart(since, State.NeedsMachineAuth, true, 1000))
    assertNull(connectionStart(since, State.Stopped, true, 1000))
    assertNull(connectionStart(since, State.Running, false, 1000))
    assertEquals(1020L, connectionStart(null, State.Running, true, 1020))
  }
}
