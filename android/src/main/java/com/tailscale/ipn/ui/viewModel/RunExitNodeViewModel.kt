// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.RunExitNodeDataSource
import com.tailscale.ipn.ui.dataSource.advertisedRouteEdits
import com.tailscale.ipn.ui.dataSource.currentRoutePrefs
import com.tailscale.ipn.ui.dataSource.routePrefsRequest
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.util.AdvertisedRoutesHelper
import com.tailscale.ipn.ui.util.hasBothDefaultRoutes
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.withLock

class RunExitNodeViewModel(
    private val dataSource: RunExitNodeDataSource,
) : ViewModel() {
  private val routeState = AdvertisedRouteState(dataSource, viewModelScope)
  val isRunningExitNode: StateFlow<Boolean> =
      routeState.routes
          .map { it.hasBothDefaultRoutes() }
          .stateIn(
              viewModelScope,
              SharingStarted.Eagerly,
              routeState.routes.value.hasBothDefaultRoutes(),
          )

  // Keep the lock with the request even if the calling composable leaves during the PATCH.
  suspend fun setRunningExitNode(isOn: Boolean): Result<Ipn.Prefs> =
      viewModelScope.async { advertisedRouteEdits.withLock { updateRoutes(isOn) } }.await()

  private suspend fun updateRoutes(isOn: Boolean): Result<Ipn.Prefs> {
    val current =
        dataSource.currentRoutePrefs(viewModelScope).getOrElse {
          return Result.failure(it)
        }
    if (isOn && current.activeExitNodeID != null)
        return Result.failure(IllegalStateException("An exit node is in use"))
    val result =
        if (AdvertisedRoutesHelper.exitNodeOnFromPrefs(current) == isOn) Result.success(current)
        else routePrefsRequest { dataSource.setRunningExitNode(viewModelScope, current, isOn, it) }
    return result.mapCatching {
      routeState.applied(it)
      check(AdvertisedRoutesHelper.exitNodeOnFromPrefs(it) == isOn) {
        "Exit node setting was not applied"
      }
      it
    }
  }
}
