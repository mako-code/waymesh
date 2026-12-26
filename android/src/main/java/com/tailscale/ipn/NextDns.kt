// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import androidx.core.content.edit
import com.tailscale.ipn.mdm.MDMSettings
import kotlinx.coroutines.flow.MutableStateFlow

private const val PROFILE_ID = "([0-9a-f]{6})"
private val nextDnsProfiles =
    listOf(
        Regex(PROFILE_ID),
        // The device name, hyphen and six-character ID share a 63-character DNS label.
        Regex("""(?:[a-z0-9][a-z0-9-]{0,55}-)?$PROFILE_ID\.dns\.nextdns\.io"""),
        Regex("""https://dns\.nextdns\.io/$PROFILE_ID(?:/[^\s?#]*)?"""),
    )

/** Accepts a profile ID or any of the addresses that NextDNS shows for it. */
internal fun nextDnsProfileId(text: String): String? {
  val value = text.trim().lowercase()
  return nextDnsProfiles.firstNotNullOfOrNull { it.matchEntire(value)?.groupValues?.get(1) }
}

/** The first line of the DNS configuration for Go: the servers that answer public names. */
internal fun upstreamDns(profile: String?, managed: Boolean, network: List<String>): String =
    if (profile == null || managed) network.joinToString("") { "$it " }
    else "https://dns.nextdns.io/$profile"

internal enum class NextDnsStatus(val detail: Int) {
  OFF(R.string.nextdns_off),
  DISCONNECTED(R.string.nextdns_disconnected),
  PRIVATE_DNS(R.string.nextdns_private),
  TAILSCALE_DNS_OFF(R.string.nextdns_needs_ts),
  EXIT_NODE(R.string.nextdns_exit),
  TAILNET(R.string.nextdns_tailnet),
  UNKNOWN(R.string.wm_dns_unknown),
  ON(R.string.nextdns_on),
}

/** What currently answers instead of the profile, if anything does. */
internal fun nextDnsStatus(
    profile: String?,
    running: Boolean,
    privateDns: Boolean,
    tailscaleDns: Boolean,
    exitNode: Boolean,
    tailnetServers: Boolean?,
) =
    when {
      profile == null -> NextDnsStatus.OFF
      privateDns -> NextDnsStatus.PRIVATE_DNS
      !tailscaleDns -> NextDnsStatus.TAILSCALE_DNS_OFF
      !running -> NextDnsStatus.DISCONNECTED
      exitNode -> NextDnsStatus.EXIT_NODE
      tailnetServers == null -> NextDnsStatus.UNKNOWN
      tailnetServers -> NextDnsStatus.TAILNET
      else -> NextDnsStatus.ON
    }

/**
 * A NextDNS profile for this phone alone. It replaces the network's own DNS servers behind
 * Tailscale DNS, so neither Android's Private DNS nor the tailnet's settings are involved.
 */
internal object NextDns {
  private const val KEY = "nextdns_profile"
  val profile = MutableStateFlow<String?>(null)

  fun load(context: Context) {
    profile.value = context.toolsPrefs().getString(KEY, null)?.let(::nextDnsProfileId)
  }

  fun set(context: Context, id: String?) {
    // An open editor can deliver Save or Remove before the policy change reaches Compose.
    if (
        MDMSettings.isMDMConfigured ||
            MDMSettings.useTailscaleDNSSettings.flow.value.value.hiddenFromUser
    )
        return
    context.toolsPrefs().edit { if (id == null) remove(KEY) else putString(KEY, id) }
    profile.value = id
    NetworkChangeCallback.republishDns()
  }

  fun upstream(network: List<String>) =
      upstreamDns(profile.value, MDMSettings.isMDMConfigured, network)
}
