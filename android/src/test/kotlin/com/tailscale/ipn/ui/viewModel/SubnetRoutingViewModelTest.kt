// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.SubnetRoutingDataSource
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubnetRoutingViewModelTest {
  private val writes = mutableListOf<Ipn.MaskedPrefs>()
  private val source =
      object : SubnetRoutingDataSource {
        override val prefs =
            MutableStateFlow<Ipn.Prefs?>(Ipn.Prefs(AdvertiseRoutes = listOf("10.0.0.0/24")))

        override fun editPrefs(
            scope: CoroutineScope,
            prefsOut: Ipn.MaskedPrefs,
            callback: (Result<Ipn.Prefs>) -> Unit,
        ) {
          writes += prefsOut
        }

        override fun reloadPrefs(scope: CoroutineScope, callback: (Result<Ipn.Prefs>) -> Unit) {}
      }

  @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

  @After fun tearDown() = Dispatchers.resetMain()

  @Test
  fun addingAnAdvertisedRouteKeepsTheDialogOpenWithAnError() {
    val model = SubnetRoutingViewModel(source)
    model.startEditingRoute("")

    model.doneEditingRoute("10.0.0.0/24")

    assertTrue(model.isPresentingDialog.value)
    assertEquals(R.string.route_already_exists, model.dialogError.value)
    assertTrue(writes.isEmpty())

    model.updateDialogTextFieldValue("10.1.0.0/24")
    assertNull(model.dialogError.value)
  }

  @Test
  fun aRouteThatCannotBeSavedYetKeepsTheDialogOpen() {
    val model = SubnetRoutingViewModel(source)
    model.startEditingRoute("")
    model.doneEditingRoute("10.1.0.0/24")
    assertEquals(listOf("10.0.0.0/24", "10.1.0.0/24"), writes.single().AdvertiseRoutes)
    assertFalse(model.isPresentingDialog.value)

    // The first write has not answered yet.
    model.startEditingRoute("")
    model.doneEditingRoute("10.2.0.0/24")

    assertTrue(model.isPresentingDialog.value)
    assertEquals(R.string.route_not_saved, model.dialogError.value)
    assertEquals(1, writes.size)
  }
}
