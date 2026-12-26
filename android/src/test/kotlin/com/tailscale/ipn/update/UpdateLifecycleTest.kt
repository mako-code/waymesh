// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

  @Test
  fun aPausedReloadCannotReleaseADownloadOrConsumeAPrompt() = lifecycleTest {
    val managed = MutableStateFlow(false)
    val lifecycle = UpdateLifecycle(managed, {}, {})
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
    var restores = 0
    var liveSession = false
    val lifecycle =
        UpdateLifecycle(
            managed,
            restore = {
              assertFalse("Must not abandon a live session on return", liveSession)
              restores++
            },
            withdraw = { liveSession = false },
        )
    val first =
        launch(start = CoroutineStart.UNDISPATCHED) {
          lifecycle.whileResumed(backgroundScope, reload = {}) { awaitCancellation() }
        }
    assertFalse(lifecycle.ready.value)
    managed.value = false
    assertTrue(lifecycle.ready.value)
    assertEquals(1, restores)
    liveSession = true
    first.cancelAndJoin() // Android showed its prompt but has not sent a final status.
    assertFalse(lifecycle.ready.value)

    lifecycle.whileResumed(backgroundScope, reload = {}) {
      assertTrue(lifecycle.ready.value)
      assertTrue(liveSession)
      assertEquals(1, restores)
      managed.value = true
      assertFalse(lifecycle.ready.value)
      assertFalse(liveSession)
    }
    managed.value = false
    assertFalse("Unenrollment while paused cannot open the gate", lifecycle.ready.value)
  }
}
