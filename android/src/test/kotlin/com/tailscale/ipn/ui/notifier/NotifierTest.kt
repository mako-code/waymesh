// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import android.util.Log
import com.tailscale.ipn.ui.model.Ipn.Notify
import com.tailscale.ipn.ui.model.Ipn.PeerPatch
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.util.TSLog
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.mock

class NotifierTest {
  @Test
  fun repeatedPatchesMergeFieldsWithoutRetainingStaleKeysOrCapabilities() {
    val old =
        Tailcfg.Node(
            ID = 1,
            Key = "old",
            KeyExpiry = "2026-03-01T10:00:00Z",
            Capabilities = listOf("https://tailscale.com/cap/is-admin"),
            Online = true,
        )
    val changes =
        Json { ignoreUnknownKeys = true }
            .decodeFromString<Notify>(
                """{"PeerChangedPatch":[
          {"NodeID":1,"Key":"first","Online":true,"KeyExpiry":"2027-01-02T03:04:05Z"},
          {"NodeID":1,"Online":false,"CapMap":{"new-cap":null}},
          {"NodeID":1,"Key":"last","DERPRegion":9}
        ]}""",
            )
            .PeerChangedPatch!!
    val updated = applyPeerPatches(listOf(old), changes)
    val peer = updated.single()
    assertEquals("last", peer.Key)
    assertEquals("2027-01-02T03:04:05Z", peer.KeyExpiry)
    assertEquals(false, peer.Online)
    assertEquals(setOf("new-cap"), peer.CapMap?.keys)
    assertFalse(peer.isAdmin)
    assertTrue(old.isAdmin)
    assertSame(updated, applyPeerPatches(updated, changes))
    val cleared = applyPeerPatches(updated, listOf(PeerPatch(1, CapMap = emptyMap())))
    assertTrue(cleared.single().CapMap!!.isEmpty())
  }

  @Test
  fun repeatedPatchesThatCancelOutKeepTheOriginalList() {
    val peers = listOf(Tailcfg.Node(ID = 1, Key = "old", Online = false))
    assertSame(
        peers,
        applyPeerPatches(
            peers,
            listOf(
                PeerPatch(1, Key = "new", Online = true),
                PeerPatch(1, Key = "old", Online = false),
                PeerPatch(1),
            ),
        ),
    )
    assertEquals("new", applyPeerPatches(peers, listOf(PeerPatch(1, Key = "new"))).single().Key)
    assertEquals(
        "0001-01-01T00:00:00Z",
        applyPeerPatches(
                peers,
                listOf(PeerPatch(1, KeyExpiry = "0001-01-01T00:00:00Z")),
            )
            .single()
            .KeyExpiry,
    )
  }

  @Test
  fun compactUpdatesPreserveIdentityAndDistinguishFalseFromMissing() {
    val decoder = Json { ignoreUnknownKeys = true }
    val notification =
        decoder.decodeFromString<Notify>(
            """{"PeerChangedPatch":[{"NodeID":2,"Online":false,"DERPRegion":4},{"NodeID":3,"LastSeen":"2026-03-01T10:00:00Z"}]}""",
        )
    assertTrue(notification.hasNetworkMapChanges())
    val peers = (1L..4L).map { Tailcfg.Node(ID = it, StableID = "device-$it", Online = true) }
    val updated = applyPeerPatches(peers, notification.PeerChangedPatch!!)
    assertEquals(peers[1].copy(Online = false), updated[1])
    assertEquals(peers[2].copy(LastSeen = "2026-03-01T10:00:00Z"), updated[2])
    assertSame(peers.first(), updated.first())
    assertSame(peers.last(), updated.last())
    assertEquals(true, peers[1].Online)
    assertSame(updated, applyPeerPatches(updated, notification.PeerChangedPatch!!))
  }

  @Test
  fun derpOnlyAndUnknownPeerUpdatesDoNotRebuildTheList() {
    val peers = listOf(Tailcfg.Node(ID = 1, StableID = "phone", Online = true))
    assertSame(peers, applyPeerPatches(peers, listOf(PeerPatch(1))))
    assertSame(peers, applyPeerPatches(peers, listOf(PeerPatch(2, false))))
    assertSame(peers, applyPeerPatches(peers, listOf(PeerPatch(1, true))))
    assertEquals(false, applyPeerPatches(peers, listOf(PeerPatch(1, false))).single().Online)
  }

  @Test
  fun compactAndExpandedPeerUpdatesProduceTheSameAndroidNodes() {
    val self = Tailcfg.Node(ID = 1, StableID = "self")
    val old =
        Tailcfg.Node(ID = 2, StableID = "phone", Online = true, Endpoints = listOf("127.0.0.1:123"))
    val other = Tailcfg.Node(ID = 3, StableID = "pc")
    val base = listOf(old, other)
    val endpoint = listOf("[::1]:234")
    val replacement = old.copy(Endpoints = endpoint)
    val seen = "2026-03-01T10:00:00Z"
    assertEquals(
        mergeDeviceUpdates(self, base, listOf(replacement)),
        applyPeerPatches(base, listOf(PeerPatch(2, Endpoints = endpoint))),
    )
    assertEquals(
        mergeDeviceUpdates(self, base, listOf(replacement.copy(Online = false, LastSeen = seen))),
        applyPeerPatches(
            base,
            listOf(PeerPatch(2, Online = false, LastSeen = seen, Endpoints = endpoint)),
        ),
    )
  }

