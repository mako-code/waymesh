// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * What was shared with ShareActivity. TaildropViewModel outlives a recreated activity and keeps
 * reading the flow it was created with, so the flow must not belong to the activity.
 */
class ShareRequestViewModel : ViewModel() {
  private val _files = MutableStateFlow<List<Ipn.OutgoingFile>>(emptyList())
  val files: StateFlow<List<Ipn.OutgoingFile>> = _files
  private val _preferredPeer = MutableStateFlow<String?>(null)
  val preferredPeer: StateFlow<String?> = _preferredPeer
  // Whether the share turned out to hold nothing that can be sent.
  private val _nothingToSend = MutableStateFlow(false)
  val nothingToSend: StateFlow<Boolean> = _nothingToSend

  private var job: Job? = null
  val hasRequest
    get() = job != null

  fun read(preferredPeer: String?, load: suspend () -> List<Ipn.OutgoingFile>) {
    job?.cancel()
    _preferredPeer.value = preferredPeer
    _nothingToSend.value = false
    _files.value = emptyList()
    job = viewModelScope.launch {
      val loaded = load()
      _files.value = loaded
      _nothingToSend.value = loaded.isEmpty()
    }
  }
}
