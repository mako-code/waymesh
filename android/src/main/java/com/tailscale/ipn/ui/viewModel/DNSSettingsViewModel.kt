// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.nextDnsStatus
import com.tailscale.ipn.ui.dataSource.DNSSettingsDataSource
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.off
import com.tailscale.ipn.ui.theme.success
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

class DNSSettingsViewModelFactory(
    private val dataSource: DNSSettingsDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(DNSSettingsViewModel::class.java)) {
      return DNSSettingsViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

data class DNSSettingsUiState(
    val enablementState: DNSEnablementState = DNSEnablementState.NOT_RUNNING,
    val dnsConfig: Tailcfg.DNSConfig? = null,
    val useCorpDNS: Boolean = false,
    val mdmHiddenFromUser: Boolean = false,
    val showNextDns: Boolean = false,
    val privateDns: Boolean = false,
    val exitNode: Boolean = false,
) {
  internal fun nextDnsStatus(profile: String?) =
      nextDnsStatus(
          profile = profile,
          running = enablementState != DNSEnablementState.NOT_RUNNING,
          privateDns = privateDns,
          tailscaleDns = useCorpDNS,
          exitNode = exitNode,
          // A successful lookup may omit Resolvers when there are none. A missing config
          // means we don't know yet whether the tailnet overrides the profile.
          tailnetServers =
              if (enablementState == DNSEnablementState.ENABLED && dnsConfig != null)
                  !dnsConfig.Resolvers.isNullOrEmpty()
              else null,
      )
}

class DNSSettingsViewModel(
    private val dataSource: DNSSettingsDataSource,
) : ViewModel() {
  private val TAG = "DNSSettingsViewModel"

  // Keep the last list for the same node, but don't treat it as confirmation after a failed read.
  private data class DnsLookup(
      val nodeID: StableNodeID,
      val config: Tailcfg.DNSConfig,
      val current: Boolean = true,
  )

  private var lastLookup: DnsLookup? = null
  private var fetchFailed = false
  private val retries = MutableStateFlow(0)

  @OptIn(ExperimentalCoroutinesApi::class)
  private val dnsConfig: StateFlow<DnsLookup?> =
      combine(dataSource.state, dataSource.selfNodeUpdate, retries) { state, update, _ ->
            state to update
          }
          .flatMapLatest { (state, update) ->
            val nodeID = update?.stableID
            flow {
              if (state != Ipn.State.Running || nodeID.isNullOrEmpty()) {
                lastLookup = null
                emit(null)
                return@flow
              }
              if (nodeID != lastLookup?.nodeID) {
                lastLookup = null
                emit(null)
              }
              fetchFailed = false
              lastLookup =
                  fetchDNSConfig()
                      .fold(
                          onSuccess = { DnsLookup(nodeID, it) },
                          onFailure = {
                            fetchFailed = true
                            TSLog.w(TAG, "Failed to fetch DNS configuration: $it")
                            lastLookup?.copy(current = false)
                          },
                      )
              emit(lastLookup)
            }
          }
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

  // Settings keeps this model alive, so reopening the page alone does not fetch again.
  fun retryFailedFetch() {
    if (!fetchFailed) return
    fetchFailed = false
    retries.value++
  }

  private suspend fun fetchDNSConfig(): Result<Tailcfg.DNSConfig> = awaitSingleCallback {
    dataSource.dnsConfig(viewModelScope, it)
  }

  private val privateDns = com.tailscale.ipn.NetworkChangeCallback.namedPrivateDns

  val uiState: StateFlow<DNSSettingsUiState> =
      combine(
              combine(dataSource.prefs, privateDns) { prefs, named -> prefs to named },
              dnsConfig,
              combine(dataSource.dnsSettingsPolicy, MDMSettings.isMDMConfiguredFlow) {
                  policy,
                  managed ->
                policy.value.hiddenFromUser to managed
              },
              combine(dataSource.state, dataSource.vpnActive) { state, active ->
                state == Ipn.State.Running && active
              },
              dataSource.dnsWarning,
          ) { (prefs, named), config, (hidden, managed), connected, warning ->
            displayState(prefs, config, hidden, connected, warning, named, managed)
          }
          .stateIn(
              viewModelScope,
              SharingStarted.WhileSubscribed(5_000),
              // Don't flash "Not running" while the first config is loading.
              displayState(
                  dataSource.prefs.value,
                  null,
                  dataSource.dnsSettingsPolicy.value.value.hiddenFromUser,
                  dataSource.state.value == Ipn.State.Running && dataSource.vpnActive.value,
                  false,
              ),
          )

  private fun displayState(
      prefs: Ipn.Prefs?,
      lookup: DnsLookup?,
      hidden: Boolean,
      connected: Boolean,
      warning: Boolean,
      named: Boolean = privateDns.value,
      managed: Boolean = MDMSettings.isMDMConfigured,
  ) =
      DNSSettingsUiState(
          enablementState =
              when {
                !connected -> DNSEnablementState.NOT_RUNNING
                named && prefs != null && prefs.activeExitNodeID == null && !managed ->
                    DNSEnablementState.PRIVATE
                prefs?.CorpDNS == false -> DNSEnablementState.DISABLED
                warning -> DNSEnablementState.DEGRADED
                prefs == null || lookup?.current != true -> DNSEnablementState.UNKNOWN
                else -> DNSEnablementState.ENABLED
              },
          dnsConfig = lookup?.config?.takeIf { connected },
          useCorpDNS = prefs?.CorpDNS == true,
          mdmHiddenFromUser = hidden,
          showNextDns = !hidden && !managed,
          privateDns = named,
          exitNode = prefs?.activeExitNodeID != null,
      )

  suspend fun setCorpDNS(enabled: Boolean): Result<Ipn.Prefs> {
    if (dataSource.prefs.value == null || dataSource.dnsSettingsPolicy.value.value.hiddenFromUser)
        return Result.failure(IllegalStateException("DNS settings unavailable"))
    val prefsOut = Ipn.MaskedPrefs().apply { CorpDNS = enabled }
    return awaitSingleCallback<Ipn.Prefs> { dataSource.editPrefs(viewModelScope, prefsOut, it) }
        .mapCatching {
          check(it.CorpDNS == enabled) { "DNS setting was not applied" }
          it
        }
  }
}

enum class DNSEnablementState(
    @param:StringRes val title: Int,
    @param:StringRes val caption: Int,
    val symbolDrawable: Int,
    val tint: @Composable () -> Color,
) {
  PRIVATE(
      R.string.private_dns_title,
      R.string.private_dns_detail,
      R.drawable.wm_shield,
      { MaterialTheme.colorScheme.primary },
  ),
  DEGRADED(
      R.string.wm_dns_warning,
      R.string.wm_dns_check,
      R.drawable.xmark_circle,
      { MaterialTheme.colorScheme.error },
  ),
  UNKNOWN(
      R.string.wm_dns_unknown,
      R.string.wm_dns_check,
      R.drawable.xmark_circle,
      { MaterialTheme.colorScheme.onSurfaceVariant },
  ),
  NOT_RUNNING(
      R.string.not_running,
      R.string.tailscale_is_not_running_this_device_is_using_the_system_dns_resolver,
      R.drawable.xmark_circle,
      { MaterialTheme.colorScheme.off },
  ),
  ENABLED(
      R.string.using_tailscale_dns,
      R.string.this_device_is_using_tailscale_to_resolve_dns_names,
      R.drawable.check_circle,
      { MaterialTheme.colorScheme.success },
  ),
  DISABLED(
      R.string.not_using_tailscale_dns,
      R.string.this_device_is_using_the_system_dns_resolver,
      R.drawable.xmark_circle,
      { MaterialTheme.colorScheme.error },
  ),
}
