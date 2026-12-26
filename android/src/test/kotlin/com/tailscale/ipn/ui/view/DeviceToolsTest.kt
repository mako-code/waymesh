// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.viewModel.AccountMutations
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DeviceToolsTest {
  @Test
  fun staleOrUnknownOwnerCannotSaveTheCurrentAccountsPreferences() = runTest {
    for (active in listOf(null, "server|two|2", "other|one|1")) {
      assertNull(
          routePresetPrefs("server|one|1", { active }, { true }) {
            error("read another account's preferences")
          },
      )
    }
  }

  @Test
  fun saveRechecksReadinessAndExitSelectionAfterTheOwnerRead() = runTest {
    var ready = true
    var prefs = Ipn.Prefs(ExitNodeID = "exit")
    suspend fun check(change: () -> Unit) =
        routePresetPrefs(
            "one",
            {
              change()
              "one"
            },
            { ready },
            { prefs },
        )
    assertSame(prefs, check {})
    assertNull(check { ready = false })
    ready = true
    assertNull(check { prefs = Ipn.Prefs(ExitNodeID = "auto:any") })
  }

  @Test
  fun lateOwnerReplyCannotAuthorizeSavingAfterASwitch() = runTest {
    val prefs =
        routePresetPrefs(
            "one",
            {
              AccountMutations.start(backgroundScope) { Result.success(Unit) }!!.await()
              "one"
            },
            { true },
            { Ipn.Prefs() },
        )
    assertNull(prefs)
  }
}
