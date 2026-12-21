// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import android.content.SharedPreferences
import com.tailscale.ipn.App
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import libtailscale.NotificationCallback
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NetworkMapBoundaryTest {
  private val scope = CoroutineScope(Job() + Dispatchers.IO)
  private lateinit var logs: TSLog.LibtailscaleWrapper
  private val appField =
      UninitializedApp::class.java.getDeclaredField("appInstance").apply { isAccessible = true }
  private var savedApp: Any? = null
  private lateinit var bus: NotificationCallback

  @Before
  fun setUp() {
    logs = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock()
    // Notifier reads the saved share inbox when it is created.
    val app = mock<App>()
    val prefs = mock<SharedPreferences>()
    whenever(app.getEncryptedPrefs()).thenReturn(prefs)
    savedApp = appField.get(null)
    appField.set(null, app)
    val backend = mock<libtailscale.Application>()
    whenever(backend.watchNotifications(any(), any())).thenReturn(mock())
    Notifier.setApp(backend)
    Notifier.start(scope)
    val callback = argumentCaptor<NotificationCallback>()
    verify(backend, timeout(5_000)).watchNotifications(any(), callback.capture())
    bus = callback.firstValue
  }

  @After
  fun tearDown() {
    // Notifier outlives this test, so leave it without a map.
    send("""{"State":0}""")
    Notifier.stop()
    scope.cancel()
    appField.set(null, savedApp)
    TSLog.libtailscaleWrapper = logs
  }

  private fun send(message: String) = bus.onNotify(message.toByteArray())

  private fun peers() = Notifier.netmap.value?.Peers?.map { it.StableID }

  private val self = """{"ID":1,"StableID":"a","Name":"phone.a.ts.net.","User":5}"""

  private fun node(id: Int) = """{"ID":$id,"StableID":"p$id","Name":"p$id.a.ts.net."}"""

  @Test
  fun profileChangeDropsTheMapEvenIfTheNextAccountNeverSendsOne() {
    send("""{"State":6,"SelfChange":$self,"PeersChanged":[${node(2)},${node(3)}]}""")
    assertEquals(listOf("p2", "p3"), peers())
    send("""{"State":4}""")
    assertEquals(listOf("p2", "p3"), peers())
    send("""{"State":0}""")
    assertNull(Notifier.netmap.value)
    send("""{"State":4}""")
    assertNull(Notifier.netmap.value)
    // Peers removed while the account was inactive are never reported as removed.
    send("""{"State":6,"SelfChange":$self,"PeersChanged":[${node(2)}]}""")
    assertEquals(listOf("p2"), peers())
  }

  @Test
  fun initialSnapshotKeepsItsMapBeforeTheEngineHasAState() {
    send(
        """{"State":0,"InitialStatus":{"BackendState":"NoState","Self":{"ID":"a","NodeID":1,"DNSName":"phone.a.ts.net."}}}""",
    )
    assertEquals("a", Notifier.netmap.value?.SelfNode?.StableID)
  }

  @Test
  fun snapshotNamesMatchBusNamesOutsideTheTailnet() {
    send(
        """{"InitialStatus":{"BackendState":"Running","CurrentTailnet":{"Name":"a","MagicDNSSuffix":"a.ts.net","MagicDNSEnabled":true},
          "Self":{"ID":"a","NodeID":1,"DNSName":"phone.a.ts.net."},
          "Peer":{"k":{"ID":"p2","NodeID":2,"PublicKey":"k","HostName":"nas","DNSName":"nas.other.ts.net."}}}}""",
    )
    val snapshot = Notifier.netmap.value!!.Peers!!.single()
    assertEquals("nas.other.ts.net", snapshot.ComputedName)
    assertEquals("nas.other.ts.net.", snapshot.Name)
    assertEquals("phone", Notifier.netmap.value!!.SelfNode.ComputedName)
  }
}
