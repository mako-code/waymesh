// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.RunExitNodeDataSource
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
      object : RunExitNodeDataSource {
        var backend: Ipn.Prefs? = null
        var delayReads = false
        val reads = ArrayDeque<(Result<Ipn.Prefs>) -> Unit>()
        override val prefs =
            MutableStateFlow<Ipn.Prefs?>(Ipn.Prefs(AdvertiseRoutes = listOf("10.0.0.0/24")))

        override fun editPrefs(
            scope: CoroutineScope,
            prefsOut: Ipn.MaskedPrefs,
            callback: (Result<Ipn.Prefs>) -> Unit,
        ) {
          writes += prefsOut
          completeWrite = { result ->
            result.onSuccess { backend = it }
            callback(result)
          }
        }

        override fun reloadPrefs(scope: CoroutineScope, callback: (Result<Ipn.Prefs>) -> Unit) {
          if (delayReads) reads.addLast(callback)
          else callback(Result.success(backend ?: checkNotNull(prefs.value)))
        }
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
  fun consecutiveDeletesDoNotRestoreTheFirstRouteBeforeTheBusCatchesUp() {
    val a = "10.0.0.0/24"
    val b = "10.1.0.0/24"
    val exit = listOf("0.0.0.0/0", "::/0")
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf(a, b) + exit)
    model.deleteRoute(a)
    assertEquals(listOf(b) + exit, writes.single().AdvertiseRoutes)
    completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = listOf(b) + exit)))
    assertFalse(model.saving.value)

    // Both taps arrived before the notification for the first PATCH.
    model.deleteRoute(b)
    assertEquals(exit, writes.last().AdvertiseRoutes)
    completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = exit)))
    assertFalse(model.saving.value)
    assertEquals(exit, model.advertisedRoutes.value)

    // The second notification arrives first. The first must not overwrite it or the next edit.
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = exit)
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf(b) + exit)
    assertEquals(exit, model.advertisedRoutes.value)
    model.startEditingRoute("")
    model.doneEditingRoute(a)
    assertEquals(exit + a, writes.last().AdvertiseRoutes)
  }

  @Test
  fun checkingALateNotificationCannotReplaceANewerAcknowledgement() {
    val a = "10.0.0.0/24"
    val b = "10.1.0.0/24"
    val afterFirstDelete = Ipn.Prefs(AdvertiseRoutes = listOf(b))
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf(a, b))
    model.deleteRoute(a)
    completeWrite(Result.success(afterFirstDelete))
    model.deleteRoute(b)

    source.delayReads = true
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf(a))
    val checking = source.reads.removeFirst()
    completeWrite(Result.success(Ipn.Prefs()))
    checking(Result.success(afterFirstDelete))

    assertTrue(model.advertisedRoutes.value.isEmpty())
    assertFalse(model.saving.value)
    // The PATCH already supplied the latest routes. No further read or notification is needed.
    assertTrue(source.reads.isEmpty())
  }

  @Test
  fun laterExternalChangesToSubnetsAndExitRoutesAreKeptWhenEditing() {
    val original = "10.0.0.0/24"
    val added = "10.1.0.0/24"
    val replacement = "10.2.0.0/24"
    val exit = listOf("0.0.0.0/0", "::/0")
    model.startEditingRoute("")
    model.doneEditingRoute(added)
    completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = listOf(original, added))))
    model.startEditingRoute(added)

    source.backend = Ipn.Prefs(AdvertiseRoutes = listOf(added) + exit)
    source.prefs.value = source.backend
    assertEquals(listOf(added) + exit, model.advertisedRoutes.value)
    // Even an older notification during editing cannot bring the removed route back.
    source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf(original, added))
    assertEquals(listOf(added) + exit, model.advertisedRoutes.value)
    model.doneEditingRoute(replacement)
    assertEquals(listOf(replacement) + exit, writes.last().AdvertiseRoutes)
  }

  @Test
  fun enablingAnExitAfterAMissedSubnetNotificationKeepsOnlyCurrentRoutes() = runTest {
    val exit = RunExitNodeViewModel(source)
    try {
      model.deleteRoute("10.0.0.0/24")
      completeWrite(Result.success(Ipn.Prefs()))
      // The bus still advertises the deleted subnet. A different subnet was added elsewhere.
      source.backend = Ipn.Prefs(AdvertiseRoutes = listOf("10.1.0.0/24"))
      val enabling = async { exit.setRunningExitNode(true) }
      runCurrent()
      val expected = listOf("10.1.0.0/24", "0.0.0.0/0", "::/0")
      assertEquals(expected, writes.last().AdvertiseRoutes)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = expected)))
      assertTrue(enabling.await().isSuccess)
      assertTrue(exit.isRunningExitNode.value)
      source.prefs.value = source.backend
      source.prefs.value = Ipn.Prefs(AdvertiseRoutes = listOf("10.0.0.0/24"))
      assertTrue(exit.isRunningExitNode.value)
      source.backend = Ipn.Prefs(AdvertiseRoutes = listOf("10.1.0.0/24"))
      source.prefs.value = source.backend
      assertFalse(exit.isRunningExitNode.value)
    } finally {
      exit.viewModelScope.cancel()
    }
  }

  @Test
  fun subnetAndExitChangesWaitForEachOthersOutstandingReplacements() = runTest {
    val exit = RunExitNodeViewModel(source)
    val defaults = listOf("0.0.0.0/0", "::/0")
    try {
      model.deleteRoute("10.0.0.0/24")
      val enabling = async { exit.setRunningExitNode(true) }
      runCurrent()
      assertEquals(1, writes.size)
      completeWrite(Result.success(Ipn.Prefs()))
      runCurrent()
      assertEquals(defaults, writes.last().AdvertiseRoutes)

      model.startEditingRoute("")
      model.doneEditingRoute("10.1.0.0/24")
      assertEquals(2, writes.size)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = defaults)))
      assertTrue(enabling.await().isSuccess)
      runCurrent()
      assertEquals(defaults + "10.1.0.0/24", writes.last().AdvertiseRoutes)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = writes.last().AdvertiseRoutes)))

      val stopping = async { exit.setRunningExitNode(false) }
      runCurrent()
      assertEquals(listOf("10.1.0.0/24"), writes.last().AdvertiseRoutes)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = writes.last().AdvertiseRoutes)))
      assertTrue(stopping.await().isSuccess)
      assertFalse(exit.isRunningExitNode.value)
    } finally {
      exit.viewModelScope.cancel()
    }
  }

  @Test
  fun leavingTheExitScreenCannotReleaseAPendingWriteToAnotherEditor() = runTest {
    val exit = RunExitNodeViewModel(source)
    val defaults = listOf("0.0.0.0/0", "::/0")
    try {
      val enabling = async { exit.setRunningExitNode(true) }
      runCurrent()
      val applied = checkNotNull(writes.single().AdvertiseRoutes)
      assertEquals(listOf("10.0.0.0/24") + defaults, applied)
      enabling.cancelAndJoin()
      model.deleteRoute("10.0.0.0/24")
      assertEquals(1, writes.size)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = applied)))
      runCurrent()
      assertEquals(defaults, writes.last().AdvertiseRoutes)
      completeWrite(Result.success(Ipn.Prefs(AdvertiseRoutes = defaults)))
      assertFalse(model.saving.value)
    } finally {
      exit.viewModelScope.cancel()
    }
  }

  @Test
  fun staleExitSwitchCannotReplaceAnActiveExitOrIgnoreAReadFailure() = runTest {
    val exit = RunExitNodeViewModel(source)
    try {
      source.backend = Ipn.Prefs(ExitNodeID = "missing")
      assertTrue(exit.setRunningExitNode(true).isFailure)
      source.delayReads = true
      val enabling = async { exit.setRunningExitNode(true) }
      runCurrent()
      source.reads.removeFirst()(Result.failure(Exception("unavailable")))
      assertTrue(enabling.await().isFailure)
      assertTrue(writes.isEmpty())
    } finally {
      exit.viewModelScope.cancel()
    }
  }

  @Test
  fun aDelayedReadCannotOverwriteNewExitRoutesOrWriteAfterPrefsDisappear() {
    val before = checkNotNull(source.prefs.value)
    val advertising =
        before.copy(
            AdvertiseRoutes = before.AdvertiseRoutes.orEmpty() + listOf("0.0.0.0/0", "::/0"),
        )
    source.delayReads = true
    for (after in listOf(advertising, null)) {
      source.prefs.value = before
      model.deleteRoute("10.0.0.0/24")
      source.prefs.value = after
      source.reads.removeFirst()(Result.success(before))
      assertTrue(writes.isEmpty())
      assertFalse(model.saving.value)
      assertFalse(model.currentError.value.isNullOrBlank())
      assertEquals(after?.AdvertiseRoutes.orEmpty(), model.advertisedRoutes.value)
      model.onErrorDismissed()
    }
  }

  @Test
  fun aMissingReadReleasesTheEditorAndItsLateAnswerCannotWrite() = runTest {
    source.delayReads = true
    model.startEditingRoute("")
    model.doneEditingRoute("10.1.0.0/24")
    assertTrue(model.saving.value)
    val late = source.reads.removeFirst()
    model.deleteRoute("10.0.0.0/24")
    assertTrue(source.reads.isEmpty())
    advanceTimeBy(36_000)
    assertFalse(model.saving.value)
    assertEquals(R.string.route_not_saved, model.dialogError.value)
    assertTrue(model.isPresentingDialog.value)
    source.delayReads = false
    model.doneEditingRoute("10.2.0.0/24")
    late(Result.success(Ipn.Prefs()))
    assertEquals(listOf("10.0.0.0/24", "10.2.0.0/24"), writes.single().AdvertiseRoutes)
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
