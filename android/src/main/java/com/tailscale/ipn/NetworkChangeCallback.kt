// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.tailscale.ipn.util.TSLog
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import libtailscale.Libtailscale

internal data class NetworkCandidate<T>(
    val value: T,
    val internet: Boolean,
    val notVpn: Boolean,
    val validated: Boolean,
    val hasDns: Boolean,
    val nonMetered: Boolean,
)

internal fun <T> pickPreferredNetwork(candidates: List<NetworkCandidate<T>>): T? {
  // Most significant preference first. Preserve registration order on ties.
  var best = -1
  var preferred: T? = null
  for (candidate in candidates) {
    if (!candidate.internet || !candidate.notVpn) continue
    val priority =
        (if (candidate.validated) 4 else 0) +
            (if (candidate.hasDns) 2 else 0) +
            (if (candidate.nonMetered) 1 else 0)
    if (priority > best) {
      best = priority
      preferred = candidate.value
      if (best == 7) break
    }
  }
  return preferred
}

/**
 * Whether Android sends DNS to a named provider.
 *
 * Android 16 announces a network before it adds the provider, which looks the same as Private DNS
 * being off. Rebuilding the VPN for that moment would send the check of the provider into the
 * tunnel. Keep the previous answer until the network is settled: Android validates it only after
 * the provider works, and a provider that disappears from a network was turned off.
 */
internal fun usesNamedPrivateDns(provider: String?, settled: Boolean, previous: Boolean) =
    !provider.isNullOrBlank() || (previous && !settled)

object NetworkChangeCallback {

  private const val TAG = "NetworkChangeCallback"

  private data class NetworkInfo(
      var candidate: NetworkCandidate<Network>? = null,
      var linkProps: LinkProperties? = null,
      var hadPrivateDnsProvider: Boolean = false,
  )

  private data class PublishedNetwork(
      val network: Network?,
      val interfaceName: String,
      val gateway: String,
      val dnsConfig: String,
  )

  // Retain only the mode, never the provider hostname (it can contain an account ID).
  internal val namedPrivateDns = kotlinx.coroutines.flow.MutableStateFlow(false)

  // The network below the VPN, once Android has confirmed that it reaches the internet.
  internal val validatedNetwork = kotlinx.coroutines.flow.MutableStateFlow<Network?>(null)

  private val lock = ReentrantLock()

  // All currently active non-VPN networks we know about.
  private val activeNetworks = mutableMapOf<Network, NetworkInfo>()
  private var lastPublishedNetwork: PublishedNetwork? = null
  private var dnsConfig: DnsConfig? = null

  // Cached chosen default network for outbound sockets.
  @Volatile
  var cachedDefaultNetwork: Network? = null
    private set

  // Cached info for the chosen default network.
  @Volatile private var cachedDefaultNetworkInfo: NetworkInfo? = null

  // Convenience: cached interface name for logging.
  @Volatile
  var cachedDefaultInterfaceName: String? = null
    private set

  @Volatile private var underlyingNetworkListener: ((Network?) -> Unit)? = null

  fun setUnderlyingNetworkListener(listener: ((Network?) -> Unit)?) {
    underlyingNetworkListener = listener
  }

