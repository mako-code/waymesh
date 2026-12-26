// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import com.tailscale.ipn.Everyday
import com.tailscale.ipn.EverydayTools
import com.tailscale.ipn.MemoryPreferences
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.allowAutomaticStart
import com.tailscale.ipn.toolsPrefs
import com.tailscale.ipn.ui.dataSource.switchAfterPause
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateReconnectTest {
  private val prefs = MemoryPreferences()
  private val active = MutableStateFlow(true)
  private val resumed = MutableStateFlow(true)

  @After
  fun reset() {
    UpdateReconnect.clear(prefs)
  }

  private suspend fun stop(session: Int = 1, dispatch: () -> Boolean) =
      UpdateReconnect.stop(prefs, active, session, resumed, dispatch)

  private suspend fun stopAndClose() {
    stop {
      assertTrue(UpdateReconnect.claimStop(1))
      active.value = false
      true
    }
    assertTrue(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aFailedDurableWriteMustNotStopTheTunnel() = runTest {
    prefs.commitResult = false
    val error = runCatching { stop { error("Stop sent without recovery") } }.exceptionOrNull()
    assertTrue(error is IOException)
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aRejectedStopLeavesNoReconnectRequest() = runTest {
    val error = runCatching { stop { false } }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals(0L, testScheduler.currentTime)
    assertFalse(UpdateReconnect.claimStop(1))
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun anAlwaysOnTunnelNeedsNoRestart() = runTest {
    // The service only claims stops after checking always-on, lockdown and management.
    val error = runCatching { stop { true } }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals(5_000L, testScheduler.currentTime)
    assertFalse(UpdateReconnect.claimStop(1))
    UpdateReconnect.restore(prefs, active) { error("Tunnel never stopped") }
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun cancelledDeliveryCannotStopTheTunnelNowOrAfterARetry() = runTest {
    val install = launch(start = CoroutineStart.UNDISPATCHED) { stop { true } }
    assertTrue(UpdateReconnect.pending(prefs))
    install.cancel()
    // Even before cancellation cleanup runs, a dead job cannot authorize the stop.
    assertFalse(UpdateReconnect.claimStop(1))
    install.join()
    UpdateReconnect.restore(prefs, active) { error("Tunnel never stopped") }
    delay(10_000)
    assertFalse(UpdateReconnect.pending(prefs))
    assertFalse(UpdateReconnect.claimStop(1))

    stop(2) {
      assertFalse(UpdateReconnect.claimStop(1))
      assertFalse(UpdateReconnect.claimStop(-1))
      assertTrue(UpdateReconnect.claimStop(2))
      assertFalse(UpdateReconnect.claimStop(2))
      active.value = false
      true
    }
    assertFalse(UpdateReconnect.claimStop(2))
    assertTrue(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aStopCannotBeClaimedWhileTheNextResumeIsReloadingPolicy() = runTest {
    val install = launch(start = CoroutineStart.UNDISPATCHED) { stop { true } }
    resumed.value = false
    assertFalse(UpdateReconnect.claimStop(1))
    install.cancelAndJoin()
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun cancellationAfterClaimWaitsForTheRealClose() = runTest {
    val install =
        launch(start = CoroutineStart.UNDISPATCHED) {
          stop {
            assertTrue(UpdateReconnect.pending(prefs))
            assertTrue(UpdateReconnect.claimStop(1))
            true
          }
        }
    install.cancelAndJoin()
    var starts = 0
    val recovery = launch { UpdateReconnect.restore(prefs, active) { ++starts == 1 } }
    delay(10_000)
    UpdateReconnect.onTunnelActive(prefs) // A repeat report from the old tunnel.
    assertTrue(UpdateReconnect.pending(prefs))
    assertTrue(recovery.isActive)
    assertEquals(0, starts)
    active.value = false
    UpdateReconnect.onTunnelClosed()
    recovery.join()
    assertEquals(1, starts)
    assertTrue(UpdateReconnect.pending(prefs))
    active.value = true
    UpdateReconnect.onTunnelActive(prefs)
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aReplacementTunnelCanActivateBeforeCancellationFinishesAbandoningTheSession() = runTest {
    val install =
        launch(start = CoroutineStart.UNDISPATCHED) { stop { UpdateReconnect.claimStop(1) } }
    install.cancelAndJoin()
    // Both callbacks arrive while abandonSession is blocking. A late collector sees only true.
    active.value = false
    UpdateReconnect.onTunnelClosed()
    assertTrue(UpdateReconnect.pending(prefs))
    active.value = true
    UpdateReconnect.onTunnelActive(prefs)
    withTimeout(1_000) {
      UpdateReconnect.restore(prefs, active) { error("The replacement is already active") }
    }
    assertFalse(UpdateReconnect.pending(prefs))
    assertTrue(
        stop(2) {
          assertTrue(UpdateReconnect.claimStop(2))
          active.value = false
          UpdateReconnect.onTunnelClosed()
          true
        },
    )
    assertTrue(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aClaimedTimeoutKeepsRecoveryUntilTheTunnelCloses() = runTest {
    val failure = runCatching { stop { UpdateReconnect.claimStop(1) } }.exceptionOrNull()
    assertTrue(failure is IOException)
    assertEquals(5_000L, testScheduler.currentTime)
    assertTrue(UpdateReconnect.pending(prefs))
    assertFalse(UpdateReconnect.claimStop(1))
    active.value = false
    var starts = 0
    UpdateReconnect.restore(prefs, active) { ++starts == 1 }
    assertEquals(1, starts)
    assertTrue(UpdateReconnect.pending(prefs))
  }

  @Test
  fun anImmediateRetryWaitsForThePreviousRestartAndOwnsItsOwnStop() = runTest {
    stopAndClose()
    UpdateReconnect.restore(prefs, active) { true }
    val retry =
        launch(start = CoroutineStart.UNDISPATCHED) {
          assertTrue(
              stop(2) {
                assertTrue(active.value)
                assertFalse(UpdateReconnect.claimStop(1))
                assertTrue(UpdateReconnect.claimStop(2))
                UpdateReconnect.onTunnelActive(prefs)
                assertTrue(UpdateReconnect.pending(prefs))
                active.value = false
                true
              },
          )
        }
    assertTrue(retry.isActive)
    assertFalse(UpdateReconnect.claimStop(2))
    active.value = true
    UpdateReconnect.onTunnelActive(prefs)
    retry.join()
    assertTrue(UpdateReconnect.pending(prefs))
    var starts = 0
    UpdateReconnect.restore(prefs, active) { ++starts == 1 }
    assertEquals(1, starts)
  }

  @Test
  fun cancellingARetryCannotDiscardAnUnresolvedRestart() = runTest {
    stopAndClose()
    UpdateReconnect.restore(prefs, active) { true }
    val retry =
        launch(start = CoroutineStart.UNDISPATCHED) {
          stop(2) { error("Previous start still pending") }
        }
    retry.cancelAndJoin()
    assertTrue(UpdateReconnect.pending(prefs))
    UpdateReconnect.restore(prefs, active) { error("Start already dispatched") }
    UpdateReconnect.onStartFailed()
    assertFalse(stop(3) { error("Previous start failed and the VPN is down") })
    assertTrue(UpdateReconnect.pending(prefs))
  }

  @Test
  fun aColdProcessNeedsOnlyTheExistingDurableFlag() = runTest {
    prefs.edit().putBoolean("updateReconnect", true).apply()
    active.value = false
    var starts = 0
    UpdateReconnect.restore(prefs, active) { ++starts == 1 }
    assertEquals(1, starts)
    assertTrue(UpdateReconnect.pending(prefs))
    active.value = true
    UpdateReconnect.onTunnelActive(prefs)
    assertFalse(prefs.contains("updateReconnect"))
  }

  @Test
  fun bootExpiresRecoveryEvenIfTheStopCompletesLater() = runTest {
    val install =
        launch(start = CoroutineStart.UNDISPATCHED) { stop { UpdateReconnect.claimStop(1) } }
    install.cancelAndJoin()
    val recovery =
        launch(start = CoroutineStart.UNDISPATCHED) {
          UpdateReconnect.restore(prefs, active) { error("A reboot ended that session") }
        }
    UpdateReconnect.clear(prefs)
    recovery.join()
    active.value = false
    UpdateReconnect.restore(prefs, active) { error("The late close cannot restart the VPN") }
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun rejectedAndFailedStartsCanRetryButDispatchDoesNotResolveRecovery() = runTest {
    stopAndClose()
    var starts = 0
    val start = { ++starts > 1 }
    UpdateReconnect.afterReplacement(prefs, active.value, wasActive = true, start)
    assertEquals(1, starts)
    assertTrue(UpdateReconnect.pending(prefs))
    UpdateReconnect.restore(prefs, active, start)
    assertEquals(2, starts)
    UpdateReconnect.afterReplacement(prefs, active.value, wasActive = true, start)
    UpdateReconnect.restore(prefs, active, start)
    assertEquals(2, starts)
    assertTrue(UpdateReconnect.pending(prefs))
    UpdateReconnect.onStartFailed() // Foreground promotion or WantRunning failed after dispatch.
    UpdateReconnect.restore(prefs, active, start)
    assertEquals(3, starts)
    assertTrue(UpdateReconnect.pending(prefs))
    active.value = true
    UpdateReconnect.onTunnelActive(prefs)
    UpdateReconnect.onStartFailed() // A stale failure cannot revive a resolved request.
    active.value = false
    UpdateReconnect.restore(prefs, active) { error("Reconnected twice") }
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun replacementRecoversAnActiveSessionEvenWithoutAnUpdaterStop() = runTest {
    active.value = false
    UpdateReconnect.afterReplacement(prefs, active.value, wasActive = false) { error("Was off") }
    assertFalse(UpdateReconnect.pending(prefs))
    UpdateReconnect.afterReplacement(prefs, active.value, wasActive = true) { true }
    assertTrue(UpdateReconnect.pending(prefs))
    UpdateReconnect.restore(prefs, active) { error("Start already dispatched") }
    active.value = true
    UpdateReconnect.afterReplacement(prefs, active.value, wasActive = true) { error("Already up") }
    assertFalse(UpdateReconnect.pending(prefs))
  }

  @Test
  fun pendingRecoveryBelongsToTheAccountThatWasStopped() = runTest {
    val app = mock<UninitializedApp>()
    whenever(app.toolsPrefs()).thenReturn(prefs)
    whenever(app.retireAccountRecovery()).thenCallRealMethod()
    active.value = false
    var cancellations = 0
    val tools = EverydayTools({ if (it) cancellations++ }) { prefs }
    mockStatic(Class.forName("com.tailscale.ipn.EverydayKt"), CALLS_REAL_METHODS).use { functions ->
      functions.`when`<EverydayTools> { Everyday }.thenReturn(tools)
      for (destination in listOf(true, false, null)) {
        UpdateReconnect.afterReplacement(prefs, active = false, wasActive = true) { false }
        prefs.edit().putLong("resume", 55).putString("owner", "old").apply()
        var pauses = 0
        val result =
            switchAfterPause(
                pause = {
                  pauses++
                  Result.success(false)
                },
                switch = { Result.failure(IOException("lost reply")) },
                destinationIsCurrent = { destination },
                reconnect = { error("queued resume must not follow the switch") },
                keepOff = tools::paused,
                retireRecovery = app::retireAccountRecovery,
            )
        assertTrue(result.isFailure)
        val original = destination == false
        assertEquals(if (original) 1 else 2, pauses)
        assertEquals(original, allowAutomaticStart(tools.held(), tools.deadline(), 55))
        assertEquals(original, UpdateReconnect.pending(prefs))
        var starts = 0
        UpdateReconnect.restore(prefs, active) {
          starts++
          true
        }
        assertEquals(if (original) 1 else 0, starts)
        UpdateReconnect.clear(prefs)
      }
    }
    assertEquals(2, cancellations)
    verify(app, org.mockito.kotlin.times(2)).tunnelWasActive = false
  }

  @Test
  fun aColdDisconnectBlocksAQueuedReplacementStartButAStaleDisconnectLeavesRulesAlone() {
    val app = mock<UninitializedApp>()
    whenever(app.toolsPrefs()).thenReturn(prefs)
    whenever(app.stopVPN()).thenCallRealMethod()
    val tools = EverydayTools { prefs }
    mockStatic(Class.forName("com.tailscale.ipn.EverydayKt"), CALLS_REAL_METHODS).use { functions ->
      functions.`when`<EverydayTools> { Everyday }.thenReturn(tools)
      assertTrue(app.stopVPN())
      assertFalse(tools.held())
      var queued = false
      UpdateReconnect.afterReplacement(prefs, active = false, wasActive = true) {
        queued = true
        true
      }
      assertTrue(queued)
      assertTrue(allowAutomaticStart(tools.held(), tools.deadline(), 0))
      assertTrue(app.stopVPN())
      assertFalse(UpdateReconnect.pending(prefs))
      assertFalse(allowAutomaticStart(tools.held(), tools.deadline(), 0))
    }
  }

  @Test
  fun explicitDisconnectExpiresBlockedOrInFlightRecovery() = runTest {
    for (accepted in listOf(false, true)) {
      active.value = true
      stopAndClose()
      UpdateReconnect.afterReplacement(prefs, active.value, wasActive = true) { accepted }
      assertTrue(UpdateReconnect.pending(prefs))
      UpdateReconnect.clear(prefs)
      UpdateReconnect.onStartFailed()
      UpdateReconnect.restore(prefs, active) { error("Manual disconnect must win") }
      assertFalse(UpdateReconnect.pending(prefs))
    }
  }
}
