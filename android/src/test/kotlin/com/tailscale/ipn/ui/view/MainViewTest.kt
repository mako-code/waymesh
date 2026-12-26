// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.isTailscaleControl
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainViewTest {
  @Test
  fun approvalRequiresKnownPublicControlPreferences() {
    assertFalse(canOpenAdminConsole(null))
    assertFalse(canOpenAdminConsole(Ipn.Prefs(ControlURL = "https://control.example")))
    assertTrue(canOpenAdminConsole(Ipn.Prefs()))
    assertTrue(canOpenAdminConsole(Ipn.Prefs(ControlURL = "https://controlplane.tailscale.com/")))
    assertTrue(canOpenAdminConsole(Ipn.Prefs(ControlURL = "https://login.tailscale.com")))
    assertTrue(isTailscaleControl(null))
  }

  @Test
  fun forcedExitHidesTheTvToggleEvenBeforeTheOfflineStatusUpdates() {
    for (state in
        listOf(
            NodeState.ACTIVE_AND_RUNNING,
            NodeState.ACTIVE_NOT_RUNNING,
            NodeState.OFFLINE_ENABLED,
            NodeState.WAITING,
        )) {
      assertFalse(state.name, showExitNodeAction(state, "forced"))
      assertTrue(state.name, showExitNodeAction(state, null))
    }
    assertFalse(showExitNodeAction(NodeState.OFFLINE_MDM, "forced"))
    assertFalse(showExitNodeAction(NodeState.OFFLINE_MDM, null))
    assertFalse(showExitNodeAction(NodeState.OFFLINE_DISABLED, null))
    assertFalse(showExitNodeAction(NodeState.NONE, null))
    assertFalse(showExitNodeAction(null, null))
    assertTrue(showExitNodeAction(NodeState.RUNNING_AS_EXIT_NODE, "forced"))
  }
}
