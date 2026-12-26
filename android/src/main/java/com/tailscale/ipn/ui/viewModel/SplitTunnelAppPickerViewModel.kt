// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.util.InstalledApp
import com.tailscale.ipn.ui.util.InstalledAppsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

internal data class AppRules(val include: Boolean, val packages: Set<String>) {
  fun changeMode() = AppRules(!include, emptySet())

  fun toggle(name: String) =
      copy(packages = if (name in packages) packages - name else packages + name)

  val valid
    get() = !include || packages.isNotEmpty()
}

class SplitTunnelAppPickerViewModel : ViewModel() {
  private val app = App.get()
  val installedAppsManager = InstalledAppsManager(app.packageManager)
  val locked = app.builtInDisallowedPackageNames.toSet()
  private val initial = app.selectedAppRules().let { it.copy(packages = it.packages - locked) }
  private val draft = MutableStateFlow(initial)
  internal val rules = draft.asStateFlow()
  val installedApps: StateFlow<List<InstalledApp>?> = flow {
    emit(withContext(Dispatchers.IO) { installedAppsManager.fetchInstalledApps() })
  }
      .stateIn(viewModelScope, SharingStarted.Lazily, null)
  val mdmExcludedPackages = MDMSettings.excludedPackages.flow
  val mdmIncludedPackages = MDMSettings.includedPackages.flow

  fun changeMode() {
    draft.update { it.changeMode() }
  }

  fun toggle(name: String) {
    if (name !in locked) draft.update { it.toggle(name) }
  }

  internal fun changed(rules: AppRules) = rules != initial

  fun save(): Boolean {
    val final = draft.value
    if (!changed(final)) return true
    if (
        !final.valid ||
            !mdmExcludedPackages.value.value.isNullOrEmpty() ||
            !mdmIncludedPackages.value.value.isNullOrEmpty()
    )
        return false
    return app.updateUserSelectedPackages(final.packages, final.include)
  }
}
