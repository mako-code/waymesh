// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.AppOpsManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import com.tailscale.ipn.ui.viewModel.AccountMutations
import com.tailscale.ipn.update.UpdateReconnect
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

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
  fun connectPreparesTheVpnOnlyWhenReadyAndFallsBackOnDeliveryFailure() {
    for ((ready, consent, accepted) in
        listOf(
            Triple(true, true, true),
            Triple(true, false, false),
            Triple(false, true, false),
            Triple(true, true, false),
        )) {
      val context = mock<Context>()
      val app = mock<UninitializedApp> { on { isAbleToStartVPN() } doReturn ready }
      whenever(app.startVPN()).thenCallRealMethod()
      val pending = mock<PendingIntent>()
      if (!accepted) doThrow(PendingIntent.CanceledException()).whenever(pending).send()
      val prompt = mock<Intent>()
      mockStatic(VpnService::class.java).use { vpn ->
        vpn.`when`<Intent?> { VpnService.prepare(app) }.thenReturn(if (consent) null else prompt)
        mockStatic(PendingIntent::class.java).use { intents ->
          intents
              .`when`<PendingIntent> {
                PendingIntent.getForegroundService(eq(app), eq(0), any(), any())
              }
              .thenReturn(pending)
          mockStatic(TSLog::class.java).use {
            mockConstruction(Intent::class.java).use { context.connectOrOpenApp(app) }
          }
        }
        // prepare() can disconnect another VPN.
        vpn.verify({ VpnService.prepare(app) }, times(if (ready) 1 else 0))
        vpn.verifyNoMoreInteractions()
      }
      verify(pending, times(if (ready && consent) 1 else 0)).send()
      verify(context, times(if (accepted) 0 else 1)).startActivity(any())
    }
  }

  @Test
  fun delayedNetworkRuleCannotStartAnotherAccount() = runTest {
    val owner = checkNotNull(AccountMutations.state.value.identity)
    val app = mock<UninitializedApp>()
    whenever(app.startForNetworkRule(owner)).thenCallRealMethod()
    val pending = mock<PendingIntent>()
    val token = argumentCaptor<String>()
    mockStatic(VpnService::class.java).use {
      mockStatic(PendingIntent::class.java).use { intents ->
        intents
            .`when`<PendingIntent> {
              PendingIntent.getForegroundService(eq(app), eq(2), any(), any())
            }
            .thenReturn(pending)
        mockConstruction(Intent::class.java).use { issued ->
          assertTrue(app.startForNetworkRule(owner))
          verify(pending).send()
          verify(issued.constructed().single())
              .putExtra(eq(IPNService.NETWORK_RULE_ACCOUNT), token.capture())
        }
      }
    }

    val rule =
        mock<Intent> {
          on { getStringExtra(IPNService.NETWORK_RULE_ACCOUNT) } doReturn token.firstValue
        }
    val reconnect = mock<Intent>()
    assertTrue(rule.targetsCurrentAccount(false, 0))
    val finish = CompletableDeferred<Unit>()
    val change =
        checkNotNull(
            AccountMutations.start(backgroundScope) {
              finish.await()
              Result.success(Unit)
            },
        )
    try {
      assertFalse(rule.targetsCurrentAccount(false, 0))
      assertFalse(reconnect.targetsCurrentAccount(true, 0))
      assertFalse(reconnect.targetsCurrentAccount(false, 55))
      assertTrue(reconnect.targetsCurrentAccount(false, 0))
    } finally {
      finish.complete(Unit)
      change.await().getOrThrow()
    }
    assertFalse(rule.targetsCurrentAccount(false, 0))
    assertTrue(reconnect.targetsCurrentAccount(true, 0))
  }

  @Test
  fun rejectedStopPreservesTheRunningSession() {
    val model =
        UninitializedApp::class.java.getDeclaredField("appViewModel").apply { isAccessible = true }
    val previous = model.get(null)
    val app = mock<UninitializedApp>()
    whenever(app.stopVPN()).thenCallRealMethod()
    whenever(app.hasActiveVpn()).thenReturn(true)
    try {
      UninitializedApp.appViewModel = mock()
      mockConstruction(Intent::class.java) { intent, _ ->
            whenever(intent.setAction(IPNService.ACTION_STOP_VPN)).thenReturn(intent)
          }
          .use {
            assertEquals(false, app.stopVPN())
          }
      verify(app).notifyVpnFailure(R.string.vpn_stop_failed)
      verify(app, times(0)).tunnelWasActive = false
    } finally {
      model.set(null, previous)
    }
  }

  @Test
  fun rejectedBackgroundStopStillCancelsRecoveryWhenNoTunnelNeedsStopping() {
    val model =
        UninitializedApp::class.java.getDeclaredField("appViewModel").apply { isAccessible = true }
    val previous = model.get(null)
    val prefs = MemoryPreferences()
    val tools = EverydayTools { prefs }
    val app = mock<UninitializedApp>()
    val requested = MutableStateFlow(true)
    UninitializedApp::class.java.getDeclaredField("tunnelRequested").apply {
      isAccessible = true
      set(app, requested)
    }
    whenever(app.toolsPrefs()).thenReturn(prefs)
    whenever(app.stopVPN()).thenCallRealMethod()
    try {
      UninitializedApp.appViewModel = mock()
      mockStatic(Class.forName("com.tailscale.ipn.EverydayKt"), CALLS_REAL_METHODS).use { functions
        ->
        functions.`when`<EverydayTools> { Everyday }.thenReturn(tools)
        mockConstruction(Intent::class.java) { intent, _ ->
              whenever(intent.setAction(IPNService.ACTION_STOP_VPN)).thenReturn(intent)
            }
            .use {
              UpdateReconnect.afterReplacement(prefs, active = false, wasActive = true) { false }
              assertEquals(false, app.stopVPN())
              assertEquals(true, UpdateReconnect.pending(prefs))
              requested.value = false
              assertEquals(true, app.stopVPN())
              assertEquals(false, UpdateReconnect.pending(prefs))
              assertEquals(true, tools.held())
            }
      }
    } finally {
      model.set(null, previous)
      UpdateReconnect.clear(prefs)
    }
  }

  @Test
  fun restartRequiresAnAcceptedServiceCommand() {
    val app = mock<UninitializedApp>()
    whenever(app.restartVPN()).thenCallRealMethod()
    val component = mock<ComponentName>()
    whenever(app.startService(any())).thenReturn(component, null).thenThrow(SecurityException())
    mockStatic(TSLog::class.java).use {
      mockConstruction(Intent::class.java) { intent, _ ->
            whenever(intent.setAction(IPNService.ACTION_RESTART_VPN)).thenReturn(intent)
          }
          .use {
            assertEquals(true, app.restartVPN())
            assertEquals(false, app.restartVPN())
            assertEquals(false, app.restartVPN())
          }
    }
  }

  @Test
  fun updateReconnectReportsRejectedStarts() {
    val connectivity = mock<ConnectivityManager>()
    val app =
        mock<UninitializedApp> {
          on { isAbleToStartVPN() } doReturn true
          on { getSystemService(Context.CONNECTIVITY_SERVICE) } doReturn connectivity
        }
    whenever(app.startAfterUpdate()).thenReturn(false, true)
    val tools = EverydayTools { MemoryPreferences() }
    assertEquals(false, tools.reconnectAfterUpdate(app, wasActive = true))
    assertEquals(true, tools.reconnectAfterUpdate(app, wasActive = true))
  }
}
