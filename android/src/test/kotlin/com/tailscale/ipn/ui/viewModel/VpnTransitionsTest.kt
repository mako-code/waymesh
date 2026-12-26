// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.Ipn.State
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnTransitionsTest {
  @Test
  fun runningIsNotTheSameAsHavingAnAndroidTunnel() = runTest {
    val state = MutableStateFlow(State.Stopped)
    val active = MutableStateFlow(false)
    val start = launch { awaitVpnToggle(true, state, active) }
    runCurrent()
    state.value = State.Running
    runCurrent()
    assertTrue(start.isActive)
    active.value = true
    runCurrent()
    assertTrue(start.isCompleted)
    val stop = launch { awaitVpnToggle(false, state, active) }
    runCurrent()
    assertTrue(stop.isActive)
    active.value = false
    runCurrent()
    assertTrue(stop.isCompleted)
  }

  @Test
  fun denialAndTimeoutReleaseTheToggle() = runTest {
    val state = MutableStateFlow(State.Starting)
    val active = MutableStateFlow(false)
    val pending = launch { awaitVpnToggle(true, state, active) }
    runCurrent()
    state.value = State.NeedsMachineAuth
    runCurrent()
    assertTrue(pending.isCompleted)
    state.value = State.Stopped
    val retry = launch { awaitVpnToggle(true, state, active) }
    advanceTimeBy(4_999)
    runCurrent()
    assertTrue(retry.isActive)
    advanceTimeBy(1)
    runCurrent()
    assertTrue(retry.isCompleted)
  }

  @Test
  fun expiryTimerToleratesEmptyMalformedAndUnlimitedKeys() {
    val now = Instant.parse("2026-03-01T12:00:00Z")
    for (expiry in listOf(null, "", "invalid", "0001-01-01T00:00:00Z")) {
      assertNull(expiryWarningDelay(expiry, null, now))
    }
    val expiry = "2026-03-01T15:00:00Z"
    assertEquals(0L, expiryWarningDelay(expiry, null, now))
    assertEquals(3600000L, expiryWarningDelay(expiry, "2h", now))
    // A blank policy value keeps the default notice of 24 hours.
    val later = "2026-03-03T12:00:00Z"
    for (notice in listOf(null, "")) {
      assertEquals(86400000L, expiryWarningDelay(later, notice, now))
    }
  }

  @Test
  fun turningOffWorksWhileStillConnecting() {
    assertEquals(
        setOf(State.Starting, State.Running),
        State.entries.filter { it.canStopVpn(wantRunning = false) }.toSet(),
    )
    // The engine stays in NoState when the app is opened offline.
    assertEquals(
        setOf(State.NoState, State.Starting, State.Running),
        State.entries.filter { it.canStopVpn(wantRunning = true) }.toSet(),
    )
  }
}
