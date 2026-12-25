// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import org.junit.Assert.assertEquals
import org.junit.Test

class TaildropNotifierTest {
  @Test
  fun onlyTheFirstFileOfABatchMakesASound() {
    val quiet = listOf(0L, 4_000L, 13_000L, 23_000L, 60_000L).map(TaildropNotifier::joinsPrevious)
    assertEquals(listOf(false, true, true, false, false), quiet)
  }
}
