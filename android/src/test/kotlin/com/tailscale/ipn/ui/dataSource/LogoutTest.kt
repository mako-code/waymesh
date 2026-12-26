// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.RunningPreferenceWriter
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
    assertTrue(keepOffAfterSwitch(Ipn.State.Stopped, held = false, paused = false))
    // Disconnected, then signed out of this account.
    assertTrue(keepOffAfterSwitch(Ipn.State.NeedsLogin, held = true, paused = false))
    assertFalse(keepOffAfterSwitch(Ipn.State.NeedsLogin, held = false, paused = false))
    assertFalse(keepOffAfterSwitch(Ipn.State.Running, held = false, paused = false))
    assertTrue(keepOffAfterSwitch(Ipn.State.Running, held = true, paused = false))
    assertTrue(keepOffAfterSwitch(Ipn.State.Starting, held = false, paused = true))
  }

  @Test
  fun disconnectWhileTheSwitchReplyIsPendingKeepsTheDestinationOff() = runTest {
    val response = CompletableDeferred<Result<String>>()
    var held = false
    var pauses = 0
    val result = async {
      switchAfterPause(
          pause = {
            pauses++
            Result.success(false)
          },
          switch = { response.await() },
          destinationIsCurrent = { error("unexpected profile read") },
          reconnect = { error("late switch restarted the tunnel") },
          keepOff = { keepOffAfterSwitch(Ipn.State.Running, held, paused = false) },
          retireRecovery = { assertTrue(held) },
      )
    }
    runCurrent()
    assertEquals(1, pauses)
    held = true
    response.complete(Result.success("switched"))
    assertEquals("switched", result.await().getOrThrow())
    assertEquals(2, pauses)
  }

  @Test
  fun pauseDuringLostReplyVerificationWinsEvenIfTheOriginalAccountIsCurrent() = runTest {
    val timeout = IllegalStateException("timeout")
    for (destination in listOf(true, false)) {
      var paused = false
      var pauses = 0
      val result =
          switchAfterPause(
              pause = {
                pauses++
                Result.success(false)
              },
              switch = { Result.failure(timeout) },
              destinationIsCurrent = {
                paused = true
                destination
              },
              reconnect = { error("restarted a paused tunnel") },
              keepOff = { keepOffAfterSwitch(Ipn.State.Starting, held = false, paused) },
              retireRecovery = {
                assertTrue(destination)
                paused = false
              },
          )
      if (destination) {
        assertEquals(2, pauses)
        assertSame(timeout, (result.exceptionOrNull() as IncompleteProfileSwitch).cause)
      } else {
        assertEquals(1, pauses)
        assertSame(timeout, result.exceptionOrNull())
      }
    }
  }

  @Test
  fun aQueuedResumeCannotLandOnTheNextAccount() = runTest {
    val writes = mutableListOf<String>()
    lateinit var reply: (Result<Boolean>) -> Unit
    val writer =
        RunningPreferenceWriter(backgroundScope) { desired, done ->
          writes.add("$owner=$desired")
          reply = done
        }
    writer.submit(true)
    runCurrent()
    val result = async {
      switchAfterPause(
          pause = { writer.submit(false).await() },
          switch = {
            owner = "two"
            Result.success("done")
          },
          destinationIsCurrent = { error("unexpected profile read") },
          reconnect = { error("resumed the wrong account") },
          keepOff = { true },
          retireRecovery = {},
      )
    }
    runCurrent()
    assertEquals(listOf("one=true"), writes)
    reply(Result.success(true))
    runCurrent()
    assertEquals(listOf("one=true", "one=false"), writes)
    reply(Result.success(false))
    runCurrent()
    assertEquals(listOf("one=true", "one=false", "two=false"), writes)
    reply(Result.success(false))
    assertEquals("done", result.await().getOrThrow())
  }

  @Test
  fun aStoppedAccountStillWaitsForAnAcceptedStartBeforeLogout() = runTest {
    active.value = false
    state.value = Ipn.State.Stopped
    val answer = CompletableDeferred<Result<Boolean>>()
    val result = async {
      logoutAfterDisconnect(
          state,
          active,
          { Result.success(owner) },
          { answer.await() },
          startPending = true,
      ) {
        requests++
        Result.success("done")
      }
    }
    runCurrent()
    assertFalse(result.isCompleted)
    answer.complete(Result.success(true))
    assertTrue(result.await().isFailure)
    assertEquals(0, requests)
  }

  @Test
  fun failedOrRejectedPausePreventsAnAccountSwitch() = runTest {
    suspend fun attempt(reply: Result<Boolean>) =
        switchAfterPause(
            pause = { reply },
            switch = { error("unexpected switch") },
            destinationIsCurrent = { error("unexpected profile read") },
            reconnect = { error("unexpected reconnect") },
            keepOff = { false },
            retireRecovery = { error("unexpected retirement") },
        )
    val failure = IllegalStateException()
    assertSame(failure, attempt(Result.failure(failure)).exceptionOrNull())
    assertTrue(attempt(Result.success(true)).isFailure)
  }

  @Test
  fun switchOnlyReportsSuccessWhenTheNewAccountAcceptsThePause() = runTest {
    suspend fun attempt(reply: Result<Boolean>): Result<String> {
      val steps = mutableListOf<String>()
      val result =
          switchAfterPause(
              pause = {
                steps.add("pause")
                if (steps.size == 1) Result.success(false) else reply
              },
              switch = {
                steps.add("switch")
                Result.success("switched")
              },
              destinationIsCurrent = { error("unexpected profile read") },
              reconnect = null,
              keepOff = { true },
              retireRecovery = { steps.add("retire") },
          )
      assertEquals(listOf("pause", "switch", "retire", "pause"), steps)
      return result
    }

    val failure = IllegalStateException()
    val failed = attempt(Result.failure(failure)).exceptionOrNull() as SwitchedProfileVpnFailure
    assertSame(failure, failed.cause)
    assertFalse(failed.reconnect)
    val rejected = attempt(Result.success(true)).exceptionOrNull() as SwitchedProfileVpnFailure
    assertFalse(rejected.reconnect)
    assertEquals("switched", attempt(Result.success(false)).getOrThrow())
  }

  @Test
  fun switchRestoresTheOriginalTunnelOnFailureAndReportsRejectedRestarts() = runTest {
    var restarts = 0
    suspend fun attempt(reply: Result<String>, accepted: Boolean) =
        switchAfterPause(
            pause = { Result.success(false) },
            switch = { reply },
            destinationIsCurrent = { false },
            reconnect = {
              restarts++
              accepted
            },
            keepOff = { false },
            retireRecovery = { assertTrue(reply.isSuccess) },
        )
    val failure = IllegalStateException()
    assertSame(failure, attempt(Result.failure(failure), true).exceptionOrNull())
    assertEquals(1, restarts)
    val rejected = attempt(Result.success("done"), false).exceptionOrNull()
    assertTrue((rejected as SwitchedProfileVpnFailure).reconnect)
    assertEquals("done", attempt(Result.success("done"), true).getOrThrow())
    assertEquals(3, restarts)
  }

  @Test
  fun failedSwitchPausesOnlyAConfirmedDestinationAndReportsPartialSuccess() = runTest {
    val failure = IllegalStateException("reset failed")
    suspend fun attempt(confirmed: Boolean, rejected: Boolean = false): Throwable? {
      val steps = mutableListOf<String>()
      val result =
          switchAfterPause(
              pause = {
                steps.add("pause")
                Result.success(steps.size > 1 && rejected)
              },
              switch = {
                steps.add("switch")
                Result.failure(failure)
              },
              destinationIsCurrent = {
                steps.add("verify")
                confirmed
              },
              reconnect = null,
              keepOff = { true },
              retireRecovery = { steps.add("retire") },
          )
      val expected = listOf("pause", "switch", "verify")
      assertEquals(if (confirmed) expected + listOf("retire", "pause") else expected, steps)
      return result.exceptionOrNull()
    }

    assertSame(failure, attempt(confirmed = false))
    val partial = attempt(confirmed = true) as IncompleteProfileSwitch
    assertSame(failure, partial.cause)
    val rejected = attempt(confirmed = true, rejected = true) as SwitchedProfileVpnFailure
    assertFalse(rejected.reconnect)
  }

  @Test
  fun rejectedRestartAfterALostSwitchResponseReportsTheConfirmedSwitch() = runTest {
    val result =
        switchAfterPause(
            pause = { Result.success(false) },
            switch = { Result.failure(IllegalStateException("timeout")) },
            destinationIsCurrent = { true },
            reconnect = { false },
            keepOff = { false },
            retireRecovery = {},
        )
    assertTrue((result.exceptionOrNull() as SwitchedProfileVpnFailure).reconnect)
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
