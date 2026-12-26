// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CoroutineScope

interface RunExitNodeDataSource : SubnetRoutingDataSource {
  fun setRunningExitNode(
      scope: CoroutineScope,
      currentPrefs: Ipn.Prefs,
      isOn: Boolean,
      callback: (Result<Ipn.Prefs>) -> Unit,
  ) {
    val defaultRoutes = listOf("0.0.0.0/0", "::/0")
    val subnets = currentPrefs.AdvertiseRoutes.orEmpty().filterNot { it in defaultRoutes }
    val prefsOut =
        Ipn.MaskedPrefs().apply { AdvertiseRoutes = if (isOn) subnets + defaultRoutes else subnets }

    editPrefs(scope, prefsOut, callback)
  }
}

class RunExitNodeDataSourceImpl :
    RunExitNodeDataSource, SubnetRoutingDataSource by SubnetRoutingDataSourceImpl()
