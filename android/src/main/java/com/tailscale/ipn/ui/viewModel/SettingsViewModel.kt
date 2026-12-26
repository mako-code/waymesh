// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.SettingsDataSource
import com.tailscale.ipn.ui.model.IpnState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

enum class TailnetLockState(@param:StringRes val title: Int) {
  ENABLED(R.string.enabled),
  DISABLED(R.string.disabled),
  UNAVAILABLE(R.string.tailnet_lock_unavailable),
}

data class SettingsNav(
    val controls: () -> Unit,
    val places: () -> Unit,
    val appearance: () -> Unit,
    val notifications: () -> Unit,
    val health: () -> Unit,
    val transfer: () -> Unit,
    val exits: () -> Unit,
    val onNavigateToBugReport: () -> Unit,
    val onNavigateToAbout: () -> Unit,
    val updates: () -> Unit,
    val onNavigateToDNSSettings: () -> Unit,
    val onNavigateToSplitTunneling: () -> Unit,
    val onNavigateToTailnetLock: () -> Unit,
    val onNavigateToSubnetRouting: () -> Unit,
    val onNavigateToMDMSettings: () -> Unit,
    val onNavigateToManagedBy: () -> Unit,
    val onNavigateToUserSwitcher: () -> Unit,
    val onNavigateToPermissions: () -> Unit,
    val onNavigateBackHome: () -> Unit,
)

class SettingsViewModelFactory(
    private val dataSource: SettingsDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
      return SettingsViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class SettingsViewModel(
    private val dataSource: SettingsDataSource,
) : ViewModel() {
  val isAdmin: StateFlow<Boolean> =
      dataSource.netmap
          .map { it?.SelfNode?.isAdmin ?: false }
          .stateIn(
              viewModelScope,
              SharingStarted.WhileSubscribed(5_000),
              dataSource.netmap.value?.SelfNode?.isAdmin == true,
          )

  // Collect afresh on each resume. A profile switch cancels the previous lookup.
  @OptIn(ExperimentalCoroutinesApi::class)
  val tailnetLockState: Flow<TailnetLockState?> =
      dataSource.netmap
          .map { it?.SelfNode?.StableID }
          .distinctUntilChanged()
          .transformLatest {
            emit(null)
            val result =
                awaitSingleCallback<IpnState.NetworkLockStatus> {
                  dataSource.tailnetLockStatus(viewModelScope, it)
                }
            emit(
                when (result.getOrNull()?.Enabled) {
                  true -> TailnetLockState.ENABLED
                  false -> TailnetLockState.DISABLED
                  null -> TailnetLockState.UNAVAILABLE
                },
            )
          }

  val isMDMConfiguredFlow = dataSource.isMDMConfiguredFlow
  private val _isClientRemoteLoggingEnabled = MutableStateFlow(dataSource.isClientLoggingEnabled())
  val isClientRemoteLoggingEnabled: StateFlow<Boolean> = _isClientRemoteLoggingEnabled.asStateFlow()

  init {
    viewModelScope.launch {
      isMDMConfiguredFlow.collect {
        _isClientRemoteLoggingEnabled.value = dataSource.isClientLoggingEnabled()
      }
    }
  }

  fun setClientRemoteLoggingEnabled(enabled: Boolean) {
    if (!isMDMConfiguredFlow.value && dataSource.isClientLoggingEnabled() != enabled) {
      dataSource.setClientLoggingEnabled(enabled)
    }
    _isClientRemoteLoggingEnabled.value = dataSource.isClientLoggingEnabled()
  }
}
