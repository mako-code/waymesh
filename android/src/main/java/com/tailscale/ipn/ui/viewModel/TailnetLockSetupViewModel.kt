// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.TailnetLockSetupDataSource
import com.tailscale.ipn.ui.model.IpnState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class TailnetLockSetupViewModelFactory(
    private val dataSource: TailnetLockSetupDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(TailnetLockSetupViewModel::class.java)) {
      return TailnetLockSetupViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

data class StatusItem(@param:StringRes val title: Int, @param:DrawableRes val icon: Int)

sealed interface TailnetLockSetupState {
  data object Loading : TailnetLockSetupState

  data object Failed : TailnetLockSetupState

  data class Loaded(
      val statusItems: List<StatusItem>,
      val nodeKey: String?,
      val tailnetLockTlPubKey: String?,
  ) : TailnetLockSetupState
}

class TailnetLockSetupViewModel(
    private val dataSource: TailnetLockSetupDataSource,
) : ViewModel() {

  private val _uiState = MutableStateFlow<TailnetLockSetupState>(TailnetLockSetupState.Loading)
  val uiState: StateFlow<TailnetLockSetupState> = _uiState.asStateFlow()

  suspend fun load() {
    _uiState.value = TailnetLockSetupState.Loading
    val result =
        awaitSingleCallback<IpnState.NetworkLockStatus> {
          dataSource.tailnetLockStatus(viewModelScope, it)
        }
    val status = result.getOrNull()
    _uiState.value =
        if (status?.Enabled == null) TailnetLockSetupState.Failed
        else
            TailnetLockSetupState.Loaded(
                statusItems = generateStatusItems(status),
                nodeKey = displayLockKey(status.NodeKey),
                tailnetLockTlPubKey = displayLockKey(status.PublicKey),
            )
  }

  private fun generateStatusItems(status: IpnState.NetworkLockStatus): List<StatusItem> =
      buildList {
        val enabled = status.Enabled == true
        add(
            StatusItem(
                title =
                    if (enabled) R.string.tailnet_lock_enabled else R.string.tailnet_lock_disabled,
                icon = if (enabled) R.drawable.check_circle else R.drawable.xmark_circle,
            ),
        )

        val signed = status.NodeKeySigned == true
        add(
            StatusItem(
                title =
                    if (signed) R.string.this_node_has_been_signed
                    else R.string.this_node_has_not_been_signed,
                icon = if (signed) R.drawable.check_circle else R.drawable.xmark_circle,
            ),
        )

        val trusted = status.IsPublicKeyTrusted()
        add(
            StatusItem(
                title =
                    if (trusted) R.string.this_node_is_trusted
                    else R.string.this_node_is_not_trusted,
                icon = if (trusted) R.drawable.check_circle else R.drawable.xmark_circle,
            ),
        )
      }
}

internal fun displayLockKey(raw: String?): String? {
  val key = raw?.trim() ?: return null
  val value = key.substringAfter(':')
  if (value.isBlank() || value.all { it == '0' }) return null
  return if (key.startsWith("nlpub:")) "tlpub:$value" else key
}
