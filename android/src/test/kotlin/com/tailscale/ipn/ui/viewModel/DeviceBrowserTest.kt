// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.PeerSet
import com.tailscale.ipn.ui.util.withPinnedSection
import org.junit.Assert.*
import org.junit.Test

class DeviceBrowserTest {
  private val phone = Tailcfg.Node(StableID = "self", Name = "phone.example.", User = 1)
  private val nas =
      Tailcfg.Node(
          StableID = "nas",
          Name = "nas.example.",
          ComputedName = "Store",
          User = 2,
          Online = true,
          Addresses = listOf("100.64.0.2/32", "fd7a::a/128"),
      )
  private val tablet =
      nas.copy(
          StableID = "tab",
          Name = "tablet.example.",
          ComputedName = "tablet",
          User = 1,
          Online = false,
          Addresses = listOf("100.64.0.3/32"),
      )
  private val lab =
      tablet.copy(
          StableID = "lab",
          Name = "nas.lab.",
          ComputedName = "alpha",
          Online = null,
          Addresses = listOf("100.64.0.4/32"),
      )
  private val groups =
      listOf(PeerSet(1, "Alice", listOf(phone, lab, tablet)), PeerSet(2, "Bob", listOf(nas)))
  private val devices =
      HomeDevices(
          phone.StableID,
          groups.withPinnedSection(listOf("tab", "nas")),
          groups.associate { it.id to it.title },
      )

  private fun browse(
      query: String = "",
      order: DeviceOrder = DeviceOrder.Default,
      online: Boolean = false,
  ) = devices.browse(query, online, order, connected = true)

  @Test
  fun explicitSortOrdersAreCaseInsensitiveAndNeverMutateDefaultPins() {
    assertEquals(listOf(lab, nas, tablet), browse(order = DeviceOrder.Name).nodes)
    assertEquals(listOf(tablet, nas, lab), browse(order = DeviceOrder.ReverseName).nodes)
    assertEquals(listOf(nas, tablet, lab), browse(order = DeviceOrder.OnlineFirst).nodes)
    assertEquals(listOf(tablet, nas, lab), browse().nodes)
    assertSame(devices.all, browse("  ").nodes)
    assertSame(devices.online, browse(online = true).nodes)
    assertEquals(setOf("nas", "tab"), devices.pinned)
  }

  @Test
  fun searchesAliasesOwnersAndBothAddressFamiliesIncludingPinnedDevices() {
    for (q in listOf(" stor ", "BOB", "100.64.0.2", "FD7A::A")) {
      assertEquals(q, listOf(nas), browse(q).nodes)
      assertTrue(browse(q).exact.isEmpty())
    }
    assertEquals(listOf(phone), browse("phone", online = true).nodes)
    assertEquals(listOf(tablet, phone, lab), browse("alice").nodes)
    assertTrue(browse("absent").nodes.isEmpty())
  }

  @Test
  fun onlineFilterAppliesToEveryOrderAndExactMatches() {
    for (choice in DeviceOrder.entries) {
      assertEquals(listOf(nas), browse(order = choice, online = true).nodes)
      val result = browse("NAS:443", choice, online = true)
      assertEquals(listOf(nas), result.nodes)
      assertEquals(setOf("nas"), result.exact)
      assertTrue(browse("tablet", choice, online = true).nodes.isEmpty())
    }
  }

  @Test
  fun exactSmartDnsMatchesAreUniqueAndUseOnlyTheCurrentConnectedSnapshot() {
    val result = browse("nas", DeviceOrder.Name)
    assertEquals(listOf(lab, nas), result.nodes)
    assertEquals(setOf("lab", "nas"), result.exact)
    assertEquals(listOf(nas), browse("NAS.example.:443").nodes)
    assertTrue(devices.browse("nas", false, DeviceOrder.Default, connected = false).exact.isEmpty())
    assertTrue(
        HomeDevices("next", emptyList())
            .browse("nas", false, DeviceOrder.Name, true)
            .nodes
            .isEmpty(),
    )
  }
}