  @Test
  fun smallDeltaOnLargeTailnetPreservesOtherPeersAndOrder() {
    val self = Tailcfg.Node(ID = 1L, StableID = "self")
    val peers = (2L..10001L).map { Tailcfg.Node(ID = it, StableID = "device-$it") }
    val last = peers.last().copy(Online = true)
    val updated = mergeDeviceUpdates(self, peers, listOf(last))
    assertEquals(10000, updated.size)
    assertEquals(last, updated.last())
    assertTrue((0 until updated.lastIndex).all { peers[it] === updated[it] })
  }

  @Test
  fun newIdentityReplacesStalePeerWithoutDuplicatingThePhone() {
    val self = Tailcfg.Node(ID = 1, StableID = "self")
    val previous = Tailcfg.Node(ID = 2, StableID = "pc")
    val other = Tailcfg.Node(ID = 3, StableID = "nas")
    val update = previous.copy(ID = 4)
    val latest = update.copy(Online = true)
    val merged = mergeDeviceUpdates(self, listOf(previous, other), listOf(update, self, latest))
    assertEquals(listOf(other, latest), merged)
    assertEquals(
        listOf(latest),
        mergeDeviceUpdates(self, emptyList(), listOf(previous, update, latest)),
    )
  }

  @Test
  fun undecodableFieldKeepsTheRestOfTheMessage() {
    val log = Mockito.mockStatic(Log::class.java)
    val wrapper = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock()
    try {
      val decoder = Json { ignoreUnknownKeys = true }
      fun decode(severity: String) =
          decoder.decodeNotify(
              """{"State":6,"BackendLogId":"backend","LocalTCPPort":41112,
                "ClientVersion":{"LatestVersion":"1.106.7","Notify":true},
                "Health":{"Warnings":{"dns":{"WarnableCode":"dns","Severity":"$severity",
                  "Title":"DNS","Text":"Resolver unavailable","BrokenSince":"2026-03-01T10:00:00Z",
                  "Args":{"server":"100.100.100.100"},"DependsOn":["warming-up"],"ETag":"v1"}}},
                "PeersRemoved":[7]}"""
                  .toByteArray(),
          )

      val warning = decode("medium").Health!!.Warnings!!["dns"]!!
      assertEquals("dns: DNS\nResolver unavailable", warning.clipboardText)
      assertTrue(warning.hiddenByDependencies(setOf("warming-up")))

      val notify = decode("critical")
      assertEquals(6, notify.State)
      assertEquals(listOf(7L), notify.PeersRemoved)
      assertNull(notify.Health)
    } finally {
      TSLog.libtailscaleWrapper = wrapper
      log.close()
    }
  }

  @Test
  fun unrelatedNotificationsDoNotRequireNetmapUpdate() {
    assertFalse(Notify().hasNetworkMapChanges())
    assertFalse(Notify(State = 5).hasNetworkMapChanges())
  }

  @Test
  fun peerChangesRequireNetmapUpdate() {
    assertTrue(Notify(PeersRemoved = listOf(123L)).hasNetworkMapChanges())
    assertTrue(Notify(PeersChanged = listOf(Tailcfg.Node())).hasNetworkMapChanges())
  }

  @Test
  fun selfChangeRequiresNetmapUpdate() {
    assertTrue(Notify(SelfChange = Tailcfg.Node()).hasNetworkMapChanges())
  }

  @Test
  fun initialStatusRequiresNetmapUpdate() {
    assertTrue(Notify(InitialStatus = IpnState.Status()).hasNetworkMapChanges())
  }

  @Test
  fun userProfilesRequireNetmapUpdate() {
    assertTrue(Notify(UserProfiles = mapOf("123" to Tailcfg.UserProfile())).hasNetworkMapChanges())
  }

  @Test
  fun emptyPeerChangesDoNotRequireNetmapUpdate() {
    assertFalse(Notify(PeersChanged = emptyList()).hasNetworkMapChanges())
    assertFalse(Notify(PeersRemoved = emptyList()).hasNetworkMapChanges())
  }

  @Test
  fun initialStatusReplacesPreviousSelfWithoutSelfChange() {
    val previous = SelfNodeUpdate(revision = 7, stableID = "A")
    val notify = Notify(InitialStatus = IpnState.Status(Self = IpnState.PeerStatus(ID = "B")))

    assertEquals(
        SelfNodeUpdate(revision = 8, stableID = "B"),
        notify.nextSelfNodeUpdate(previous),
    )
  }

  @Test
  fun loggedOutInitialStatusPublishesExplicitMissingSelf() {
    val previous = SelfNodeUpdate(revision = 7, stableID = "A")
    // The engine sends a zero-value Self while logged out, never a null one.
    val notify = Json {
      ignoreUnknownKeys = true
    }
        .decodeFromString<Notify>(
            """{"InitialStatus":{"BackendState":"NeedsLogin","Self":{"ID":"","PublicKey":"nodekey:0000000000000000000000000000000000000000000000000000000000000000","HostName":"","UserID":0,"Online":false}}}""",
        )

    // A non-null update with a null identity clears downstream caches.
    assertEquals(
        SelfNodeUpdate(revision = 8, stableID = null),
        notify.nextSelfNodeUpdate(previous),
    )
  }

  @Test
  fun identicalSelfChangesStillAdvanceRevision() {
    val notify = Notify(SelfChange = Tailcfg.Node(StableID = "A"))

    val first = notify.nextSelfNodeUpdate(null)
    val second = notify.nextSelfNodeUpdate(first)

    assertEquals(SelfNodeUpdate(revision = 1, stableID = "A"), first)
    assertEquals(SelfNodeUpdate(revision = 2, stableID = "A"), second)
  }

  @Test
  fun unrelatedNotificationPreservesPreviousUpdate() {
    val previous = SelfNodeUpdate(revision = 7, stableID = "A")

    assertSame(previous, Notify().nextSelfNodeUpdate(previous))
  }
}
