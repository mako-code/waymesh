// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LogoutTest {
  private val state = MutableStateFlow(Ipn.State.Running)
  private val active = MutableStateFlow(true)
  private var owner = "one"
  private var requests = 0

  private suspend fun signOut(pause: suspend () -> Result<Boolean>) =
      logoutAfterDisconnect(state, active, { Result.success(owner) }, pause) {
        requests++
        Result.success("done")
      }

  @Test
  fun anAccountSwitchReconnectsOnlyItsOwnTunnel() {
    for (session in listOf(Ipn.State.Running, Ipn.State.Starting)) {
      assertTrue(reconnectAfterSwitch(session, ownTunnel = true))
      assertFalse(reconnectAfterSwitch(session, ownTunnel = false))
    }
    assertFalse(reconnectAfterSwitch(Ipn.State.Stopped, ownTunnel = true))
  }

  @Test
  fun aDisconnectedPhoneStaysDisconnectedAfterAnAccountSwitch() {
    assertTrue(keepOffAfterSwitch(Ipn.State.Stopped, reconnect = false, held = false))
    // Disconnected, then signed out of this account.
    assertTrue(keepOffAfterSwitch(Ipn.State.NeedsLogin, reconnect = false, held = true))
    assertFalse(keepOffAfterSwitch(Ipn.State.NeedsLogin, reconnect = false, held = false))
    assertFalse(keepOffAfterSwitch(Ipn.State.Running, reconnect = true, held = false))
  }

  @Test
  fun stoppedNotificationDoesNotMeanTheTunnelHasClosed() = runTest {
    val result = async {
      signOut {
        state.value = Ipn.State.Stopped
        Result.success(false)
      }
    }
    runCurrent()
    assertEquals(0, requests)
    active.value = false
    assertEquals("done", result.await().getOrThrow())
    assertEquals(1, requests)
  }

  @Test
  fun tunnelClosureDoesNotMeanTheEngineHasFinished() = runTest {
    val reply = CompletableDeferred<Result<Boolean>>()
    val result = async { signOut { reply.await() } }
    runCurrent()
    active.value = false
    runCurrent()
    assertEquals(0, requests)
    reply.complete(Result.success(false))
    runCurrent()
    assertEquals(0, requests)
    state.value = Ipn.State.Stopped
    assertTrue(result.await().isSuccess)
    assertEquals(1, requests)
  }

  @Test
  fun failedRejectedOrStuckStopNeverRevokesTheKey() = runTest {
    val error = IllegalStateException()
    assertSame(error, signOut { Result.failure(error) }.exceptionOrNull())
    assertTrue(signOut { Result.success(true) }.isFailure)
    assertTrue(signOut { Result.success(false) }.isFailure)
    assertEquals(0, requests)
  }

  @Test
  fun neverSignsOutAReplacementProfile() = runTest {
    assertTrue(
        signOut {
          active.value = false
          state.value = Ipn.State.Stopped
          owner = "two"
          Result.success(false)
        }
            .isFailure,
    )
    assertEquals(0, requests)
  }

  @Test
  fun restartDuringProfileCheckCancelsLogout() = runTest {
    var reads = 0
    val result =
        logoutAfterDisconnect(
            state,
            active,
            {
              if (++reads == 2) state.value = Ipn.State.Starting
              Result.success(owner)
            },
            {
              active.value = false
              state.value = Ipn.State.Stopped
              Result.success(false)
            },
        ) {
          requests++
          Result.success("done")
        }
    assertTrue(result.isFailure)
    assertEquals(2, reads)
    assertEquals(0, requests)
  }

  @Test
  fun inactiveAccountDoesNotNeedAnotherStopAndLogoutFailureIsFinal() = runTest {
    active.value = false
    state.value = Ipn.State.Stopped
    val error = IllegalStateException()
    val result =
        logoutAfterDisconnect(
            state,
            active,
            { error("unexpected profile read") },
            { error("unexpected pause") },
        ) {
          requests++
          Result.failure(error)
        }
    assertSame(error, result.exceptionOrNull())
    assertEquals(1, requests)
  }
}
