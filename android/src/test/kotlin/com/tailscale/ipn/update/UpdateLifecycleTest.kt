// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import com.tailscale.ipn.MemoryPreferences
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateLifecycleTest {
  private fun lifecycleTest(test: suspend TestScope.() -> Unit) = runTest {
    Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
    try {
      test()
    } finally {
      backgroundScope.coroutineContext.job.cancelAndJoin()
      Dispatchers.resetMain()
    }
  }

  private fun TestScope.resume(lifecycle: UpdateLifecycle, reload: suspend () -> Unit = {}) =
      backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        lifecycle.whileResumed(backgroundScope, reload) { awaitCancellation() }
      }

  @Test
  fun aPausedReloadCannotReleaseADownloadOrConsumeAPrompt() = lifecycleTest {
    val managed = MutableStateFlow(false)
    val lifecycle = UpdateLifecycle(managed, {}, {}, {})
    val reload = CompletableDeferred<Unit>()
    val download = launch { lifecycle.ready.first { it } }
    val resume =
        launch(start = CoroutineStart.UNDISPATCHED) {
          lifecycle.whileResumed(
              backgroundScope,
              // Simulate a blocking restrictions read that outlives the activity's resume.
              reload = { withContext(NonCancellable) { reload.await() } },
          ) {
            error("Stale resume collected a prompt")
          }
        }
    runCurrent()
    assertFalse(lifecycle.ready.value)
    assertTrue(download.isActive)
    resume.cancel()
    reload.complete(Unit)
    resume.join()
    runCurrent()
    assertFalse(lifecycle.ready.value)
    assertTrue(download.isActive)

    // The next resume discovers enrollment before an outstanding download can stop the VPN.
    lifecycle.whileResumed(backgroundScope, reload = { managed.value = true }) {
      assertFalse(lifecycle.ready.value)
    }
    runCurrent()
    assertTrue(download.isActive)
    download.cancelAndJoin()
  }

  @Test
  fun aManagedFirstOpenInitializesBeforeManualInstallAndKeepsObserving() = lifecycleTest {
    val managed = MutableStateFlow(true)
    var initializations = 0
    var liveSession = false
    var offered = false
    val lifecycle =
        UpdateLifecycle(
            managed,
            initialize = {
              assertFalse("Must not abandon a live session on return", liveSession)
              initializations++
            },
            withdraw = {
              liveSession = false
              offered = false
            },
            restoreRelease = {
              assertFalse(managed.value)
              assertFalse(liveSession)
              offered = true
            },
        )
    val first = resume(lifecycle)
    assertFalse(lifecycle.ready.value)
    assertEquals(1, initializations)
    assertFalse(offered)
    managed.value = false
    assertTrue(lifecycle.ready.value)
    assertTrue("No automatic check is needed to restore the offer", offered)
    liveSession = true
    first.cancelAndJoin() // Android showed its prompt but has not sent a final status.
    assertFalse(lifecycle.ready.value)

    lifecycle.whileResumed(backgroundScope, reload = {}) {
      assertTrue(lifecycle.ready.value)
      assertTrue(liveSession)
      assertEquals(1, initializations)
      managed.value = true
      assertFalse(lifecycle.ready.value)
      assertFalse(liveSession)
      assertFalse(offered)
      managed.value = false
      assertTrue(offered)
      managed.value = true
    }
    managed.value = false
    assertFalse("Unenrollment while paused cannot open the gate", lifecycle.ready.value)
    lifecycle.whileResumed(backgroundScope, reload = {}) {
      assertTrue(offered)
      assertEquals(1, initializations)
    }
  }

  @Test
  fun pausesDuringStopAndDelayKeepTheVerifiedSessionUntilAFreshResume() = lifecycleTest {
    val prefs = MemoryPreferences()
    val active = MutableStateFlow(true)
    val lifecycle = UpdateLifecycle(MutableStateFlow(false), {}, {}, {})
    var stops = 0
    var starts = 0
    var commits = 0
    try {
      val first = resume(lifecycle)
      val install = launch {
        lifecycle.commitWhenReady(
            releaseExitNode = { onStopping ->
              UpdateReconnect.stop(prefs, active, 7, lifecycle.ready) {
                onStopping()
                if (++stops > 1) assertTrue(UpdateReconnect.claimStop(7))
                if (stops > 2) {
                  active.value = false
                  UpdateReconnect.onTunnelClosed()
                }
                true
              }
            },
            restoreTunnel = { onClosed ->
              UpdateReconnect.restore(prefs, active) {
                onClosed()
                starts++
                active.value = true
                true
              }
              if (active.value) UpdateReconnect.onTunnelActive(prefs)
            },
        ) {
          assertTrue(lifecycle.ready.value)
          commits++
          true
        }
      }
      runCurrent()
      assertEquals(1, stops)
      first.cancelAndJoin() // The service has not yet claimed the stop.
      advanceTimeBy(6_000)
      assertTrue(install.isActive)
      assertFalse(UpdateReconnect.claimStop(7))
      assertFalse(UpdateReconnect.pending(prefs))
      assertEquals(0, starts)

      val closing = resume(lifecycle)
      runCurrent()
      closing.cancelAndJoin() // The service claimed the stop, but has not closed the tunnel.
      advanceTimeBy(6_000)
      assertTrue(install.isActive)
      assertTrue(UpdateReconnect.pending(prefs))
      assertEquals(0, starts)
      active.value = false
      UpdateReconnect.onTunnelClosed()
      runCurrent()
      assertTrue(active.value)
      assertEquals(1, starts)

      val settling = resume(lifecycle)
      advanceTimeBy(1_499)
      assertFalse(active.value)
      settling.cancelAndJoin()
      runCurrent()
      assertTrue(active.value)
      assertEquals(2, starts)
      assertEquals(0, commits)

      val reload = CompletableDeferred<Unit>()
      resume(lifecycle) { reload.await() }
      advanceTimeBy(6_000)
      assertFalse(lifecycle.ready.value)
      assertEquals(3, stops)
      assertTrue(install.isActive)
      reload.complete(Unit)
      advanceTimeBy(1_499)
      assertTrue(lifecycle.ready.value)
      assertEquals(4, stops)
      assertEquals(0, commits)
      install.join()
      assertEquals(1, commits)
    } finally {
      UpdateReconnect.clear(prefs)
    }
  }

  private class TestInstall(scope: TestScope, restartAccepted: Boolean) {
    val prefs = MemoryPreferences()
    val active = MutableStateFlow(true)
    val lifecycle = UpdateLifecycle(MutableStateFlow(false), {}, {}, {})
    val commits = mutableListOf<Long>()
    var starts = 0
    var stops = 0

    val job = scope.launch {
      lifecycle.commitWhenReady(
          releaseExitNode = { onStopping ->
            UpdateReconnect.stop(prefs, active, 7, lifecycle.ready) {
              onStopping()
              stops++
              assertTrue(UpdateReconnect.claimStop(7))
              true
            }
          },
          restoreTunnel = { onClosed ->
            UpdateReconnect.restore(prefs, active) {
              onClosed()
              starts++
              restartAccepted
            }
          },
      ) {
        assertTrue(lifecycle.ready.value)
        commits += scope.testScheduler.currentTime
        true
      }
    }

    fun closeTunnel() {
      active.value = false
      UpdateReconnect.onTunnelClosed()
    }
  }

  private fun retryTest(
      restartAccepted: Boolean = false,
      test: suspend TestScope.(TestInstall, Job) -> Unit,
  ) = lifecycleTest {
    val install = TestInstall(this, restartAccepted)
    try {
      val first = resume(install.lifecycle)
      runCurrent()
      assertEquals(1, install.stops)
      test(install, first)
    } finally {
      install.job.cancelAndJoin()
      UpdateReconnect.clear(install.prefs)
    }
  }

  @Test
  fun aRefusedRestartLeavesTheRestOfTheSettlingDelayInForce() = retryTest { install, first ->
    install.closeTunnel()
    advanceTimeBy(400)
    first.cancelAndJoin()
    advanceTimeBy(300)
    assertEquals(1, install.starts)
    assertFalse(install.active.value)
    resume(install.lifecycle)
    install.job.join()
    assertEquals(listOf(1_500L), install.commits)
    assertTrue(UpdateReconnect.pending(install.prefs))
  }

  @Test
  fun aStopThatClosesWhilePausedStillSettlesWhenRecoveryIsRefused() = retryTest { install, first ->
    first.cancelAndJoin()
    advanceTimeBy(2_000)
    assertEquals(0, install.starts)
    install.closeTunnel()
    advanceTimeBy(300)
    assertEquals(1, install.starts)
    resume(install.lifecycle)
    install.job.join()
    assertEquals(listOf(2_000L + 1_500), install.commits)
    assertTrue(UpdateReconnect.pending(install.prefs))
  }

  @Test
  fun aFailedRestartRacingAnotherPauseDoesNotResetTheSettlingDelay() =
      retryTest(restartAccepted = true) { install, first ->
        install.closeTunnel()
        advanceTimeBy(200)
        first.cancelAndJoin()
        val second = resume(install.lifecycle)
        advanceTimeBy(200)
        second.cancel()
        UpdateReconnect.onStartFailed()
        runCurrent()
        assertEquals(2, install.starts)
        assertEquals(1, install.stops)
        UpdateReconnect.onStartFailed()
        resume(install.lifecycle)
        install.job.join()
        assertEquals(listOf(1_500L), install.commits)
      }

  @Test
  fun aSlowRestartStillLeavesTimeToStopTheReplacementTunnel() =
      retryTest(restartAccepted = true) { install, first ->
        install.closeTunnel()
        runCurrent()
        first.cancelAndJoin()
        resume(install.lifecycle)
        advanceTimeBy(4_800)
        assertEquals(1, install.starts)
        assertEquals(1, install.stops)
        install.active.value = true
        UpdateReconnect.onTunnelActive(install.prefs)
        runCurrent()
        assertEquals(2, install.stops)
        advanceTimeBy(750)
        install.closeTunnel()
        install.job.join()
        assertEquals(listOf(4_800L + 750 + 1_500), install.commits)
        assertTrue(UpdateReconnect.pending(install.prefs))
      }

  @Test
  fun cancellationDuringTheRemainingDelayStopsTheInstallImmediately() =
      retryTest { install, first ->
        install.closeTunnel()
        advanceTimeBy(400)
        first.cancelAndJoin()
        resume(install.lifecycle)
        advanceTimeBy(300)
        install.job.cancelAndJoin()
        assertEquals(700L, testScheduler.currentTime)
        advanceTimeBy(5_000)
        assertTrue(install.commits.isEmpty())
        assertTrue(UpdateReconnect.pending(install.prefs))
        assertFalse(UpdateReconnect.claimStop(7))
      }

  @Test
  fun aStalledRestartStillTimesOutAndKeepsRecoveryPending() = lifecycleTest {
    val prefs = MemoryPreferences()
    try {
      UpdateReconnect.afterReplacement(prefs, active = false, wasActive = true) { true }
      val failure = runCatching {
        UpdateReconnect.stop(prefs, MutableStateFlow(false), 7, MutableStateFlow(true)) {
          error("Stop dispatched before restart")
        }
      }
      assertTrue(failure.exceptionOrNull() is IOException)
      assertEquals(5_000L, testScheduler.currentTime)
      assertTrue(UpdateReconnect.pending(prefs))
      assertFalse(UpdateReconnect.claimStop(7))
    } finally {
      UpdateReconnect.clear(prefs)
    }
  }

  @Test
  fun aQuickReturnRechecksWhetherTheExitNodeIsStillInUse() = lifecycleTest {
    val lifecycle = UpdateLifecycle(MutableStateFlow(false), {}, {}, {})
    var stops = 0
    var restores = 0
    var commits = 0
    val install = launch {
      lifecycle.commitWhenReady({ ++stops == 1 }, { restores++ }) {
        commits++
        true
      }
    }
    lifecycle.whileResumed(backgroundScope, reload = {}) {
      runCurrent()
      assertEquals(1, stops)
    }
    // Resume before the install job even sees the pause. The exit node is no longer selected.
    resume(lifecycle)
    runCurrent()
    assertEquals(1, restores)
    assertEquals(2, stops)
    assertEquals(0, commits)
    install.join()
    assertEquals(1_500L, testScheduler.currentTime)
    assertEquals(1, commits)
  }

  @Test
  fun cancellationDuringSettingsReloadAndEnrollmentEndTheInstall() = lifecycleTest {
    for (enroll in listOf(false, true)) {
      val managed = MutableStateFlow(false)
      lateinit var install: Job
      val lifecycle = UpdateLifecycle(managed, {}, { install.cancel() }, {})
      val first = resume(lifecycle)
      install = launch {
        lifecycle.commitWhenReady({ true }, {}) { error("Committed a cancelled session") }
      }
      advanceTimeBy(500)
      first.cancelAndJoin()
      val reload = CompletableDeferred<Unit>()
      resume(lifecycle) { reload.await() }
      assertFalse(lifecycle.ready.value)
      if (enroll) managed.value = true else install.cancel()
      reload.complete(Unit)
      runCurrent()
      assertTrue(install.isCancelled)
      assertEquals(!enroll, lifecycle.ready.value)
      managed.value = false
      advanceTimeBy(2_000)
      assertTrue(lifecycle.ready.value)
    }
  }

  @Test
  fun aStopFailureInTheForegroundEndsPreparation() = lifecycleTest {
    val lifecycle = UpdateLifecycle(MutableStateFlow(false), {}, {}, {})
    resume(lifecycle)
    val result = runCatching {
      lifecycle.commitWhenReady({ throw IOException("Stop refused") }, {}) {
        error("Committed after a failed stop")
      }
    }
    assertTrue(result.exceptionOrNull() is IOException)
  }
}
