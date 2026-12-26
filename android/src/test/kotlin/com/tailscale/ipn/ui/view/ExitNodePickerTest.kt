// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import com.tailscale.ipn.ui.model.ExitNode
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.util.LoadingIndicator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExitNodePickerTest {
  private val node = ExitNode(id = "exit", label = "Exit", online = true, selected = false)

  @Test
  fun pendingSelectionIgnoresTapsAndOnlyASuccessfulRetryNavigates() = runTest {
    val firstReply = CompletableDeferred<Result<Ipn.Prefs>>()
    val writes = mutableListOf<ExitNode>()
    var failures = 0
    var navigations = 0
    val select =
        exitNodeSelectionHandler(
            setExitNode = {
              writes += it
              if (writes.size == 1) firstReply.await() else Result.success(Ipn.Prefs())
            },
            reportFailure = {
              assertTrue(LoadingIndicator.isBusy)
              failures++
            },
            onNavigateBackHome = {
              assertFalse(LoadingIndicator.isBusy)
              navigations++
            },
        )

    val none = node.copy(id = null, label = "None")
    select(node)
    select(none)
    assertFalse(LoadingIndicator.isBusy)
    runCurrent()
    assertEquals(listOf(node), writes)
    assertTrue(LoadingIndicator.isBusy)

    firstReply.complete(Result.failure(IllegalStateException("rejected")))
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
    assertEquals(1, failures)
    assertEquals(0, navigations)

    select(none)
    runCurrent()
    assertEquals(listOf(node, none), writes)
    assertEquals(1, failures)
    assertEquals(1, navigations)
  }

  @Test
  fun cancellingPickerReleasesLoadingWithoutFailureOrNavigation() = runTest {
    val select =
        backgroundScope.exitNodeSelectionHandler(
            setExitNode = { awaitCancellation() },
            reportFailure = { fail("Cancellation reported as a failed write") },
            onNavigateBackHome = { fail("Navigated after cancellation") },
        )
    select(node)
    runCurrent()
    assertTrue(LoadingIndicator.isBusy)
    backgroundScope.cancel()
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
  }
}