  // monitorDnsChanges sets up a network callback to monitor changes to the
  // system's network state and update the DNS configuration when interfaces
  // become available or properties of those interfaces change.
  fun monitorDnsChanges(connectivityManager: ConnectivityManager, dns: DnsConfig) {
    lock.withLock { dnsConfig = dns }
    val networkConnectivityRequest =
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

    // Observe all non-VPN networks. Capabilities can make a new network
    // preferred before its LinkProperties have arrived.
    //
    // Note that we can't use registerDefaultNetworkCallback because the
    // default network used by Tailscale will always show up with capability
    // NOT_VPN=false, and we must filter out NOT_VPN networks to avoid routing
    // loops.
    connectivityManager.registerNetworkCallback(
        networkConnectivityRequest,
        object : ConnectivityManager.NetworkCallback() {

          override fun onAvailable(network: Network) {
            super.onAvailable(network)

            TSLog.d(TAG, "onAvailable: network $network")

            lock.withLock { activeNetworks.getOrPut(network) { NetworkInfo() } }
          }

          override fun onCapabilitiesChanged(
              network: Network,
              capabilities: NetworkCapabilities,
          ) {
            super.onCapabilitiesChanged(network, capabilities)

            lock.withLock {
              val info = activeNetworks[network] ?: return
              val candidate =
                  NetworkCandidate(
                      value = network,
                      internet =
                          capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                      notVpn =
                          capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                      validated =
                          capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                      hasDns = info.linkProps?.dnsServers?.isNotEmpty() == true,
                      nonMetered =
                          capabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                          ),
                  )
              // Signal strength and bandwidth changes do not affect routing.
              if (candidate == info.candidate) return
              info.candidate = candidate

              if (recomputeDefaultNetworkLocked("onCapabilitiesChanged")) {
                maybeUpdateDNSConfig("onCapabilitiesChanged", dns)
              }
            }
          }

          override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            super.onLinkPropertiesChanged(network, linkProperties)

            lock.withLock {
              val info = activeNetworks[network] ?: return
              info.linkProps = linkProperties
              if (!providerOf(linkProperties).isNullOrBlank()) info.hadPrivateDnsProvider = true
              info.candidate = info.candidate?.copy(hasDns = linkProperties.dnsServers.isNotEmpty())
              if (
                  recomputeDefaultNetworkLocked("onLinkPropertiesChanged") ||
                      network == cachedDefaultNetwork
              ) {
                maybeUpdateDNSConfig("onLinkPropertiesChanged", dns)
              }
            }
          }

          override fun onLost(network: Network) {
            super.onLost(network)

            TSLog.d(TAG, "onLost: network $network")

            lock.withLock {
              if (activeNetworks.remove(network) == null) return
              if (
                  recomputeDefaultNetworkLocked("onLost") ||
                      network == lastPublishedNetwork?.network
              ) {
                maybeUpdateDNSConfig("onLost", dns)
              }
            }
          }
        },
    )
  }

  /** Applies a changed DNS choice without waiting for the network to change. */
  fun republishDns() {
    lock.withLock { dnsConfig?.let { maybeUpdateDNSConfig("republishDns", it) } }
  }

  // pickDefaultNetwork returns a non-VPN network to use as the 'default'
  // network; one that is used as a gateway to the internet and from which we
  // obtain our DNS servers.
  //
  // Networks are preferred in this order:
  //   1. VALIDATED + INTERNET + NOT_VPN + DNS
  //   2. VALIDATED + INTERNET + NOT_VPN
  //   3. INTERNET + NOT_VPN + DNS
  //   4. INTERNET + NOT_VPN
  //   5. null
  //
  // Within each group, prefer a non-metered network. VALIDATED is preferred,
  // but not required, because per
  // https://developer.android.com/develop/connectivity/network-ops/reading-network-state,
  // newly available networks may be usable before Android has finished validating them.
  private fun pickDefaultNetwork(): Network? {
    return pickPreferredNetwork(activeNetworks.values.mapNotNull { it.candidate })
  }

  private fun providerOf(props: LinkProperties): String? =
      if (android.os.Build.VERSION.SDK_INT >= 28) props.privateDnsServerName else null

  // Update cached default network + log interface name. Return whether or not default network
  // changed.
  private fun recomputeDefaultNetworkLocked(why: String): Boolean {
    val oldNetwork = cachedDefaultNetwork
    val newNetwork = pickDefaultNetwork()

    cachedDefaultNetwork = newNetwork

    val info = if (newNetwork != null) activeNetworks[newNetwork] else null
    cachedDefaultNetworkInfo = info
    cachedDefaultInterfaceName = info?.linkProps?.interfaceName
    val validated = info?.candidate?.validated == true
    validatedNetwork.value = newNetwork?.takeIf { validated }
    // The DHCP list need not change when the user switches Private DNS modes, so this is separate
    // from the published network. Set it first, because publishing can rebuild the VPN.
    info?.linkProps?.let {
      namedPrivateDns.value =
          usesNamedPrivateDns(
              providerOf(it),
              validated || info.hadPrivateDnsProvider,
              namedPrivateDns.value,
          )
    }

    if (newNetwork != oldNetwork) {
      TSLog.d(
          TAG,
          "$why: cachedDefaultNetwork=$newNetwork iface=${cachedDefaultInterfaceName ?: "none"}",
      )
      underlyingNetworkListener?.invoke(newNetwork)
      Everyday.networkChanged(newNetwork)
      return true
    }

    return false
  }

  // maybeUpdateDNSConfig will maybe update our DNS configuration based on the
  // current set of active Networks.
  private fun maybeUpdateDNSConfig(why: String, dns: DnsConfig) {
    val defaultNetwork = cachedDefaultNetwork
    val next =
        if (defaultNetwork == null) {
          // The physical network is gone. Clear Go's route hint, but retain the
          // last DNS configuration until a replacement network has link properties.
          PublishedNetwork(null, "", "", "")
        } else {
          val info = cachedDefaultNetworkInfo
          if (info == null) {
            Log.w(TAG, "$why: no info for default network; not updating DNS")
            return
          }
          // Don't publish incomplete properties for a newly selected network.
          // Retain the previously applied configuration while that network still
          // exists; otherwise publish an offline snapshot to clear stale routing.
          val props = info.linkProps
          if (props == null) {
            val publishedNetwork = lastPublishedNetwork?.network
            if (publishedNetwork == null || publishedNetwork in activeNetworks) {
              TSLog.d(TAG, "$why: link properties pending for $defaultNetwork")
              return
            }
            PublishedNetwork(null, "", "", "")
          } else {
            val sb = StringBuilder(NextDns.upstream(props.dnsServers.mapNotNull { it.hostAddress }))
            props.domains?.let { sb.append("\n").append(it) }

            val gatewayIP =
                props.routes
                    .filter { it.isDefaultRoute && it.gateway != null }
                    .sortedBy { if (it.gateway is java.net.Inet4Address) 0 else 1 }
                    .firstNotNullOfOrNull { it.gateway?.hostAddress } ?: ""
            PublishedNetwork(defaultNetwork, props.interfaceName ?: "", gatewayIP, sb.toString())
          }
        }

    if (next == lastPublishedNetwork) return
    lastPublishedNetwork = next
    if (next.network != null) {
      dns.updateDNSFromNetwork(next.dnsConfig)
    }
    TSLog.d(TAG, "$why: updated network config for iface=${next.interfaceName}")
    Libtailscale.onAndroidNetworkChanged(
        next.interfaceName,
        next.network?.networkHandle ?: 0L,
        next.gateway,
        next.dnsConfig,
    )
  }
}
