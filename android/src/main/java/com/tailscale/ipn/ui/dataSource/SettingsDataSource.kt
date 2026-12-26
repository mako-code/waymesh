// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.App
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.notifier.Notifier
import kotlinx.coroutines.flow.StateFlow

interface SettingsDataSource : TailnetLockSetupDataSource {
  val netmap: StateFlow<Netmap.NetworkMap?>
  val isMDMConfiguredFlow: StateFlow<Boolean>

  fun isClientLoggingEnabled(): Boolean

  fun setClientLoggingEnabled(enabled: Boolean)
}

class SettingsDataSourceImpl :
    SettingsDataSource, TailnetLockSetupDataSource by TailnetLockSetupDataSourceImpl() {
  override val netmap = Notifier.netmap
  override val isMDMConfiguredFlow = MDMSettings.isMDMConfiguredFlow

  override fun isClientLoggingEnabled() = App.get().isClientLoggingEnabled

  override fun setClientLoggingEnabled(enabled: Boolean) {
    val app = App.get()
    // Serialize the final check and preference write with background policy reloads.
    synchronized(MDMSettings) {
      if (!MDMSettings.isMDMConfigured && app.getIsClientLoggingEnabled() != enabled) {
        app.updateIsClientLoggingEnabled(enabled)
      }
    }
  }
}
