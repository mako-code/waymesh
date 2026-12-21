// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeepLinkDeviceTest {
  private val phone = Tailcfg.Node(ID = 1, StableID = "self", ComputedName = "phone")
  private val nas = Tailcfg.Node(ID = 2, StableID = "peer", ComputedName = "nas")
  private val map =
      Netmap.NetworkMap(
          SelfNode = phone,
          Peers = emptyList(),
          Domain = "",
          UserProfiles = emptyMap(),
          TKAEnabled = false,
          DNS = null,
          AllCaps = emptyList(),
      )

  @Test
  fun waitsForTheMapThatHoldsTheDevice() = runTest {
    val maps = MutableStateFlow<Netmap.NetworkMap?>(null)
    val found = async { awaitDevice(maps, "NAS") }
    runCurrent()
    maps.value = map
    runCurrent()
    assertFalse(found.isCompleted)
    maps.value = map.copy(Peers = listOf(nas))
    assertEquals(nas, found.await())
  }

  @Test
  fun findsThisDeviceWithoutPeersAndGivesUpOnUnknownOnes() = runTest {
    val maps = MutableStateFlow<Netmap.NetworkMap?>(map)
    assertEquals(phone, awaitDevice(maps, "phone"))
    val missing = async { awaitDevice(maps, "gone") }
    advanceUntilIdle()
    assertNull(missing.await())
  }
}
