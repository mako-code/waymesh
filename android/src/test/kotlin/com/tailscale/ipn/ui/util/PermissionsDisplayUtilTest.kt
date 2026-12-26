// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionsDisplayUtilTest {
  private val storage = "com.android.externalstorage.documents"

  @Test
  fun storageVolumesKeepTheirIdentityWithoutGuessingTheMedium() {
    assertEquals("1234-ABCD › Drop", friendlyTreeName(storage, "1234-ABCD:Drop"))
    assertEquals("1234-ABCD", friendlyTreeName(storage, "1234-ABCD:"))
    assertEquals("Internal storage › Drop", friendlyTreeName(storage, "primary:Drop"))
  }

  @Test
  fun otherProvidersOwnTheMeaningOfTheirTreeIds() {
    assertEquals("primary:Drop", friendlyTreeName("example.documents", "primary:Drop"))
    assertEquals("account:42:Drop", friendlyTreeName("example.documents", "account:42:Drop"))
  }
}
