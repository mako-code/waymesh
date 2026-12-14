// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.PeerSet
import com.tailscale.ipn.ui.util.resolveDeviceNames
import org.junit.Assert.*
import org.junit.Test

class SmartDnsTest {
  private val peer =
      Tailcfg.Node(
          StableID = "one",
          Name = "nas.my.test.",
          ComputedName = "Personal",
          Addresses = listOf("100.64.0.1/32"),
      )
  private val other =
      peer.copy(
          StableID = "two",
          Name = "nas.shared.test.",
          Addresses = listOf("fd7a:115c:a1e0::2/128"),
          Online = false,
      )

  private fun lookup(q: String, vararg nodes: Tailcfg.Node) =
      resolveDeviceNames(listOf(PeerSet(1L, null, nodes.toList())), q)

  @Test
  fun acceptsBothPortBoundaries() {
    assertEquals(listOf(peer), lookup("nas:1", peer))
    assertEquals(listOf(peer), lookup("nas.my.test:65535", peer, other))
  }

  @Test
  fun shortFullyQualifiedAndPorts() {
    for (q in
        listOf("NAS", "nas.my.test.", " NAS.My.test ", "nas:443", "nas.my.test:8080")) assertEquals(
        q,
        listOf(peer),
        lookup(q, peer),
    )
  }

  @Test
  fun ambiguousShortNameKeepsEveryDistinctPeer() {
    assertEquals(listOf(peer, other), lookup("nas:443", peer, other, peer))
    assertEquals(listOf(peer, other), lookup("nas", peer, other, peer))
    assertEquals(listOf(other), lookup("nas.shared.test", peer, other))
  }

  @Test
  fun neverGuessOrUseDisplayAlias() {
    for (q in
        listOf(
            "na",
            "Personal",
            "nas.other",
            "nas.my.test.evil",
            "nas..",
            "nas:65536",
            "nas:0",
            "nas:/",
            "https://nas",
            "nas@other",
            "100.64.0.1",
            "",
        )) assertTrue(q, lookup(q, peer).isEmpty())
  }

  @Test
  fun noResultsFromOldOrHiddenPeers() {
    assertEquals(listOf(peer), lookup("nas", peer))
    assertTrue(lookup("nas").isEmpty())
    assertTrue(lookup("nas", peer.copy(Addresses = null), peer.copy(StableID = "")).isEmpty())
    assertEquals(listOf(other), lookup("nas", other))
  }
}
