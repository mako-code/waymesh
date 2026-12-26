// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.ExitNodePickerDataSource
import com.tailscale.ipn.ui.model.ExitNode
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.util.AdvertisedRoutesHelper
import com.tailscale.ipn.ui.view.canOpenAdminConsole
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.suspendCancellableCoroutine

data class ExitNodePickerNav(
    val onNavigateBackHome: () -> Unit,
    val onNavigateBackToExitNodes: () -> Unit,
    val onNavigateToMullvad: () -> Unit,
    val onNavigateToMullvadInfo: () -> Unit,
    val onNavigateBackToMullvad: () -> Unit,
    val onNavigateToMullvadCountry: (String) -> Unit,
    val onNavigateToRunAsExitNode: () -> Unit,
)

class ExitNodePickerViewModelFactory(private val dataSource: ExitNodePickerDataSource) :
    ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(ExitNodePickerViewModel::class.java)) {
      return ExitNodePickerViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

data class ExitNodeChoices(
    val loaded: Boolean = false,
    val tailnetNodes: List<ExitNode> = emptyList(),
    val mullvadNodesByCountryCode: Map<String, List<ExitNode>> = emptyMap(),
    val mullvadBestByCountry: Map<String, ExitNode> = emptyMap(),
    val mullvadCount: Int = 0,
    val anyActive: Boolean = false,
    // The active node left the network or is no longer an exit node. Traffic stays blocked.
    val activeUnavailable: Boolean = false,
    // The engine picks the node and has not found one yet. Traffic stays blocked.
    val waiting: Boolean = false,
    val showMullvadInfo: Boolean = false,
)

class ExitNodePickerViewModel(private val dataSource: ExitNodePickerDataSource) : ViewModel() {
  // Start from the current map, so the first frame never claims that no exit node is in use.
  val choices: StateFlow<ExitNodeChoices> =
      combine(dataSource.netmap.deviceListUpdates(), dataSource.prefs, ::exitNodeChoices)
          .flowOn(Dispatchers.Default)
          .stateIn(
              viewModelScope,
              SharingStarted.WhileSubscribed(5_000),
              exitNodeChoices(dataSource.netmap.value, dataSource.prefs.value),
          )

  val isRunningExitNode: StateFlow<Boolean> =
      dataSource.prefs
          .map { it.isRunningExitNode() }
          .stateIn(
              viewModelScope,
              SharingStarted.WhileSubscribed(5_000),
              dataSource.prefs.value.isRunningExitNode(),
          )

  private fun Ipn.Prefs?.isRunningExitNode() =
      this != null && AdvertisedRoutesHelper.exitNodeOnFromPrefs(this)

  suspend fun setExitNode(node: ExitNode): Result<Ipn.Prefs> {
    val prefsOut = Ipn.MaskedPrefs()
    prefsOut.ExitNodeID = node.id

    return suspendCancellableCoroutine { continuation ->
      dataSource.editPrefs(viewModelScope, prefsOut) { continuation.resume(it) }
    }
  }

  suspend fun toggleAllowLANAccess(allow: Boolean): Result<Ipn.Prefs> {
    if (dataSource.prefs.value == null) return Result.failure(Exception("no prefs"))

    val prefsOut = Ipn.MaskedPrefs()
    prefsOut.ExitNodeAllowLANAccess = allow

    return awaitSingleCallback<Ipn.Prefs> { dataSource.editPrefs(viewModelScope, prefsOut, it) }
        .mapCatching {
          check(it.ExitNodeAllowLANAccess == allow) { "LAN access setting was not applied" }
          it
        }
  }
}

internal fun exitNodeChoices(netmap: Netmap.NetworkMap?, prefs: Ipn.Prefs?): ExitNodeChoices {
  val activeId = prefs?.activeExitNodeID
  val waiting = netmap != null && prefs?.waitingForExitNode == true
  val nodes =
      netmap
          ?.Peers
          .orEmpty()
          .filter { it.isExitNode && it.StableID.isNotBlank() }
          .distinctBy { it.StableID }
          .map {
            ExitNode(
                id = it.StableID,
                label = it.displayName,
                online = it.Online ?: false,
                selected = it.StableID == activeId,
                mullvad = it.Name.endsWith(".mullvad.ts.net."),
                priority = it.Hostinfo.Location?.Priority ?: 0,
                countryCode = it.Hostinfo.Location?.CountryCode ?: "",
                country = it.Hostinfo.Location?.Country ?: "",
                city = it.Hostinfo.Location?.City ?: "",
            )
          }
  // Pick all mullvad nodes that are online or the currently selected
  val mullvadNodes = nodes.filter { it.mullvad && (it.selected || it.online) }
  // One node per city, either the selected one or the best available
  val mullvadByCountry =
      mullvadNodes
          .groupBy { it.countryCode }
          .mapValues { (_, country) ->
            country
                .groupBy { it.city }
                .values
                .map { city ->
                  city.firstOrNull { it.selected } ?: city.maxBy { node -> node.priority }
                }
                .sortedBy { it.city.lowercase() }
          }
  return ExitNodeChoices(
      loaded = netmap != null,
      tailnetNodes = nodes.filter { !it.mullvad }.sortedBy { it.label },
      mullvadNodesByCountryCode = mullvadByCountry,
      mullvadBestByCountry =
          mullvadNodes
              .filter { it.online }
              .groupBy { it.countryCode }
              .mapValues { (_, nodes) -> nodes.maxBy { it.priority } },
      mullvadCount = mullvadNodes.size,
      anyActive = activeId != null,
      activeUnavailable =
          netmap != null && activeId != null && !waiting && nodes.none { it.selected },
      waiting = waiting,
      // Only show the Mullvad info view if the user is an admin and is using a Tailscale
      // control server, as it wouldn't be actionable information otherwise.
      showMullvadInfo = netmap?.SelfNode?.isAdmin == true && canOpenAdminConsole(prefs),
  )
}

val List<ExitNode>.selected
  get() = this.any { it.selected }

val Map<String, List<ExitNode>>.selected
  get() = this.any { it.value.selected }
