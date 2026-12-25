// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.tailscale.ipn.util.TSLog
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps Android from calling a working VPN offline.
 *
 * With a named Private DNS provider, Android looks the provider up again through the VPN. One
 * failed lookup, such as while the phone changes networks, is enough for "Private DNS server cannot
 * be accessed" and for apps to believe that there is no internet. Android then doubles the time
 * between its own attempts, up to ten minutes, and does not start over when the phone is back
 * online. Ask for another check once the network below the VPN works.
 */
internal object VpnValidation {
  private const val TAG = "VpnValidation"

  // Our VPN while Android considers it offline.
  private val offline = MutableStateFlow<Network?>(null)

  fun monitor(connectivity: ConnectivityManager, scope: CoroutineScope) {
    // Android only shows this app the VPN that it owns.
    val request =
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
    connectivity.registerNetworkCallback(
        request,
        object : ConnectivityManager.NetworkCallback() {
          override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!validated) offline.value = network else offline.compareAndSet(network, null)
          }

          override fun onLost(network: Network) {
            offline.compareAndSet(network, null)
          }
        },
    )
    scope.launch {
      requestChecks(offline, NetworkChangeCallback.validatedNetwork) { vpn ->
        TSLog.d(TAG, "Asking Android to check the VPN again")
        // Android only checks again when the report contradicts what it believes.
        connectivity.reportNetworkConnectivity(vpn, true)
      }
    }
  }
}

// Android goes back to its own schedule after the last of these.
private val CHECK_DELAYS = listOf(1.seconds, 4.seconds, 15.seconds, 60.seconds)

/** Requests checks while the VPN is offline and starts over when the network below it changes. */
internal suspend fun <T : Any> requestChecks(
    offlineVpn: Flow<T?>,
    validatedNetwork: Flow<T?>,
    request: (T) -> Unit,
) {
  combine(offlineVpn, validatedNetwork, ::Pair).distinctUntilChanged().collectLatest { (vpn, below)
    ->
    if (vpn == null || below == null) return@collectLatest
    for (wait in CHECK_DELAYS) {
      delay(wait)
      request(vpn)
    }
  }
}
