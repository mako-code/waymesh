// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.content.Context
import android.os.Bundle
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.NetworkChangeCallback
import com.tailscale.ipn.NextDns
import com.tailscale.ipn.NextDnsStatus
import com.tailscale.ipn.mdm.AlwaysNeverUserDecides
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.SettingState
import com.tailscale.ipn.mdm.withTestPolicies
import com.tailscale.ipn.ui.dataSource.DNSSettingsDataSource
import com.tailscale.ipn.ui.model.DnsType
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.SelfNodeUpdate
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class DNSSettingsViewModelTest {
  private lateinit var originalWrapper: TSLog.LibtailscaleWrapper

  @Before
  fun setUp() {
    originalWrapper = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock(TSLog.LibtailscaleWrapper::class.java)
  }

  @After
  fun tearDown() {
    TSLog.libtailscaleWrapper = originalWrapper
    Dispatchers.resetMain()
  }

  private inline fun TestScope.withSettings(
      initialConfig: Tailcfg.DNSConfig? = null,
      test: (FakeDNSSettingsDataSource, DNSSettingsViewModel) -> Unit,
  ) {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = FakeDNSSettingsDataSource()
    val vm = DNSSettingsViewModel(source)
    try {
      backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
      runCurrent()
      if (initialConfig != null) {
        source.requests.removeFirst()(Result.success(initialConfig))
        runCurrent()
        assertEquals(initialConfig, vm.uiState.value.dnsConfig)
      }
      test(source, vm)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun openingScreenFetchesOnce() = runTest {
    withSettings { source, _ -> assertEquals(1, source.requests.size) }
  }

  @Test
  fun profileSwitchIgnoresPreviousProfileResponse() = runTest {
    val configA = Tailcfg.DNSConfig(Domains = listOf("a.example"))
    withSettings(configA) { source, vm ->
      source.publishSelfNodeUpdate("A")
      runCurrent()
      val delayedResponseA = source.requests.removeFirst()

      source.publishSelfNodeUpdate("B")
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      delayedResponseA(Result.success(configA))
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      val configB = Tailcfg.DNSConfig(Domains = listOf("b.example"))
      source.requests.removeFirst()(Result.success(configB))
      runCurrent()
      assertEquals(configB, vm.uiState.value.dnsConfig)
    }
  }

  @Test
  fun backendStopClearsConfigAndIgnoresPendingResponse() = runTest {
    val config = Tailcfg.DNSConfig(Domains = listOf("a.example"))
    withSettings(config) { source, vm ->
      source.publishSelfNodeUpdate("A")
      runCurrent()
      val delayedResponse = source.requests.removeFirst()

      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      delayedResponse(Result.success(config))
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      source.publishSelfNodeUpdate("A")
      runCurrent()
      assertEquals(0, source.requests.size)
    }
  }

  @Test
  fun selfChangeRefreshesConfigForSameNode() = runTest {
    withSettings(Tailcfg.DNSConfig(Domains = listOf("initial.example"))) { source, vm ->
      for (revision in 1L..2L) {
        source.publishSelfNodeUpdate("A")
        runCurrent()
        val updated = Tailcfg.DNSConfig(Domains = listOf("update-$revision.example"))
        source.requests.removeFirst()(Result.success(updated))
        runCurrent()
        assertEquals(updated, vm.uiState.value.dnsConfig)
      }
    }
  }

  @Test
  fun missingSelfNodeClearsConfigAndIgnoresPendingResponse() = runTest {
    val config = Tailcfg.DNSConfig(Domains = listOf("a.example"))
    withSettings(config) { source, vm ->
      source.publishSelfNodeUpdate("A")
      runCurrent()
      val delayedResponse = source.requests.removeFirst()

      source.publishSelfNodeUpdate(null)
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      delayedResponse(Result.success(config))
      runCurrent()
      assertNull(vm.uiState.value.dnsConfig)

      source.publishSelfNodeUpdate(null)
      runCurrent()
      assertEquals(0, source.requests.size)
    }
  }

  @Test
  fun failedRefreshKeepsPreviousConfig() = runTest {
    val config = Tailcfg.DNSConfig(Domains = listOf("a.example"))
    withSettings(config) { source, vm ->
      source.publishSelfNodeUpdate("A")
      runCurrent()
      source.requests.removeFirst()(Result.failure(Exception("503 no netmap")))
      runCurrent()
      assertEquals(config, vm.uiState.value.dnsConfig)
    }
  }

  @Test
  fun failedSameNodeRefreshCannotConfirmAnOldEmptyResolverList() = runTest {
    val cached = Tailcfg.DNSConfig(Resolvers = emptyList(), Domains = listOf("cached.example"))
    withSettings(cached) { source, vm ->
      fun status() = vm.uiState.value.nextDnsStatus("00a1b2")
      assertEquals(NextDnsStatus.ON, status())
      source.publishSelfNodeUpdate("A")
      runCurrent()
      source.requests.removeFirst()(Result.failure(Exception("503 no netmap")))
      runCurrent()
      assertEquals(cached, vm.uiState.value.dnsConfig)
      assertEquals(DNSEnablementState.UNKNOWN, vm.uiState.value.enablementState)
      assertEquals(NextDnsStatus.UNKNOWN, status())

      vm.retryFailedFetch()
      runCurrent()
      assertEquals(NextDnsStatus.UNKNOWN, status())
      source.requests.removeFirst()(Result.success(cached))
      runCurrent()
      assertEquals(NextDnsStatus.ON, status())
    }
  }

  @Test
  fun nextDnsWaitsForARealConfigurationAfterAnInitialLookupFailure() = runTest {
    withSettings { source, vm ->
      fun status() = vm.uiState.value.nextDnsStatus("00a1b2")
      assertEquals(NextDnsStatus.UNKNOWN, status())
      source.requests.removeFirst()(Result.failure(Exception("503 no netmap")))
      runCurrent()
      assertEquals(DNSEnablementState.UNKNOWN, vm.uiState.value.enablementState)
      assertEquals(NextDnsStatus.UNKNOWN, status())

      vm.retryFailedFetch()
      runCurrent()
      source.requests.removeFirst()(Result.success(Tailcfg.DNSConfig()))
      runCurrent()
      assertEquals(NextDnsStatus.ON, status())
      source.dnsWarning.value = true
      runCurrent()
      assertEquals(NextDnsStatus.UNKNOWN, status())
      source.dnsWarning.value = false

      source.publishSelfNodeUpdate("B")
      runCurrent()
      assertEquals(NextDnsStatus.UNKNOWN, status())
      source.requests.removeFirst()(Result.success(Tailcfg.DNSConfig(Resolvers = emptyList())))
      runCurrent()
      assertEquals(NextDnsStatus.ON, status())

      source.publishSelfNodeUpdate("B")
      runCurrent()
      val servers = listOf(DnsType.Resolver(Addr = "192.0.2.1"))
      source.requests.removeFirst()(Result.success(Tailcfg.DNSConfig(Resolvers = servers)))
      runCurrent()
      assertEquals(NextDnsStatus.TAILNET, status())
    }
  }

  @Test
  fun reopeningAfterAFailedLookupFetchesAgainOnce() = runTest {
    withSettings { source, vm ->
      // Opening the page while the first request is pending must not repeat it.
      vm.retryFailedFetch()
      runCurrent()
      source.requests.removeFirst()(Result.failure(Exception("503 no netmap")))
      runCurrent()
      assertEquals(0, source.requests.size)
      assertEquals(DNSEnablementState.UNKNOWN, vm.uiState.value.enablementState)

      vm.retryFailedFetch()
      runCurrent()
      source.requests.removeFirst()(Result.success(Tailcfg.DNSConfig()))
      runCurrent()
      assertEquals(DNSEnablementState.ENABLED, vm.uiState.value.enablementState)

      vm.retryFailedFetch()
      runCurrent()
      assertEquals(0, source.requests.size)
    }
  }

  @Test
  fun enrollmentAloneHidesNextDnsAndBlocksStaleEditorActions() = runTest {
    val managed = mock(Bundle::class.java)
    whenever(managed.containsKey("ManagedByCaption")).thenReturn(true)
    whenever(managed.getString("ManagedByCaption")).thenReturn("Example")
    val previousPrivateDns = NetworkChangeCallback.namedPrivateDns.value
    val previousProfile = NextDns.profile.value
    withTestPolicies { policyPrefs ->
      try {
        MDMSettings.loadFrom(policyPrefs, null)
        NetworkChangeCallback.namedPrivateDns.value = false
        NextDns.profile.value = "123456"
        withSettings(Tailcfg.DNSConfig()) { source, vm ->
          assertTrue(vm.uiState.value.showNextDns)
          MDMSettings.loadFrom(policyPrefs, managed)
          // The confirmation may arrive before Compose has dismissed the old editor.
          val context = mock(Context::class.java)
          NextDns.set(context, "abcdef")
          NextDns.set(context, null)
          verifyNoInteractions(context)
          assertEquals("123456", NextDns.profile.value)
          runCurrent()
          assertFalse(vm.uiState.value.showNextDns)
          assertFalse(vm.uiState.value.mdmHiddenFromUser)
          assertEquals(DNSEnablementState.ENABLED, vm.uiState.value.enablementState)
          NetworkChangeCallback.namedPrivateDns.value = true
          runCurrent()
          assertEquals(DNSEnablementState.ENABLED, vm.uiState.value.enablementState)
          MDMSettings.loadFrom(policyPrefs, null)
          runCurrent()
          assertEquals(DNSEnablementState.PRIVATE, vm.uiState.value.enablementState)
          assertTrue(vm.uiState.value.showNextDns)
          assertTrue(source.requests.isEmpty())
        }
      } finally {
        NextDns.profile.value = previousProfile
        NetworkChangeCallback.namedPrivateDns.value = previousPrivateDns
      }
    }
  }

  @Test
  fun dnsChangeChecksTheReturnedValueEvenWhenPolicyChangesDuringTheWrite() = runTest {
    withSettings(Tailcfg.DNSConfig()) { source, vm ->
      for (enabled in listOf(true, false)) {
        source.prefs.value = Ipn.Prefs(CorpDNS = !enabled)
        val pending = async { vm.setCorpDNS(enabled) }
        runCurrent()
        val (mask, callback) = source.edits.removeFirst()
        assertEquals(Ipn.MaskedPrefs(CorpDNSSet = true), mask)
        assertEquals(enabled, mask.CorpDNS)
        source.dnsSettingsPolicy.value =
            SettingState(
                if (enabled) AlwaysNeverUserDecides.Never else AlwaysNeverUserDecides.Always,
                true,
            )
        callback(Result.success(Ipn.Prefs(CorpDNS = !enabled)))
        assertTrue(pending.await().isFailure)
        runCurrent()
        assertEquals(!enabled, vm.uiState.value.useCorpDNS)
        assertTrue(vm.setCorpDNS(enabled).isFailure)
        assertTrue(source.edits.isEmpty())

        source.dnsSettingsPolicy.value = SettingState(AlwaysNeverUserDecides.UserDecides, false)
        val retry = async { vm.setCorpDNS(enabled) }
        runCurrent()
        val applied = Ipn.Prefs(CorpDNS = enabled)
        source.edits.removeFirst().second(Result.success(applied))
        assertSame(applied, retry.await().getOrThrow())
      }
    }
  }

  @Test
  fun preferenceDoesNotImplyWorkingDns() = runTest {
    withSettings(Tailcfg.DNSConfig()) { source, vm ->
      assertEquals(DNSEnablementState.ENABLED, vm.uiState.value.enablementState)
      source.dnsWarning.value = true
      runCurrent()
      assertEquals(DNSEnablementState.DEGRADED, vm.uiState.value.enablementState)
      source.vpnActive.value = false
      runCurrent()
      assertEquals(DNSEnablementState.NOT_RUNNING, vm.uiState.value.enablementState)
      assertEquals(true, vm.uiState.value.useCorpDNS)
      source.state.value = Ipn.State.NeedsLogin
      source.vpnActive.value = true
      runCurrent()
      assertEquals(DNSEnablementState.NOT_RUNNING, vm.uiState.value.enablementState)
    }
  }

  @Test
  fun firstFrameUsesExistingConnectionBeforeDnsQuery() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = FakeDNSSettingsDataSource()
    fun checkInitial(expected: DNSEnablementState) {
      val model = DNSSettingsViewModel(source)
      try {
        assertEquals(expected, model.uiState.value.enablementState)
        assertEquals(source.prefs.value?.CorpDNS == true, model.uiState.value.useCorpDNS)
        assertEquals(0, source.requests.size)
      } finally {
        model.viewModelScope.cancel()
      }
    }
    checkInitial(DNSEnablementState.UNKNOWN)
    source.prefs.value = Ipn.Prefs(CorpDNS = false)
    checkInitial(DNSEnablementState.DISABLED)
    source.vpnActive.value = false
    checkInitial(DNSEnablementState.NOT_RUNNING)
  }

  private class FakeDNSSettingsDataSource : DNSSettingsDataSource {
    override val vpnActive = MutableStateFlow(true)
    override val dnsWarning = MutableStateFlow(false)
    override val state = MutableStateFlow(Ipn.State.Running)
    override val prefs = MutableStateFlow<Ipn.Prefs?>(Ipn.Prefs(CorpDNS = true))
    override val dnsSettingsPolicy =
        MutableStateFlow(SettingState(value = AlwaysNeverUserDecides.UserDecides, isSet = false))
    // seeded like prod, InitialStatus has already arrived by the time the screen opens
    override val selfNodeUpdate =
        MutableStateFlow<SelfNodeUpdate?>(SelfNodeUpdate(revision = 1, stableID = "A"))

    val requests = ArrayDeque<(Result<Tailcfg.DNSConfig>) -> Unit>()
    val edits = ArrayDeque<Pair<Ipn.MaskedPrefs, (Result<Ipn.Prefs>) -> Unit>>()

    override fun dnsConfig(
        scope: CoroutineScope,
        callback: (Result<Tailcfg.DNSConfig>) -> Unit,
    ) {
      requests.addLast(callback)
    }

    override fun editPrefs(
        scope: CoroutineScope,
        prefs: Ipn.MaskedPrefs,
        callback: (Result<Ipn.Prefs>) -> Unit,
    ) {
      edits.addLast(prefs to callback)
    }

    fun publishSelfNodeUpdate(stableID: String?) {
      selfNodeUpdate.value =
          SelfNodeUpdate(
              revision = (selfNodeUpdate.value?.revision ?: 0L) + 1,
              stableID = stableID,
          )
    }
  }
}
