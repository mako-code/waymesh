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
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NetworkMapBoundaryTest {
  private val scope = CoroutineScope(Job() + Dispatchers.IO)
  private val logs = TSLog.libtailscaleWrapper
  private val appField =
      UninitializedApp::class.java.getDeclaredField("appInstance").apply { isAccessible = true }
  private val savedApp = appField.get(null)
  private val backendField =
      Notifier::class.java.getDeclaredField("app").apply { isAccessible = true }
  private var savedBackend: Any? = null
  private var backendInstalled = false
  private lateinit var bus: NotificationCallback

  @Before
  fun setUp() {
    TSLog.libtailscaleWrapper = mock()
    // Notifier reads the saved share inbox when it is created.
    val app = mock<App>()
    val prefs = mock<SharedPreferences>()
    whenever(app.getEncryptedPrefs()).thenReturn(prefs)
    appField.set(null, app)
    val backend = mock<libtailscale.Application>()
    whenever(backend.watchNotifications(any(), any())).thenReturn(mock())
    savedBackend = backendField.get(null)
    Notifier.setApp(backend)
    backendInstalled = true
    Notifier.start(scope)
    val callback = argumentCaptor<NotificationCallback>()
    verify(backend, timeout(5_000)).watchNotifications(any(), callback.capture())
    bus = callback.firstValue
  }

  @After
  fun tearDown() {
    try {
      if (::bus.isInitialized) send("""{"State":0}""")
    } finally {
      try {
        if (backendInstalled) {
          Notifier.stop()
          backendField.set(null, savedBackend)
        }
      } finally {
        scope.cancel()
        appField.set(null, savedApp)
        TSLog.libtailscaleWrapper = logs
      }
    }
  }

  private fun send(message: String) = bus.onNotify(message.toByteArray())

  private fun peers() = Notifier.netmap.value?.Peers?.map { it.StableID }

  private val self = """{"ID":1,"StableID":"a","Name":"phone.a.ts.net.","User":5}"""

  private fun node(id: Int) = """{"ID":$id,"StableID":"p$id","Name":"p$id.a.ts.net."}"""

  @Test
  fun startupFailureRemainsVisibleUntilTheBackendChanges() {
    send("""{"ErrMessage":"login rejected"}""")
    assertFalse(Notifier.startupFailed.value)
    send("""{"ErrMessage":"backend startup failed"}""")
    assertTrue(Notifier.startupFailed.value)
    Notifier.setApp(mock())
    assertFalse(Notifier.startupFailed.value)
  }

  @Test
  fun loginFinishedClearsThePendingUrlEvenWhenTheBatchIncludesAStaleUrl() {
    val previous = Notifier.browseToURL.value
    val url = "https://login.example.com/start"
    try {
      send("""{"BrowseToURL":"$url"}""")
      assertEquals(url, Notifier.browseToURL.value)
      send("""{"LoginFinished":{},"BrowseToURL":"$url"}""")
      assertNull(Notifier.browseToURL.value)
      send("""{"LoginFinished":null,"BrowseToURL":"$url"}""")
      assertEquals(url, Notifier.browseToURL.value)
      send("""{"BrowseToURL":"$url","LoginFinished":{"SessionID":"new"}}""")
      assertNull(Notifier.browseToURL.value)
    } finally {
      Notifier.browseToURL.value = previous
    }
  }

  @Test
  fun malformedNotificationsNeverLogTheirContents() {
    send("""{"State":"private-state","PeersRemoved":[7]}""")
    send("""{"private-truncated":""")
    val messages = argumentCaptor<String>()
    verify(TSLog.libtailscaleWrapper, atLeastOnce()).sendLog(any(), messages.capture())
    assertTrue(messages.allValues.any { it.contains("undecodable IPN bus field State") })
    assertTrue(messages.allValues.any { it.contains("failed to process IPN notification") })
    assertFalse(messages.allValues.any { it.contains("private-") })
  }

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
        """{"InitialStatus":{"Version":"1.106.5","BackendState":"Running","TUN":true,"HaveNodeKey":true,
          "CurrentTailnet":{"Name":"a","MagicDNSSuffix":"a.ts.net","MagicDNSEnabled":true},
          "ClientVersion":{"LatestVersion":"1.106.7","Notify":true},
          "Self":{"ID":"a","NodeID":1,"DNSName":"phone.a.ts.net.","CapMap":{"https://tailscale.com/cap/is-owner":null}},
          "Peer":{"k":{"ID":"p2","NodeID":2,"PublicKey":"k","HostName":"nas","DNSName":"nas.other.ts.net.",
            "UserID":7,"AltSharerUserID":8,"ShareeNode":true,"Relay":"fra","RxBytes":512,
            "TailscaleIPs":["100.64.0.2"],"PrimaryRoutes":["192.168.1.0/24"],"ExitNodeOption":true,
            "KeyExpiry":"2027-01-02T03:04:05Z"}}}}""",
    )
    val map = Notifier.netmap.value!!
    assertEquals("phone", map.SelfNode.ComputedName)
    assertTrue(map.hasCap("https://tailscale.com/cap/is-owner"))
    val snapshot = map.getPeer("p2")!!
    assertEquals(2L, snapshot.ID)
    assertEquals("nas.other.ts.net", snapshot.ComputedName)
    assertEquals("nas.other.ts.net (nas)", snapshot.ComputedNameWithHost)
    assertEquals("nas.other.ts.net.", snapshot.Name)
    assertEquals(7L, snapshot.User)
    assertEquals(8L, snapshot.Sharer)
    assertEquals(true, snapshot.Hostinfo.ShareeNode)
    assertTrue(snapshot.isExitNode)
    assertTrue("192.168.1.0/24" in snapshot.AllowedIPs!!)
    assertFalse(snapshot.keyDoesNotExpire)

    // A bad state forces fallback decoding. Go has already stripped .local from the display name.
    send(
        """{"State":"unknown","PeersChanged":[{"ID":2,"StableID":"p2","Name":"nas.other.ts.net.",
          "User":7,"Sharer":8,"AllowedIPs":["100.64.0.2/32"],"HomeDERP":4,
          "ComputedName":"nas.other.ts.net","ComputedNameWithHost":"nas.other.ts.net (vault)",
          "Hostinfo":{"IPNVersion":"1.106.7","OS":"linux","Distro":"debian","GoArch":"amd64",
            "Services":[{"Proto":"tcp","Port":443}],"Hostname":"vault.local","ShareeNode":true}}]}""",
    )
    val updated = Notifier.netmap.value!!.Peers!!.single()
    assertEquals(snapshot.StableID, updated.StableID)
    assertEquals(snapshot.ComputedName, updated.ComputedName)
    assertEquals("nas.other.ts.net (vault)", updated.ComputedNameWithHost)
    assertEquals("vault.local", updated.Hostinfo.Hostname)
    assertEquals(snapshot.Sharer, updated.Sharer)
    assertEquals(true, updated.Hostinfo.ShareeNode)
    assertFalse(updated.isExitNode)
    assertTrue(updated.keyDoesNotExpire)
  }
}
