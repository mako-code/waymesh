// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.util.ConnectionMode
import com.tailscale.ipn.ui.util.LoadingIndicator
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PolishTest {
  @Test
  fun probesNeverOverlapOrCatchUpAfterASlowReply() = runTest {
    val starts = mutableListOf<Long>()
    probeSeries {
      starts += currentTime
      delay(if (starts.size == 1) 1750 else 10)
    }
    assertEquals(10, starts.size)
    assertEquals(1750L, starts[1])
    assertEquals(9750L, starts.last())
  }

  @Test
  fun stoppingADelayedPingCancelsAllRemainingRequests() = runTest {
    var replies = 0
    var started = 0
    val job = launch {
      probeSeries {
        started++
        delay(1500)
        replies++
      }
    }
    advanceTimeBy(300)
    job.cancelAndJoin()
    advanceUntilIdle()
    assertEquals(1, started)
    assertEquals(0, replies)
  }

  @Test
  fun routeComesFromTheIndividualResponse() {
    val ping = IpnState.PingResult("192.0.2.1", "", 0.05)
    assertTrue(ping.copy(Endpoint = "192.0.2.2:1").route() is ConnectionMode.Direct)
    assertTrue(ping.copy(PeerRelay = "relay").route() is ConnectionMode.PeerRelay)
    val derp = ping.copy(DERPRegionCode = "fra").route()
    assertTrue(derp is ConnectionMode.Derp)
    assertEquals("FRA", (derp as ConnectionMode.Derp).relayName)
    assertTrue(ping.route() is ConnectionMode.NotConnected)
  }

  @Test
  fun duplicateWritesCannotShareTheSameLoadingSlot() {
    assertTrue(LoadingIndicator.tryStart())
    try {
      assertFalse(LoadingIndicator.tryStart())
      LoadingIndicator.start()
      LoadingIndicator.stop()
      assertTrue(LoadingIndicator.isBusy)
    } finally {
      LoadingIndicator.stop()
    }
    assertFalse(LoadingIndicator.isBusy)
  }
}
