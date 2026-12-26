// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.SettingsDataSource
import com.tailscale.ipn.ui.dataSource.TailnetLockSetupDataSource
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState.NetworkLockStatus
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
class SettingsViewModelTest {
  private val source = FakeSettings()
  private lateinit var model: SettingsViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(StandardTestDispatcher())
    model = SettingsViewModel(source)
  }

  @After
  fun tearDown() {
    model.viewModelScope.cancel()
    Dispatchers.resetMain()
  }

  @Test
  fun managedLoggingOverridesTheSavedOptOutOnlyWhileManaged() = runTest {
    runCurrent()
    assertFalse(model.isClientRemoteLoggingEnabled.value)
    source.isMDMConfiguredFlow.value = true
    runCurrent()
    assertTrue(model.isClientRemoteLoggingEnabled.value)
    source.isMDMConfiguredFlow.value = false
    runCurrent()
    assertFalse(model.isClientRemoteLoggingEnabled.value)
    assertTrue(source.writes.isEmpty())
  }

  @Test
  fun staleDisableConfirmationCannotChangeManagedOrAlreadyDisabledLogging() = runTest {
    model.setClientRemoteLoggingEnabled(true)
    source.isMDMConfiguredFlow.value = true
    // The policy changed before Compose could dismiss the dialog.
    model.setClientRemoteLoggingEnabled(false)
    assertTrue(model.isClientRemoteLoggingEnabled.value)
    assertEquals(listOf(true), source.writes)

    source.isMDMConfiguredFlow.value = false
    source.savedLogging = false
    model.setClientRemoteLoggingEnabled(false)
    assertFalse(model.isClientRemoteLoggingEnabled.value)
    assertEquals(listOf(true), source.writes)
  }

  @Test
  fun confirmingDisableTwiceDoesNotTurnLoggingBackOn() = runTest {
    model.setClientRemoteLoggingEnabled(true)
    model.setClientRemoteLoggingEnabled(false)
    model.setClientRemoteLoggingEnabled(false)
    assertFalse(model.isClientRemoteLoggingEnabled.value)
    assertEquals(listOf(true, false), source.writes)
  }

  @Test
  fun returningToSettingsRefreshesLockAndLateProfileResponsesAreIgnored() = runTest {
    val states = mutableListOf<TailnetLockState?>()
    fun observe() = backgroundScope.launch { model.tailnetLockState.toList(states) }
    val first = observe()
    runCurrent()
    assertNull(states.single())
    source.requests.removeFirst()(Result.success(NetworkLockStatus(Enabled = false)))
    runCurrent()
    assertEquals(TailnetLockState.DISABLED, states.last())
    first.cancel()

    observe()
    runCurrent()
    assertNull(states.last())
    source.requests.removeFirst()(Result.success(NetworkLockStatus(Enabled = true)))
    runCurrent()
    assertEquals(TailnetLockState.ENABLED, states.last())

    source.changeProfile("a")
    runCurrent()
    val delayed = source.requests.removeFirst()
    source.changeProfile("b")
    runCurrent()
    assertNull(states.last())
    source.requests.removeFirst()(Result.failure(Exception("unavailable")))
    runCurrent()
    assertEquals(TailnetLockState.UNAVAILABLE, states.last())
    delayed(Result.success(NetworkLockStatus(Enabled = true)))
    runCurrent()
    assertEquals(TailnetLockState.UNAVAILABLE, states.last())
  }

  @Test
  fun setupCanRetryAFailureAndDisplayDisabledStatusWithoutKeys() = runTest {
    val setup = TailnetLockSetupViewModel(source)
    fun load(result: Result<NetworkLockStatus>) {
      launch { setup.load() }
      runCurrent()
      assertEquals(TailnetLockSetupState.Loading, setup.uiState.value)
      source.requests.removeFirst()(result)
      runCurrent()
    }
    try {
      val status = NetworkLockStatus(Enabled = true, NodeKey = "nodekey:ab", PublicKey = "nlpub:cd")
      load(Result.success(status))
      val enabled = setup.uiState.value as TailnetLockSetupState.Loaded
      assertEquals("nodekey:ab", enabled.nodeKey)
      assertEquals("tlpub:cd", enabled.tailnetLockTlPubKey)
      val pending = launch { setup.load() }
      runCurrent()
      val delayed = source.requests.removeFirst()
      pending.cancelAndJoin()
      load(Result.failure(Exception("unavailable")))
      delayed(Result.success(status))
      runCurrent()
      assertEquals(TailnetLockSetupState.Failed, setup.uiState.value)
      load(Result.success(NetworkLockStatus()))
      assertEquals(TailnetLockSetupState.Failed, setup.uiState.value)
      load(Result.success(NetworkLockStatus(Enabled = false)))
      val disabled = setup.uiState.value as TailnetLockSetupState.Loaded
      assertEquals(3, disabled.statusItems.size)
      assertEquals(R.string.tailnet_lock_disabled, disabled.statusItems.first().title)
      assertNull(disabled.nodeKey)
      assertNull(disabled.tailnetLockTlPubKey)
    } finally {
      setup.viewModelScope.cancel()
    }
  }

  private class FakeSettings : SettingsDataSource, TailnetLockSetupDataSource {
    override val netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
    override val prefs = MutableStateFlow<Ipn.Prefs?>(null)
    override val isMDMConfiguredFlow = MutableStateFlow(false)
    var savedLogging = false
    val writes = mutableListOf<Boolean>()
    val requests = ArrayDeque<(Result<NetworkLockStatus>) -> Unit>()

    override fun isClientLoggingEnabled() = isMDMConfiguredFlow.value || savedLogging

    override fun setClientLoggingEnabled(enabled: Boolean) {
      writes.add(enabled)
      savedLogging = enabled
    }

    override fun tailnetLockStatus(
        scope: CoroutineScope,
        callback: (Result<NetworkLockStatus>) -> Unit,
    ) {
      requests.addLast(callback)
    }

    override fun loadStatus(scope: CoroutineScope, callback: (Result<NetworkLockStatus>) -> Unit) =
        tailnetLockStatus(scope, callback)

    fun changeProfile(id: String) {
      netmap.value =
          Netmap.NetworkMap(
              SelfNode = Tailcfg.Node(StableID = id),
              Domain = "example.com",
              UserProfiles = emptyMap(),
              TKAEnabled = false,
          )
    }
  }
}
