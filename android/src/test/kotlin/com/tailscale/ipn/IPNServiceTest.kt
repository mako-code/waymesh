// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import com.tailscale.ipn.ui.viewModel.AppRules
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.*

@OptIn(ExperimentalCoroutinesApi::class)
class IPNServiceTest {
  @Test
  fun deniedForegroundStartRetiresOnlyTheFailedRequest() {
    val global =
        UninitializedApp::class.java.getDeclaredField("appInstance").apply { isAccessible = true }
    val previous = global.get(null)
    val app = mock<App>()
    val prefs = MemoryPreferences()
    val notification = mock<Notification>()
    val service = mock<IPNService>()
    val intent = mock<Intent> { on { action } doReturn IPNService.ACTION_START_VPN }
    whenever(app.getEncryptedPrefs()).thenReturn(prefs)
    whenever(app.buildStatusNotification(eq(true), any(), anyOrNull(), anyOrNull()))
        .thenReturn(notification)
    doThrow(SecurityException()).whenever(service).startForeground(any(), same(notification))
    doCallRealMethod().whenever(service).onStartCommand(intent, 0, 9)
    try {
      global.set(null, app)
      mockStatic(TSLog::class.java).use {
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 9))
      }
      verify(service).startForeground(UninitializedApp.STATUS_NOTIFICATION_ID, notification)
      verify(service).stopSelfResult(9)
      verify(app, never()).setWantRunning(any())
    } finally {
      global.set(null, previous)
    }
  }

  @Test
  fun delayedStartDoesNotOvertakeStopAndDuplicateRequestsCollapse() = runTest {
    val requested = mutableListOf<Boolean>()
    val callbacks = mutableListOf<(Result<Boolean>) -> Unit>()
    val writer =
        RunningPreferenceWriter(backgroundScope) { desired, done ->
          requested.add(desired)
          callbacks.add(done)
        }
    writer.submit(true)
    runCurrent()
    writer.submit(false)
    writer.submit(true)
    writer.submit(false)
    runCurrent()
    assertEquals(listOf(true), requested)
    callbacks.first()(Result.success(true))
    runCurrent()
    assertEquals(listOf(true, false), requested)
    callbacks.last()(Result.success(false))
    runCurrent()
    assertEquals(listOf(true, false), requested)
  }

  @Test
  fun failedOrTimedOutPreferenceEditCannotWedgeFollowingRequests() = runTest {
    val requested = mutableListOf<Boolean>()
    val errors = mutableListOf<Throwable>()
    val writer =
        RunningPreferenceWriter(backgroundScope, { errors.add(it) }) { desired, done ->
          requested.add(desired)
          when (requested.size) {
            1 -> Unit
            2 -> done(Result.failure(Exception()))
            else -> done(Result.success(desired))
          }
        }
    writer.submit(false)
    runCurrent()
    writer.submit(true)
    advanceTimeBy(35_001)
    writer.submit(false)
    runCurrent()
    assertEquals(listOf(false, true, false), requested)
    assertEquals(2, errors.size)
  }

  @Test
  fun everyEditResolvesEvenWhenSupersededOrTimedOut() = runTest {
    val callbacks = mutableListOf<(Result<Boolean>) -> Unit>()
    val writer = RunningPreferenceWriter(backgroundScope, {}) { _, done -> callbacks.add(done) }
    val first = writer.submit(true)
    runCurrent()
    val superseded = writer.submit(false)
    val last = writer.submit(true)
    runCurrent()
    assertEquals(false, first.isCompleted)
    assertEquals(true, superseded.isCompleted)
    assertTrue(superseded.await().isFailure)
    callbacks.first()(Result.success(true))
    runCurrent()
    assertEquals(true, first.isCompleted)
    assertEquals(false, last.isCompleted)
    advanceTimeBy(35_001)
    assertEquals(true, last.isCompleted)
    assertTrue(last.await().exceptionOrNull() is java.util.concurrent.TimeoutException)
  }

  @Test
  fun changingRulesCannotWakeAnInactiveTunnel() {
    for (state in com.tailscale.ipn.ui.model.Ipn.State.entries) {
      assertEquals(false, shouldRestartForAppRules(state, false))
      assertEquals(
          state.name == "Running" || state.name == "Starting",
          shouldRestartForAppRules(state, true),
      )
    }
  }

  @Test
  fun builderTracksEffectivePackageRulesAndManagedDns() {
    val split = builderPolicy(null, " app.a, ,app.b ", named = true, managed = false)
    assertEquals(BuilderPolicy(setOf("app.a", "app.b"), false, true), split)
    assertEquals(split.copy(inheritNamedDns = false), builderPolicy("", "app.a,app.b", true, true))
    val included = builderPolicy("app.c", "app.a", true, true)
    assertEquals(BuilderPolicy(setOf("app.c"), true, false), included)
    assertEquals(included, builderPolicy("app.c", "app.b", false, true))
    assertEquals(BuilderPolicy(emptySet(), false, true), builderPolicy(null, null, true, false))
  }

  @Test
  fun managedPackageOrderAndDuplicatesDoNotChangeTheTunnel() {
    val original = "app.a, app.b"
    val equivalent = " app.b, app.a, ,app.b "
    assertEquals(
        builderPolicy(original, null, false, true),
        builderPolicy(equivalent, null, false, true),
    )
    assertEquals(
        builderPolicy(null, original, false, true),
        builderPolicy(null, equivalent, false, true),
    )
  }

  @Test
  fun managedNamesAreResolvedAgainOnInstallAndRemoval() {
    val absent = PackageManager.NameNotFoundException()
    for (include in listOf(true, false)) {
      val manager = mock<PackageManager>()
      val policy =
          BuilderPolicy(setOf("late"), include, false).withPackageDefaults("self", emptyList())
      whenever(manager.getPackageUid("late", 0))
          .thenThrow(absent)
          .thenReturn(12345)
          .thenThrow(absent)
      whenever(manager.getPackageUid("late", PackageManager.MATCH_UNINSTALLED_PACKAGES))
          .thenThrow(absent)
      val before = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
      val installed = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
      val removed = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
      for (builder in listOf(before, installed, removed)) {
        policy.resolve(manager).applyPackages(null) { builder }
        if (include) verify(builder).addAllowedApplication("self")
      }
      if (include) verify(installed).addAllowedApplication("late")
      else verify(installed).addDisallowedApplication("late")
      verifyNoMoreInteractions(before, installed, removed)
    }
  }

  @Test
  fun aRetainedAppIsRecheckedEvenWhenAndroidReportsAReplacement() {
    val intent = mock<Intent>()
    whenever(intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)).thenReturn(true)
    whenever(intent.action).thenReturn(Intent.ACTION_PACKAGE_REMOVED)
    assertEquals(false, intent.changesPackageRules())
    whenever(intent.action).thenReturn(Intent.ACTION_PACKAGE_ADDED)
    assertEquals(true, intent.changesPackageRules())

    for (include in listOf(true, false)) {
      val manager = mock<PackageManager>()
      whenever(manager.getPackageUid("app", 0))
          .thenReturn(10101)
          .thenThrow(PackageManager.NameNotFoundException())
          .thenReturn(10101)
      whenever(manager.getPackageUid("app", PackageManager.MATCH_UNINSTALLED_PACKAGES))
          .thenReturn(10101)
      val policy = BuilderPolicy(setOf("app"), include, false)
      val previous = policy.resolve(manager)
      val installed = MutableStateFlow<InstalledPolicy?>(previous)
      val retained = policy.resolve(manager)
      assertEquals(true, installed.needsBuilderRefresh(retained))
      val builder = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
      val (_, applied) = retained.applyPackages(previous) { builder }
      assertEquals(setOf("app"), applied.submitted.toSet())
      assertNotEquals(previous.submitted, applied.submitted)
      if (include) verify(builder, times(2)).addAllowedApplication("app")
      else verify(builder, times(2)).addDisallowedApplication("app")
      installed.value = applied
      val restored = policy.resolve(manager)
      assertEquals(true, installed.needsBuilderRefresh(restored))
      val (_, actual) = restored.applyPackages(applied) { builder }
      assertNotEquals(applied.submitted, actual.submitted)
      installed.value = actual
      assertEquals(false, installed.needsBuilderRefresh(policy.resolve(manager)))
    }
  }

  @Test
  fun reinstallDuringEstablishmentReplacesAndroidsUidRangesEvenIfTheUidIsReused() {
    for (include in listOf(true, false)) {
      val uids = if (include) mapOf("self" to 10100, "app" to 10101) else mapOf("app" to 10101)
      val desired = InstalledPolicy(BuilderPolicy(uids.keys, include, false), uids)
      val installed = MutableStateFlow<InstalledPolicy?>(null)
      val changes = PackageRemovals()
      val initial = changes.beforeLookup()
      // Android looks up the names between removal and reinstall. Our own lookup
      // returns the same UID on both sides of that gap.
      changes.record("app")
      installed.value =
          desired.applyPackages(null, initial) { mock(defaultAnswer = RETURNS_SELF) }.second
      changes.applied()
      repeat(2) { attempt ->
        val previous = installed.value!!
        val removed = changes.beforeLookup()
        assertTrue(installed.needsBuilderRefresh(desired, removed))
        // A failed establish must not lose the event either.
        assertTrue(installed.needsBuilderRefresh(desired, changes.beforeLookup()))
        val (_, applied) =
            desired.applyPackages(previous, removed) { mock(defaultAnswer = RETURNS_SELF) }
        assertNotEquals(previous.submitted, applied.submitted)
        assertEquals(uids.keys, applied.submitted.toSet())
        installed.value = applied
        if (attempt == 0) changes.record("app")
        changes.applied()
      }
      changes.record("unrelated")
      assertFalse(installed.needsBuilderRefresh(desired, changes.beforeLookup()))
    }
  }

  @Test
  fun repeatedBuilderRejectionWaitsForANewPackageEvent() {
    val policy = BuilderPolicy(setOf("app", "self"), true, false)
    val desired = InstalledPolicy(policy, mapOf("app" to 10101, "self" to 10100))
    val installed = MutableStateFlow<InstalledPolicy?>(null)
    repeat(2) { attempt ->
      val builder = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
      whenever(builder.addAllowedApplication("app"))
          .thenThrow(PackageManager.NameNotFoundException())
      val (_, applied) = desired.applyPackages(installed.value) { builder }
      assertEquals(listOf("self"), applied.submitted)
      assertEquals(attempt == 1, applied.policy == policy)
      installed.value = applied
    }
    assertTrue(installed.needsBuilderRefresh(desired))
    val (_, restored) =
        desired.applyPackages(installed.value) { mock(defaultAnswer = RETURNS_SELF) }
    assertEquals(policy.packages, restored.submitted.toSet())
  }

  @Test
  fun rejectingAnOwnerUninstalledNameDoesNotLoopOrPreventReinstall() {
    val policy = BuilderPolicy(setOf("app"), false, false)
    val retained = InstalledPolicy(policy, mapOf("app" to null))
    val builder = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    whenever(builder.addDisallowedApplication("app"))
        .thenThrow(PackageManager.NameNotFoundException())
    val next = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    val builders = listOf(builder, next).iterator()
    val (_, applied) = retained.applyPackages(null) { builders.next() }
    val installed = MutableStateFlow<InstalledPolicy?>(applied)
    assertEquals(emptyList<String>(), applied.submitted)
    assertEquals(policy, applied.policy)
    assertEquals(false, installed.needsBuilderRefresh(retained))
    val reinstalled = InstalledPolicy(policy, mapOf("app" to 10101))
    assertEquals(true, installed.needsBuilderRefresh(reinstalled))
    reinstalled.applyPackages(applied) { next }
    verify(next).addDisallowedApplication("app")
  }

  @Test
  fun consecutiveReinstallsChangeAndroidsListWithoutDroppingAnyRules() {
    for (include in listOf(true, false)) {
      // A single exclusion has no second entry to reorder.
      val base = if (include) mapOf("self" to 10100) else emptyMap()
      val policy = BuilderPolicy(base.keys + "app", include, false)
      val installed =
          MutableStateFlow<InstalledPolicy?>(InstalledPolicy(policy, base + ("app" to 10101)))
      for (uid in 10102..10103) {
        val desired = InstalledPolicy(policy, base + ("app" to uid))
        assertEquals(true, installed.needsBuilderRefresh(desired))
        val builder = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
        val (_, actual) = desired.applyPackages(installed.value) { builder }
        assertNotEquals(installed.value!!.submitted, actual.submitted)
        assertEquals(policy.packages, actual.submitted.toSet())
        assertEquals(desired.uids, actual.uids)
        if (include) {
          verify(builder).addAllowedApplication("self")
          verify(builder).addAllowedApplication("app")
        } else {
          verify(builder, times(actual.submitted.size)).addDisallowedApplication("app")
        }
        verifyNoMoreInteractions(builder)
        installed.value = actual
        val edit = policy.copy(packages = policy.packages + "absent")
        assertEquals(false, installed.needsBuilderRefresh(InstalledPolicy(edit, desired.uids)))
        assertEquals(edit, installed.value!!.policy)
        assertEquals(actual.submitted, installed.value!!.submitted)
        // A DNS-only rebuild must retain the order Android has already seen.
        val dns = InstalledPolicy(edit.copy(inheritNamedDns = true), desired.uids)
        assertEquals(true, installed.needsBuilderRefresh(dns))
        val (_, refreshed) =
            dns.applyPackages(installed.value) { mock(defaultAnswer = RETURNS_SELF) }
        assertEquals(actual.submitted, refreshed.submitted)
      }
    }
  }

  @Test
  fun failedAdditionCannotHideAReassignedUid() {
    val policy = BuilderPolicy(setOf("app"), false, false)
    val old = InstalledPolicy(policy, mapOf("app" to 10100))
    val replacement = InstalledPolicy(policy, mapOf("app" to 10101))
    val extra =
        InstalledPolicy(
            policy.copy(packages = setOf("app", "gone")),
            replacement.uids + ("gone" to 10102),
        )
    val first = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    whenever(first.addDisallowedApplication("gone"))
        .thenThrow(PackageManager.NameNotFoundException())
    val second = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    val attempts = listOf(first, second).iterator()
    val (accepted, applied) = extra.applyPackages(old) { attempts.next() }
    assertEquals(second, accepted)
    verify(second, times(2)).addDisallowedApplication("app")
    assertNotEquals(old.submitted, applied.submitted)
    assertEquals(replacement.uids, applied.uids)

    val race = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    whenever(race.addDisallowedApplication("app"))
        .thenReturn(race)
        .thenThrow(PackageManager.NameNotFoundException())
    val cleared = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    val retry = listOf(race, cleared).iterator()
    val (final, gone) = replacement.applyPackages(old) { retry.next() }
    assertEquals(cleared, final)
    verifyNoInteractions(cleared)
    assertEquals(emptyMap<String, Int>(), gone.uids)
    assertEquals(emptyList<String>(), gone.submitted)
  }

  @Test
  fun removalBetweenPackageLookupAndBuilderCallRechecksTheMissingUid() = runTest {
    val builder = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    whenever(builder.addAllowedApplication("gone"))
        .thenThrow(PackageManager.NameNotFoundException())
    val policy = BuilderPolicy(setOf("gone", "self"), true, false)
    val desired = InstalledPolicy(policy, mapOf("gone" to 10101, "self" to 10100))
    val next = mock<VpnService.Builder>(defaultAnswer = RETURNS_SELF)
    val attempts = listOf(builder, next).iterator()
    val (_, applied) = desired.applyPackages(null) { attempts.next() }
    verify(builder).addAllowedApplication("gone")
    verify(next).addAllowedApplication("self")
    assertEquals(mapOf("self" to 10100), applied.uids)
    val installed = MutableStateFlow<InstalledPolicy?>(applied)
    val requested = mutableListOf<BuilderPolicy>()
    staleBuilderPolicies(installed, MutableStateFlow(policy))
        .onEach { requested.add(it) }
        .launchIn(backgroundScope)
    runCurrent()
    assertEquals(listOf(policy), requested)
    assertEquals(true, installed.needsBuilderRefresh(desired))
  }

  @Test
  fun appSelectionIsAppliedAsAPairUnlessOverriddenByPolicy() {
    val user = AppRules(true, setOf("app.b", "app.a"))
    assertEquals(
        BuilderPolicy(setOf("app.a", "app.b"), true, true),
        builderPolicy(null, null, true, false, user),
    )
    assertEquals(
        BuilderPolicy(setOf("excluded"), false, false),
        builderPolicy(null, "excluded", true, true, user),
    )
  }

  @Test
  fun installationUsesTheLastObservedSettingsEvenIfAnEditWasConflated() = runTest {
    val a = BuilderPolicy(setOf("a"), false, true)
    val b = a.copy(packages = setOf("b"))
    val desired = MutableStateFlow(b)
    val installed = MutableStateFlow<InstalledPolicy?>(null)
    val resume = CompletableDeferred<Unit>()
    val settings = flow {
      desired.collect {
        emit(it)
        resume.await()
      }
    }
    val requested = mutableListOf<BuilderPolicy>()
    staleBuilderPolicies(installed, settings).onEach { requested.add(it) }.launchIn(backgroundScope)
    runCurrent()
    // The settings collector sees B both before and after the install.
    desired.value = a
    installed.value = InstalledPolicy(a, emptyMap())
    runCurrent()
    desired.value = b
    resume.complete(Unit)
    runCurrent()
    assertEquals(listOf(b), requested)
  }

  @Test
  fun installedSnapshotIsCheckedEvenWhenTheDesiredRulesReturnToTheirInitialValue() = runTest {
    val a = BuilderPolicy(setOf("a"), false, true)
    val b = a.copy(packages = setOf("b"))
    fun resolved(p: BuilderPolicy) =
        InstalledPolicy(p, p.packages.associateWith { if (it == "a") 10100 else 10101 })
    val desired = MutableStateFlow(a)
    val installed = MutableStateFlow<InstalledPolicy?>(null)
    val requested = mutableListOf<BuilderPolicy>()
    staleBuilderPolicies(installed, desired).onEach { requested.add(it) }.launchIn(backgroundScope)
    runCurrent()
    desired.value = b
    runCurrent()
    assertEquals(emptyList<BuilderPolicy>(), requested)
    // Go built B, but the settings reverted to A before establishment finished.
    desired.value = a
    installed.value = resolved(b)
    runCurrent()
    assertEquals(listOf(a), requested)
    installed.value = resolved(a)
    runCurrent()
    desired.value = b
    runCurrent()
    // Rebuilding with the old rules must trigger another correction even
    // when the collector never observed the brief return to A.
    desired.value = a
    installed.value = resolved(a)
    desired.value = b
    runCurrent()
    assertEquals(listOf(a, b, b), requested)
    assertEquals(true, installed.needsBuilderRefresh(resolved(desired.value)))
    // The native loop saw A and skipped a rebuild. The collector only sees B.
    desired.value = a
    assertEquals(false, installed.needsBuilderRefresh(resolved(desired.value)))
    desired.value = b
    runCurrent()
    installed.value = null
    desired.value = a
    runCurrent()
    assertEquals(false, installed.needsBuilderRefresh(resolved(desired.value)))
    assertEquals(listOf(a, b, b, b), requested)
  }

  @Test
  fun explicitAndImplicitPackageDefaultsProduceTheSamePolicy() {
    val self = "app.waymesh.android"
    val builtIn = listOf("app.builtin")
    val include = BuilderPolicy(setOf("app.a"), true, false)
    val exclude = include.copy(include = false)
    val expectedInclude = include.copy(packages = setOf("app.a", self))
    val expectedExclude = exclude.copy(packages = setOf("app.a", "app.builtin"))
    assertEquals(expectedInclude, include.withPackageDefaults(self, builtIn))
    assertEquals(expectedInclude, expectedInclude.withPackageDefaults(self, builtIn))
    assertEquals(expectedExclude, exclude.withPackageDefaults(self, builtIn))
    assertEquals(expectedExclude, expectedExclude.withPackageDefaults(self, builtIn))
  }

  @Test
  fun emptyAllowListDoesNotRestrictTheVpnToItself() {
    val empty = BuilderPolicy(emptySet(), true, false)
    assertEquals(empty, empty.withPackageDefaults("app.waymesh.android", listOf("app.builtin")))
  }
}
