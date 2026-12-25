// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnValidationTest {
  private val offline = MutableStateFlow<String?>(null)
  private val below = MutableStateFlow<String?>("wifi")
  private val requests = mutableListOf<Pair<Long, String>>()

  private fun check(body: suspend TestScope.() -> Unit) = runTest {
    backgroundScope.launch {
      requestChecks(offline, below) { requests += currentTime / 1000 to it }
    }
    body()
  }

  @Test
  fun checksAnOfflineVpnAFewTimesAndThenLeavesItToAndroid() = check {
    offline.value = "vpn"
    advanceTimeBy(3_600_000)
    assertEquals(listOf(1L to "vpn", 5L to "vpn", 20L to "vpn", 80L to "vpn"), requests)
  }

  @Test
  fun stopsOnceTheVpnWorks() = check {
    offline.value = "vpn"
    advanceTimeBy(2_000)
    offline.value = null
    advanceTimeBy(600_000)
    assertEquals(listOf(1L to "vpn"), requests)
  }

  @Test
  fun waitsForTheNetworkBelowAndStartsOverWhenItChanges() = check {
    below.value = null
    offline.value = "vpn"
    advanceTimeBy(600_000)
    assertEquals(emptyList<Pair<Long, String>>(), requests)
    below.value = "mobile"
    advanceTimeBy(2_000)
    below.value = "wifi"
    advanceTimeBy(2_000)
    assertEquals(listOf(601L to "vpn", 603L to "vpn"), requests)
  }
}
