// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

interface RunExitNodeDataSource {
  val prefs: StateFlow<Ipn.Prefs?>

  fun setRunningExitNode(
      scope: CoroutineScope,
      currentPrefs: Ipn.Prefs,
      isOn: Boolean,
      callback: (Result<Ipn.Prefs>) -> Unit,
  )
}

class RunExitNodeDataSourceImpl : RunExitNodeDataSource {
  override val prefs = Notifier.prefs

  override fun setRunningExitNode(
      scope: CoroutineScope,
      currentPrefs: Ipn.Prefs,
      isOn: Boolean,
      callback: (Result<Ipn.Prefs>) -> Unit,
  ) {
    val defaultRoutes = listOf("0.0.0.0/0", "::/0")
    val subnets = currentPrefs.AdvertiseRoutes.orEmpty().filterNot { it in defaultRoutes }
    val prefsOut =
        Ipn.MaskedPrefs().apply { AdvertiseRoutes = if (isOn) subnets + defaultRoutes else subnets }

    Client(scope).editPrefs(prefsOut, callback)
  }
}
