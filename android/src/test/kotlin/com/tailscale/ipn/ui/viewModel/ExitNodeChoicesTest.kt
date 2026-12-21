// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.exitNodes
import org.junit.Assert.*
import org.junit.Test

class ExitNodeChoicesTest {
  private val routes = listOf("0.0.0.0/0", "::/0")
  private val exit =
      Tailcfg.Node(StableID = "exit", Name = "exit", AllowedIPs = routes, Online = true)
  private val laptop = Tailcfg.Node(StableID = "laptop", Name = "laptop", Online = true)

  private fun map(vararg peers: Tailcfg.Node) =
      Netmap.NetworkMap(Tailcfg.Node(StableID = "self"), peers.toList(), "test", emptyMap(), false)

  private fun mullvad(id: String, city: String, priority: Int, online: Boolean = true) =
      exit.copy(
          StableID = id,
          Name = "$id.mullvad.ts.net.",
          Online = online,
          Hostinfo =
              Tailcfg.Hostinfo(
                  Location =
                      Tailcfg.Location(
                          Country = "Sweden",
                          CountryCode = "SE",
                          City = city,
                          Priority = priority,
                      ),
              ),
      )

  @Test
  fun missingOrRevokedExitNodeStaysActiveAndIsShownAsUnavailable() {
    val prefs = Ipn.Prefs(ExitNodeID = "exit")
    for (net in listOf(map(laptop), map(laptop, exit.copy(AllowedIPs = emptyList())))) {
      val choices = exitNodeChoices(net, prefs)
      assertTrue(choices.anyActive)
      assertTrue(choices.activeUnavailable)
    }
    val present = exitNodeChoices(map(exit), prefs)
    assertTrue(present.anyActive)
    assertFalse(present.activeUnavailable)
    assertTrue(present.tailnetNodes.single().selected)
  }

  @Test
  fun nothingIsReportedMissingBeforeTheNetworkMapLoads() {
    val choices = exitNodeChoices(null, Ipn.Prefs(ExitNodeID = "exit"))
    assertFalse(choices.loaded)
    assertTrue(choices.anyActive)
    assertFalse(choices.activeUnavailable)
    assertFalse(exitNodeChoices(map(exit), Ipn.Prefs()).anyActive)
  }

  @Test
  fun automaticSelectionWaitsInsteadOfReportingAnUnavailableNode() {
    val choices = exitNodeChoices(map(exit), Ipn.Prefs(ExitNodeID = "auto:any"))
    assertTrue(choices.anyActive)
    assertTrue(choices.waiting)
    assertFalse(choices.activeUnavailable)
    assertFalse(exitNodeChoices(map(exit), Ipn.Prefs(ExitNodeID = "exit")).waiting)
  }

  @Test
  fun rebuildingFromAnUnrelatedPeerChangeYieldsEqualChoices() {
    val prefs = Ipn.Prefs()
    val nodes = arrayOf(exit, mullvad("se1", "Malmö", 1))
    assertEquals(
        exitNodeChoices(map(laptop, *nodes), prefs),
        exitNodeChoices(map(laptop.copy(Online = false), *nodes), prefs),
    )
  }

  @Test
  fun mullvadOffersTheSelectedOrBestOnlineNodePerCity() {
    val net =
        map(
            mullvad("sto", "Stockholm", 5),
            mullvad("mal1", "Malmö", 1),
            mullvad("mal2", "Malmö", 9),
            mullvad("got", "Gothenburg", 20, online = false),
        )
    val free = exitNodeChoices(net, Ipn.Prefs())
    assertEquals(listOf("mal2", "sto"), free.mullvadNodesByCountryCode["SE"]?.map { it.id })
    assertEquals("mal2", free.mullvadBestByCountry["SE"]?.id)
    assertEquals(3, free.mullvadCount)
    val chosen = exitNodeChoices(net, Ipn.Prefs(ExitNodeID = "mal1"))
    assertEquals(listOf("mal1", "sto"), chosen.mullvadNodesByCountryCode["SE"]?.map { it.id })
    assertFalse(chosen.activeUnavailable)
  }

  @Test
  fun connectionControlsListExitNodesOnceByName() {
    val net = map(exit.copy(StableID = "b", Name = "beta"), laptop, exit, exit)
    assertEquals(listOf("beta", "exit"), net.exitNodes().map { it.exitNodeName })
    assertTrue(null.exitNodes().isEmpty())
  }
}
