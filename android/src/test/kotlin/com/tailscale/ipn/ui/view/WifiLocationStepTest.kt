// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiLocationStepTest {
  @Test
  fun preciseGrantAdvancesEvenWhileBackgroundAccessIsMissing() {
    assertEquals(WifiLocationStep.PRECISE, wifiLocationStep(29, precise = false, canRead = false))
    assertEquals(WifiLocationStep.BACKGROUND, wifiLocationStep(29, precise = true, canRead = false))
    assertEquals(WifiLocationStep.SETTINGS, wifiLocationStep(30, precise = true, canRead = false))
  }

  @Test
  fun deniedRequestsLeadToSettingsIndependently() {
    assertEquals(
        WifiLocationStep.SETTINGS,
        wifiLocationStep(29, false, false, preciseDenied = true),
    )
    assertEquals(
        WifiLocationStep.SETTINGS,
        wifiLocationStep(29, true, false, backgroundDenied = true),
    )
    assertEquals(
        WifiLocationStep.BACKGROUND,
        wifiLocationStep(29, true, false, preciseDenied = true),
    )
    assertEquals(
        WifiLocationStep.PRECISE,
        wifiLocationStep(29, false, false, backgroundDenied = true),
    )
  }

  @Test
  fun accessGrantedInSettingsSupersedesDenials() {
    for (sdk in listOf(28, 29, 30)) {
      assertEquals(
          WifiLocationStep.READY,
          wifiLocationStep(sdk, true, true, preciseDenied = true, backgroundDenied = true),
      )
    }
  }
}
