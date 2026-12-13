// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import org.junit.Assert.*
import org.junit.Test

class LockKeyTest {
  @Test
  fun noCopyActionForMissingOrUninitialisedKeys() {
    for (value in listOf(null, "", " ", "nlpub:", "nlpub:" + "0".repeat(64), "nodekey:0000")) {
      assertNull(displayLockKey(value))
    }
  }

  @Test
  fun displayPublicPrefixAndKeepTheKeyBytes() {
    val value = "0".repeat(62) + "ab"
    assertEquals("tlpub:$value", displayLockKey("nlpub:$value"))
    assertEquals("tlpub:$value", displayLockKey("tlpub:$value"))
    assertEquals("nodekey:$value", displayLockKey("nodekey:$value"))
  }
}
