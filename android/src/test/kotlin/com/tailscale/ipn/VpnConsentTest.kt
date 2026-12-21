// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock

class VpnConsentTest {
  @Test
  fun consentIsReadFromTheAppOp() {
    for ((mode, expected) in
        listOf(AppOpsManager.MODE_ALLOWED to true, AppOpsManager.MODE_IGNORED to false)) {
      val ops =
          mock<AppOpsManager> {
            on { checkOpNoThrow(eq("android:activate_vpn"), any(), eq("app")) } doReturn mode
          }
      val context =
          mock<Context> {
            on { getSystemService(Context.APP_OPS_SERVICE) } doReturn ops
            on { applicationInfo } doReturn ApplicationInfo()
            on { packageName } doReturn "app"
          }
      assertEquals(expected, context.hasVpnConsent())
    }
  }

  @Test
  fun onlyAVpnNetworkCountsAsAnotherVpn() {
    for (vpn in listOf(true, false)) {
      val network = mock<Network>()
      val caps =
          mock<NetworkCapabilities> {
            on { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } doReturn vpn
          }
      val connectivity =
          mock<ConnectivityManager> {
            on { activeNetwork } doReturn network
            on { getNetworkCapabilities(network) } doReturn caps
          }
      val context =
          mock<Context> {
            on { getSystemService(Context.CONNECTIVITY_SERVICE) } doReturn connectivity
          }
      assertEquals(vpn, context.isAnotherVpnActive())
    }
  }
}
