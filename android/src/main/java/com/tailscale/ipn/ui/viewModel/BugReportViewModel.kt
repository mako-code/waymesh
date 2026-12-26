// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.localapi.Client
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

class BugReportViewModel(
    private val loggingEnabled: () -> Boolean = { App.get().isClientLoggingEnabled },
) : ViewModel() {
  private val _bugReportID = MutableStateFlow("")
  val bugReportID = _bugReportID.asStateFlow()

  // A report ID only refers to logs that were uploaded, so it is useless while upload is off.
  val logsUploaded = MDMSettings.isMDMConfiguredFlow.map { loggingEnabled() }

  val failed = MutableStateFlow(false)

  val loading = MutableStateFlow(false)

  fun retry() {
    if (!loggingEnabled() || !loading.compareAndSet(false, true)) return
    failed.value = false
    Client(viewModelScope).bugReportId { result ->
      loading.value = false
      result
          .onSuccess { if (it.isBlank()) failed.value = true else _bugReportID.value = it.trim() }
          .onFailure { failed.value = true }
    }
  }
}
