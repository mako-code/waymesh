// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IntegrationLoginWorkerTest {
  @Test
  fun aDelayedLoginStartsOneTunnelAndWaitsForAndroid() = runTest {
    val state = MutableStateFlow(State.NoState)
    val active = MutableStateFlow(false)
    var starts = 0
    val login = async {
      startIntegrationVpn(state, active) {
        starts++
        true
      }
    }
    runCurrent()
    state.value = State.NeedsLogin
    advanceTimeBy(100_000)
    assertEquals(0, starts)
    state.value = State.Starting
    runCurrent()
    assertEquals(1, starts)
    state.value = State.Running
    runCurrent()
    assertFalse(login.isCompleted)
    active.value = true
    assertTrue(login.await())
    assertEquals(1, starts)
  }

  @Test
  fun aTunnelArrivingAfterTheEngineStoppedDoesNotCompleteLogin() = runTest {
    val state = MutableStateFlow(State.Starting)
    val active = MutableStateFlow(false)
    val login = async { startIntegrationVpn(state, active) { true } }
    runCurrent()
    state.value = State.Stopped
    runCurrent()
    active.value = true
    runCurrent()
    assertFalse(login.isCompleted)
    state.value = State.Running
    assertTrue(login.await())
  }

  @Test
  fun aRejectedStartFailsEvenIfTheEngineIsRunning() = runTest {
    assertFalse(
        startIntegrationVpn(MutableStateFlow(State.Running), MutableStateFlow(false)) { false },
    )
  }

  @Test
  fun anAcceptedStartWithoutATunnelTimesOut() = runTest {
    val result = runCatching {
      startIntegrationVpn(MutableStateFlow(State.Running), MutableStateFlow(false)) { true }
    }
    assertTrue(result.exceptionOrNull() is TimeoutCancellationException)
  }
}
