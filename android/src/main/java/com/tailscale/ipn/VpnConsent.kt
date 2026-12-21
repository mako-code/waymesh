// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.AppOpsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

// AppOpsManager.OPSTR_ACTIVATE_VPN is not in the public SDK.
private const val ACTIVATE_VPN = "android:activate_vpn"

/**
 * Whether the user has approved this app as a VPN.
 *
 * VpnService.prepare() is not a query. Once consent exists, it disconnects whichever VPN is active,
 * so only call it when about to connect.
 */
internal fun Context.hasVpnConsent(): Boolean {
  val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
  val mode =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
          ops.unsafeCheckOpNoThrow(ACTIVATE_VPN, applicationInfo.uid, packageName)
      else {
        @Suppress("DEPRECATION") ops.checkOpNoThrow(ACTIVATE_VPN, applicationInfo.uid, packageName)
      }
  return mode == AppOpsManager.MODE_ALLOWED
}

/** Check this only while Waymesh has no tunnel, because its own VPN also counts. */
internal fun Context.isAnotherVpnActive(): Boolean {
  val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
  val network = connectivity.activeNetwork ?: return false
  return connectivity
      .getNetworkCapabilities(network)
      ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
}
