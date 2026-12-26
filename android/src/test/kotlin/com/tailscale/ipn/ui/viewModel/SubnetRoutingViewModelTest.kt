// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.SubnetRoutingDataSource
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
  private lateinit var completeWrite: (Result<Ipn.Prefs>) -> Unit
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
          completeWrite = callback
        }

        override fun reloadPrefs(scope: CoroutineScope, callback: (Result<Ipn.Prefs>) -> Unit) {}
      }

  private lateinit var model: SubnetRoutingViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    model = SubnetRoutingViewModel(source)
  }

  @After
  fun tearDown() {
    model.viewModelScope.cancel()
    Dispatchers.resetMain()
  }

  @Test
  fun subnetToggleReportsAnOverriddenPreferenceAndClearsTheErrorOnRetry() {
    for (enabled in listOf(true, false)) {
      source.prefs.value = Ipn.Prefs(RouteAll = !enabled)
      model.toggleUseSubnets(enabled)
      assertEquals(Ipn.MaskedPrefs(RouteAllSet = true), writes.last())
      assertEquals(enabled, writes.last().RouteAll)
      completeWrite(Result.success(Ipn.Prefs(RouteAll = !enabled)))
      assertFalse(model.saving.value)
      assertEquals(!enabled, model.routeAll.value)
      assertFalse(model.currentError.value.isNullOrBlank())

      model.toggleUseSubnets(enabled)
      completeWrite(Result.success(Ipn.Prefs(RouteAll = enabled)))
      assertNull(model.currentError.value)
      // Only a notification can change the displayed value.
      assertEquals(!enabled, model.routeAll.value)
    }
  }

  @Test
  fun advertisedRoutesDoNotCheckAnUnmaskedSubnetToggle() {
    model.deleteRoute("10.0.0.0/24")
    assertEquals(Ipn.MaskedPrefs(AdvertiseRoutesSet = true), writes.single())
    completeWrite(Result.success(Ipn.Prefs(RouteAll = true)))
    assertNull(model.currentError.value)
  }

  @Test
  fun addingAnAdvertisedRouteKeepsTheDialogOpenWithAnError() {
    model.startEditingRoute("")

    model.doneEditingRoute("10.0.0.0/24")

    assertTrue(model.isPresentingDialog.value)
    assertEquals(R.string.route_already_exists, model.dialogError.value)
    assertTrue(writes.isEmpty())

    model.updateDialogTextFieldValue("10.1.0.0/24")
    assertNull(model.dialogError.value)
  }

  @Test
  fun aRemovedEditTargetIsNeverAddedBack() {
    model.startEditingRoute("10.0.0.0/24")
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf("10.1.0.0/24"))

    model.doneEditingRoute("10.2.0.0/24")

    assertTrue(model.isPresentingDialog.value)
    assertEquals(R.string.route_no_longer_advertised, model.dialogError.value)
    assertTrue(writes.isEmpty())
  }

  @Test
  fun editingOneRoutePreservesOtherChangesWhileTheDialogWasOpen() {
    model.startEditingRoute("10.0.0.0/24")
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf("::/0", "10.0.0.0/24", "0.0.0.0/0"))

    model.doneEditingRoute("10.0.0.0/25")

    assertEquals(listOf("::/0", "10.0.0.0/25", "0.0.0.0/0"), writes.single().AdvertiseRoutes)
    assertFalse(model.isPresentingDialog.value)
  }

  @Test
  fun alternateSpellingsCannotDuplicateAnAdvertisedPrefix() {
    source.prefs.value =
        Ipn.Prefs(AdvertiseRoutes = listOf("2001:db8::/32", "::ffff:192.0.2.0/120"))
    model.startEditingRoute("")
    model.doneEditingRoute("2001:0DB8:0:0:0:0:0:0/32")
    assertEquals(R.string.route_already_exists, model.dialogError.value)
    model.stopEditingRoute()

    model.startEditingRoute("2001:db8::/32")
    model.doneEditingRoute("::FFFF:c000:0200/120")
    assertEquals(R.string.route_already_exists, model.dialogError.value)
    assertTrue(model.isPresentingDialog.value)

    model.doneEditingRoute("2001:0DB8::/32")
    assertFalse(model.isPresentingDialog.value)
    assertTrue(writes.isEmpty())
  }

  @Test
  fun acceptsNetworkAndHostRoutesInBothAddressFamilies() {
    for (route in
        listOf(
            "0.0.0.0/0",
            "::/0",
            "192.0.2.128/25",
            "192.0.2.1/32",
            "2001:DB8:8000::/33",
            "fe80::1/128",
            "::ffff:192.0.2.0/120",
            "ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255/128",
        )) assertTrue(route, SubnetRoutingViewModel.isValidCIDR(route))
  }

  @Test
  fun invalidPrefixesAreRejectedInTheFieldAndOnCommit() {
    model.startEditingRoute("")
    for (route in
        listOf(
            "10.0.0.0/024",
            "10.0.0.0/+24",
            "10.0.0.0/24/24",
            "010.0.0.0/24",
            "192.0.2.129/25",
            "2001:db8::/064",
            "2001:db8::1/64",
            "fe80::1%eth0/128",
            "::ffff:192.0.02.0/120",
            "1:2:3:4:5:6::7:8/128",
            "2001::db8::/32",
            "example.org/24",
        )) {
      model.updateDialogTextFieldValue(route)
      assertFalse(route, model.isTextFieldValueValid.value)
      model.doneEditingRoute(route)
      assertEquals(route, R.string.enter_valid_route, model.dialogError.value)
    }
    assertTrue(writes.isEmpty())
  }

  @Test
  fun aRouteThatCannotBeSavedYetKeepsTheDialogOpen() {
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
