// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.Notification
import android.app.Service
import android.content.Intent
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
import org.junit.Test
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
    val callbacks = mutableListOf<(Result<Unit>) -> Unit>()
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
    callbacks.first()(Result.success(Unit))
    runCurrent()
    assertEquals(listOf(true, false), requested)
    callbacks.last()(Result.success(Unit))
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
            else -> done(Result.success(Unit))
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
    val callbacks = mutableListOf<(Result<Unit>) -> Unit>()
    val writer = RunningPreferenceWriter(backgroundScope, {}) { _, done -> callbacks.add(done) }
    val first = writer.submit(true)
    runCurrent()
    val superseded = writer.submit(false)
    val last = writer.submit(true)
    runCurrent()
    assertEquals(false, first.isCompleted)
    assertEquals(true, superseded.isCompleted)
    callbacks.first()(Result.success(Unit))
    runCurrent()
    assertEquals(true, first.isCompleted)
    assertEquals(false, last.isCompleted)
    advanceTimeBy(35_001)
    assertEquals(true, last.isCompleted)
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
    installed.value = InstalledPolicy(a)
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
    installed.value = InstalledPolicy(b)
    runCurrent()
    assertEquals(listOf(a), requested)
    installed.value = InstalledPolicy(a)
    runCurrent()
    desired.value = b
    runCurrent()
    // Rebuilding with the old rules must trigger another correction even
    // when the collector never observed the brief return to A.
    desired.value = a
    installed.value = InstalledPolicy(a)
    desired.value = b
    runCurrent()
    assertEquals(listOf(a, b, b), requested)
    assertEquals(true, installed.needsBuilderRefresh(desired.value))
    // The native loop saw A and skipped a rebuild. The collector only sees B.
    desired.value = a
    assertEquals(false, installed.needsBuilderRefresh(desired.value))
    desired.value = b
    runCurrent()
    installed.value = null
    desired.value = a
    runCurrent()
    assertEquals(false, installed.needsBuilderRefresh(desired.value))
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
