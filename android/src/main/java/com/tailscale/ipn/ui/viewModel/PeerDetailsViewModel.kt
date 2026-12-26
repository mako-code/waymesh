// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.PeerDetailsDataSource
import com.tailscale.ipn.ui.model.Favorites
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.ComposableStringFormatter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PeerSettingInfo(val titleRes: Int, val value: ComposableStringFormatter)

// Resolve both sides from one map so a profile change never draws the
// previous peer with the new account's actions, even for one frame.
internal data class PeerSelection(
    val node: Tailcfg.Node,
    val isSelf: Boolean,
    val sameOwner: Boolean,
) {
  // The last map can still report this device online after the VPN stops.
  fun connected(state: Ipn.State, vpnActive: Boolean): Boolean =
      if (isSelf) state == Ipn.State.Running && vpnActive else node.Online == true
}

internal fun Netmap.NetworkMap?.selectionFor(id: StableNodeID): PeerSelection? {
  val peer = this?.getPeer(id) ?: return null
  return PeerSelection(peer, SelfNode.StableID == peer.StableID, SelfNode.User == peer.User)
}

class PeerDetailsViewModelFactory(
    private val nodeId: StableNodeID,
    private val pingViewModel: PingViewModel,
    private val dataSource: PeerDetailsDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(PeerDetailsViewModel::class.java)) {
      return PeerDetailsViewModel(nodeId, pingViewModel, dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class PeerDetailsViewModel(
    val nodeId: StableNodeID,
    val pingViewModel: PingViewModel,
    private val dataSource: PeerDetailsDataSource,
) : ViewModel() {
  private val _selection = MutableStateFlow<PeerSelection?>(null)
  internal val selection = _selection.asStateFlow()
  private val _hasMap = MutableStateFlow(false)
  // Tells a device that is gone from one whose network map has not arrived.
  val hasMap: StateFlow<Boolean> = _hasMap.asStateFlow()
  private val _isPinging = MutableStateFlow(false)
  val isPinging: StateFlow<Boolean> = _isPinging.asStateFlow()

  val favorites: StateFlow<Favorites?> = dataSource.favorites
  val isWritingFavorites: StateFlow<Boolean> = dataSource.isWritingFavorites

  init {
    // Resolve the initial StateFlow snapshot before the first composition
    // without scanning the same peer table again in an initializer.
    viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
      dataSource.netmap.collect { netmap ->
        val next = netmap.selectionFor(nodeId)
        val current = _selection.value
        if (_isPinging.value && (next == null || next.node.Key != current?.node?.Key))
            onPingDismissal()
        // Details show LastSeen, unlike list rows. Transport paths still
        // only matter to ping, which resolves the node on demand.
        if (
            next?.sameOwner != current?.sameOwner ||
                next?.isSelf != current?.isSelf ||
                next?.node?.LastSeen != current?.node?.LastSeen ||
                !current?.node.sameDeviceRow(next?.node)
        ) {
          _selection.value = next
        }
        _hasMap.value = netmap != null
      }
    }
  }

  fun startPing() {
    val current = dataSource.netmap.value?.getPeer(nodeId) ?: return
    if (_isPinging.value) return
    pingViewModel.startPing(current)
    _isPinging.value = true
  }

  fun onPingDismissal() {
    _isPinging.value = false
    pingViewModel.handleDismissal()
  }

  fun togglePin() {
    dataSource.netmap.value?.getPeer(nodeId)?.let { dataSource.toggleFavorite(it.StableID) }
  }
}
