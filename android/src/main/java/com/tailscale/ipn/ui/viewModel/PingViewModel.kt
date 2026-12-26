// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.R
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.ConnectionMode
import com.tailscale.ipn.ui.util.set
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal const val PING_PROBE_COUNT = 10

// A disco response identifies its actual route. Reading the entire peer table
// every second was both expensive and inaccurate when a route changed mid-test.
internal fun IpnState.PingResult.route(): ConnectionMode =
    when {
      Endpoint.isNotEmpty() -> ConnectionMode.Direct()
      PeerRelay.isNotEmpty() -> ConnectionMode.PeerRelay()
      DERPRegionCode.isNotEmpty() -> ConnectionMode.Derp(DERPRegionCode.uppercase())
      else -> ConnectionMode.NotConnected()
    }

// At most one probe in flight. A slow reply delays the next request rather
// than overlapping it or creating a burst of catch-up requests.
internal suspend fun probeSeries(probe: suspend () -> Unit) {
  repeat(PING_PROBE_COUNT) { i ->
    coroutineScope {
      if (i < PING_PROBE_COUNT - 1) launch(start = CoroutineStart.UNDISPATCHED) { delay(1000) }
      probe()
    }
  }
}

class PingViewModel : ViewModel() {
  val running = MutableStateFlow(false)
  private var probes: Job? = null

  var peer: StateFlow<Tailcfg.Node?> = MutableStateFlow(null)
  val connectionMode: StateFlow<ConnectionMode> = MutableStateFlow(ConnectionMode.NotConnected())
  val errorMessage: StateFlow<String?> = MutableStateFlow(null)
  // Successful replies in milliseconds.
  var latencyValues: StateFlow<List<Double>> = MutableStateFlow(emptyList())

  override fun onCleared() {
    handleDismissal()
  }

  fun startPing(peer: Tailcfg.Node) {
    handleDismissal()
    this.peer.set(peer)
    running.value = true
    probes = viewModelScope.launch {
      val client = Client(this)
      probeSeries {
        val result = awaitSingleCallback<IpnState.PingResult> { client.ping(peer, it) }
        result
            .onSuccess { reply ->
              if (reply.Err.isNotEmpty()) {
                errorMessage.set(reply.Err.replaceFirstChar { it.uppercase() })
              } else {
                errorMessage.set(null)
                val route = reply.route()
                connectionMode.set(route)
                when (route) {
                  is ConnectionMode.Direct -> Everyday.direct.value++
                  is ConnectionMode.PeerRelay,
                  is ConnectionMode.Derp -> Everyday.relayed.value++
                  is ConnectionMode.NotConnected -> Unit
                }
                val latency = reply.LatencySeconds * 1000
                latencyValues.set(latencyValues.value + latency)
              }
            }
            .onFailure { error ->
              errorMessage.set(
                  if (error.toString().contains("timeout", ignoreCase = true))
                      App.get()
                          .getString(
                              R.string.request_timed_out_make_sure_that_is_online,
                              peer.ComputedName,
                          )
                  else App.get().getString(R.string.an_unknown_error_occurred_please_try_again),
              )
            }
      }
      running.value = false
    }
  }

  fun stopProbing() {
    probes?.cancel()
    probes = null
    running.value = false
  }

  fun handleDismissal() {
    stopProbing()
    this.peer.set(null)
    this.connectionMode.set(ConnectionMode.NotConnected())
    this.latencyValues.set(emptyList())
    this.errorMessage.set(null)
  }
}
