// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.model

import java.net.URL
import kotlinx.serialization.Serializable

internal const val CONTROL_HOST = "controlplane.tailscale.com"
internal const val LOGIN_HOST = "login.tailscale.com"

internal fun isTailscaleControl(url: String?): Boolean {
  val control = url?.trimEnd('/')
  return control.isNullOrEmpty() ||
      control == "https://$CONTROL_HOST" ||
      control == "https://$LOGIN_HOST"
}

class IpnState {
  @Serializable
  data class PeerStatus(
      val ID: StableNodeID = "",
      val NodeID: NodeID = 0,
      val PublicKey: KeyNodePublic = "",
      val HostName: String = "",
      val DNSName: String = "",
      val OS: String = "",
      val UserID: UserID = 0,
      val AltSharerUserID: UserID = 0,
      val TailscaleIPs: List<Addr>? = null,
      val AllowedIPs: List<Prefix>? = null,
      val PrimaryRoutes: List<String>? = null,
      val LastSeen: String? = null,
      val Online: Boolean = false,
      val ExitNodeOption: Boolean = false,
      val Capabilities: List<String>? = null,
      val CapMap: Map<String, kotlinx.serialization.json.JsonElement?>? = null,
      val ShareeNode: Boolean? = null,
      val KeyExpiry: String? = null,
      val Location: Tailcfg.Location? = null,
  ) {
    fun computedName(status: Status): String {
      val name = DNSName
      val suffix = status.CurrentTailnet?.MagicDNSSuffix

      // Bus updates carry names without the final dot. Match them, also for shared and Mullvad
      // devices, whose names are outside this tailnet's suffix.
      suffix ?: return name.removeSuffix(".")

      if (!(name.endsWith("." + suffix + "."))) {
        return name.removeSuffix(".")
      }

      return name.dropLast(suffix.count() + 2)
    }
  }

  @Serializable
  data class TailnetStatus(
      val Name: String = "",
      val MagicDNSSuffix: String = "",
  )

  @Serializable
  data class Status(
      val BackendState: String = "",
      val AuthURL: String = "",
      val Self: PeerStatus? = null,
      val CurrentTailnet: TailnetStatus? = null,
      val Peer: Map<String, PeerStatus>? = null,
      val User: Map<String, Tailcfg.UserProfile>? = null,
  )

  @Serializable
  data class NetworkLockStatus(
      var Enabled: Boolean? = null,
      var PublicKey: String? = null,
      var NodeKey: String? = null,
      var NodeKeySigned: Boolean? = null,
      var TrustedKeys: List<TKAKey>? = null,
  ) {

    fun IsPublicKeyTrusted(): Boolean {
      return TrustedKeys?.any { it.Key == PublicKey } == true
    }
  }

  @Serializable data class TKAKey(var Key: String)

  @Serializable
  data class PingResult(
      var IP: Addr,
      var Err: String,
      var LatencySeconds: Double,
      val Endpoint: String = "",
      val PeerRelay: String = "",
      val DERPRegionCode: String = "",
  )
}

class IpnLocal {
  @Serializable
  data class LoginProfile(
      var ID: String,
      val Name: String,
      val UserProfile: Tailcfg.UserProfile,
      val NetworkProfile: Tailcfg.NetworkProfile? = null,
      var ControlURL: String? = null,
  ) {
    fun isEmpty(): Boolean {
      return ID.isEmpty()
    }

    // Returns the hostname of the custom control server, if any was set.
    //
    // Returns null if the ControlURL provided by the backend is an invalid URL, and
    // a hostname cannot be extracted.
    fun customControlServerHostname(): String? {
      val server = ControlURL
      if (isTailscaleControl(server)) return null

      return try {
        URL(server).host
      } catch (e: Exception) {
        null
      }
    }
  }
}
