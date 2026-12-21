// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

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

  @Test
  fun connectPreparesTheVpnBeforeStartingIt() {
    for ((ready, consent) in listOf(true to true, true to false, false to true)) {
      val context = mock<Context>()
      val app = mock<UninitializedApp> { on { isAbleToStartVPN() } doReturn ready }
      val prompt = mock<Intent>()
      mockStatic(VpnService::class.java).use { vpn ->
        vpn.`when`<Intent?> { VpnService.prepare(context) }
            .thenReturn(if (consent) null else prompt)
        mockConstruction(Intent::class.java).use { context.connectOrOpenApp(app) }
        // prepare() disconnects another VPN, so call it only when about to connect.
        vpn.verify({ VpnService.prepare(context) }, times(if (ready) 1 else 0))
      }
      val connects = ready && consent
      verify(app, times(if (connects) 1 else 0)).startVPN()
      verify(context, times(if (connects) 0 else 1)).startActivity(any())
    }
  }
}
