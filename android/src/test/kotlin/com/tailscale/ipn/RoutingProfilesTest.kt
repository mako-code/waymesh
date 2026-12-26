// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.deepCopy
import com.tailscale.ipn.ui.view.forRoutePreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class RoutingProfilesTest {
  private val old = RoutePreset("", "", false, false, setOf("org.old"))
  private val next = RoutePreset("Travel", "exit", true, true, setOf("org.new"))

  private inner class Node(
      var prefs: Ipn.Prefs = Ipn.Prefs(ExitNodeID = "", CorpDNS = false),
      var packages: RoutePreset? = null,
      var account: String = "me",
  ) {
    // Writes that answer with an error, optionally after applying the change.
    var failingWrites = 0
    var applyFailingWrite = false
    var failingPackageSaves = 0
    var installed: RoutePreset? = null
    var refreshAccepted = true
    var readable = true
    var ready = true
    var duringAccountCheck: () -> Unit = {}
    var duringRead: () -> Unit = {}
    var duringWrite: () -> Unit = {}
    var ignoreAutomaticExit = false
    val writes = mutableListOf<Ipn.MaskedPrefs>()

    suspend fun apply(packagesChange: Boolean = true, target: RoutePreset = next) =
        applyRoute(
            old.copy(exit = prefs.activeExitNodeID.orEmpty(), dns = prefs.CorpDNS),
            target,
            prefs,
            ready = { ready },
            sameAccount = {
              yield()
              duringAccountCheck()
              account == "me"
            },
            write = { mask ->
              writes += mask
              val failed = failingWrites > 0
              if (failed) failingWrites--
              if (!failed || applyFailingWrite) {
                prefs =
                    prefs.copy().apply {
                      if (mask.CorpDNSSet == true) CorpDNS = mask.CorpDNS!!
                      // LocalBackend.adjustEditPrefsLocked clears these on an explicit exit edit.
                      if (mask.ExitNodeIDSet == true) {
                        ExitNodeID = mask.ExitNodeID
                        if (ExitNodeID.isNullOrEmpty()) InternalExitNodePrior = null
                        AutoExitNode = null
                      }
                      if (mask.AutoExitNodeSet == true && !ignoreAutomaticExit)
                          AutoExitNode = mask.AutoExitNode
                    }
              }
              duringWrite()
              prefs.takeUnless { failed }
            },
            read = {
              val observed = prefs.takeIf { readable }
              yield()
              duringRead()
              observed
            },
            savePackages =
                if (!packagesChange) null
                else
                    { p ->
                      if (failingPackageSaves > 0) {
                        installed = p // A reconnect read the pending preference edit.
                        failingPackageSaves--
                        false
                      } else {
                        packages = p
                        true
                      }
                    },
            refreshPackages = {
              if (refreshAccepted) installed = packages
              refreshAccepted
            },
        )

    fun assertOnlyInitialWrite() {
      val mask = writes.single()
      assertEquals(Ipn.MaskedPrefs(ExitNodeIDSet = true, CorpDNSSet = true), mask)
      assertEquals(next.exit, mask.ExitNodeID)
      assertEquals(next.dns, mask.CorpDNS)
    }
  }

  @Test
  fun lostReadinessDuringInitialAccountCheckPreventsEveryWrite() = runBlocking {
    val node = Node().apply { duringAccountCheck = { ready = false } }
    assertEquals(R.string.tools_route_failed, node.apply())
    assertTrue(node.writes.isEmpty())
    assertNull(node.packages)
  }

  @Test
  fun wrongAccountCannotApplyEvenAPackageOnlyChange() = runBlocking {
    val node = Node(account = "other")
    assertEquals(
        R.string.tools_route_failed,
        node.apply(target = next.copy(exit = "", dns = false)),
    )
    assertTrue(node.writes.isEmpty())
    assertNull(node.packages)
  }

  @Test
  fun lostReadinessAfterAConfirmedEditPreventsThePackageSave() = runBlocking {
    val node = Node().apply { duringWrite = { ready = false } }
    assertEquals(R.string.tools_review, node.apply())
    node.assertOnlyInitialWrite()
    assertNull(node.packages)
  }

  @Test
  fun successfulReplyWithRejectedDnsDoesNotCommitAppRules() = runBlocking {
    val node = Node().apply { duringWrite = { prefs = prefs.copy(CorpDNS = false) } }
    assertEquals(R.string.tools_route_failed, node.apply(target = next.copy(exit = "")))
    assertEquals(Ipn.MaskedPrefs(CorpDNSSet = true), node.writes.single())
    assertNull(node.packages)
  }

  @Test
  fun successAppliesRouteAndApps() = runBlocking {
    val node = Node()
    assertEquals(R.string.tools_applied, node.apply())
    assertTrue(next.matches(node.prefs))
    assertEquals(next, node.packages)
  }

  @Test
  fun rejectedWriteLeavesPreviousRoute() = runBlocking {
    val node = Node().apply { failingWrites = 1 }
    assertEquals(R.string.tools_route_failed, node.apply())
    assertTrue(old.matches(node.prefs))
    assertNull(node.packages)
  }

  @Test
  fun ambiguousWriteThatTookEffectIsRolledBack() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          applyFailingWrite = true
        }
    assertEquals(R.string.tools_route_failed, node.apply())
    assertTrue(old.matches(node.prefs))
  }

  @Test
  fun unreadableStateAfterAmbiguousWriteAsksForReview() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          applyFailingWrite = true
          readable = false
        }
    assertEquals(R.string.tools_review, node.apply())
  }

  @Test
  fun failedRollbackAsksForReview() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 2
          applyFailingWrite = true
        }
    assertEquals(R.string.tools_review, node.apply())
  }

  @Test
  fun anotherAccountIsNeverRolledBack() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          applyFailingWrite = true
          duringWrite = { account = "other" }
          duringRead = { fail("Read the replacement account") }
        }
    assertEquals(R.string.tools_review, node.apply())
    node.assertOnlyInitialWrite()
  }

  @Test
  fun unavailableTunnelAfterAmbiguousWriteAsksForReviewWithoutReading() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          duringWrite = { ready = false }
          duringRead = { fail("Unexpected read") }
        }
    assertEquals(R.string.tools_review, node.apply())
    node.assertOnlyInitialWrite()
  }

  @Test
  fun accountSwitchDuringVerificationPreventsRollback() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          applyFailingWrite = true
          duringRead = { account = "other" }
        }
    assertEquals(R.string.tools_review, node.apply())
    node.assertOnlyInitialWrite()
    assertNull(node.packages)
  }

  @Test
  fun losingReadinessDuringVerificationPreventsRollback() = runBlocking {
    val node =
        Node().apply {
          failingWrites = 1
          applyFailingWrite = true
          duringRead = { ready = false }
        }
    assertEquals(R.string.tools_review, node.apply())
    node.assertOnlyInitialWrite()
  }

  @Test
  fun failedPackageOnlyChangeLeavesPausedExitUntouched() = runBlocking {
    val paused = Ipn.Prefs(InternalExitNodePrior = "paused")
    val node = Node(paused).apply { failingPackageSaves = 1 }
    assertEquals(
        R.string.tools_route_failed,
        node.apply(target = next.copy(exit = "", dns = false)),
    )
    assertTrue(node.writes.isEmpty())
    assertEquals(paused, node.prefs)
    assertEquals(old, node.packages)
    assertEquals(old, node.installed)
  }

  @Test
  fun failedRefreshAfterPackageRollbackStillRestoresTheRoute() = runBlocking {
    val node =
        Node().apply {
          failingPackageSaves = 1
          refreshAccepted = false
        }
    assertEquals(R.string.tools_review, node.apply())
    assertTrue(old.matches(node.prefs))
    assertEquals(old, node.packages)
    assertEquals(next, node.installed)
  }

  @Test
  fun dnsOnlyChangeAndRollbackNeverMaskTheExit() = runBlocking {
    for (initial in
        listOf(
            Ipn.Prefs(InternalExitNodePrior = "paused"),
            Ipn.Prefs(ExitNodeID = "resolved", AutoExitNode = "any"),
        )) {
      val node = Node(initial).apply { failingPackageSaves = 1 }
      val target = next.copy(exit = initial.activeExitNodeID.orEmpty())
      assertEquals(R.string.tools_route_failed, node.apply(target = target))
      assertEquals(listOf(true, false), node.writes.map { it.CorpDNS })
      node.writes.forEach { assertEquals(Ipn.MaskedPrefs(CorpDNSSet = true), it) }
      assertEquals(initial, node.prefs)
    }
  }

  @Test
  fun exitRollbackRestoresTheAutomaticExpressionWithoutTouchingDns() = runBlocking {
    val initial = Ipn.Prefs(ExitNodeID = "resolved", AutoExitNode = "any")
    val node = Node(initial).apply { failingPackageSaves = 1 }
    assertEquals(R.string.tools_route_failed, node.apply(target = next.copy(dns = false)))
    assertEquals(initial, node.prefs)
    assertEquals(Ipn.MaskedPrefs(ExitNodeIDSet = true), node.writes.first())
    val restore = node.writes.last()
    assertEquals(Ipn.MaskedPrefs(ExitNodeIDSet = true, AutoExitNodeSet = true), restore)
    assertEquals("resolved", restore.ExitNodeID)
    assertEquals("any", restore.AutoExitNode)
  }

  @Test
  fun restoringOnlyThePeerWithoutTheAutomaticExpressionAsksForReview() = runBlocking {
    val node =
        Node(Ipn.Prefs(ExitNodeID = "resolved", AutoExitNode = "any")).apply {
          failingWrites = 1
          applyFailingWrite = true
          ignoreAutomaticExit = true
        }
    assertEquals(R.string.tools_review, node.apply())
    assertEquals("resolved", node.prefs.activeExitNodeID)
    assertNull(node.prefs.AutoExitNode)
  }

  @Test
  fun losingThePausedExitDuringRollbackAsksForReview() = runBlocking {
    val node = Node(Ipn.Prefs(InternalExitNodePrior = "paused")).apply { failingPackageSaves = 1 }
    assertEquals(R.string.tools_review, node.apply())
    assertNull(node.prefs.activeExitNodeID)
    assertNull(node.prefs.selectedExitNodeID)
  }

  @Test
  fun automaticExpressionSurvivesPrefsDecodingAndCopyingTheWriteMask() {
    val prefs = Json.decodeFromString<Ipn.Prefs>("""{"AutoExitNode":"any"}""")
    val mask =
        Ipn.MaskedPrefs().apply {
          AutoExitNode = prefs.AutoExitNode
          ExitNodeAllowLANAccess = false
        }
    assertEquals(
        Json.parseToJsonElement(
            """{"AutoExitNode":"any","AutoExitNodeSet":true,
               "ExitNodeAllowLANAccess":false,"ExitNodeAllowLANAccessSet":true}""",
        ),
        Json.parseToJsonElement(Json.encodeToString(mask.deepCopy())),
    )
    assertEquals("{}", Json.encodeToString(Ipn.MaskedPrefs().deepCopy()))
  }

  @Test
  fun failedAppSaveRestoresRouteAndApps() = runBlocking {
    val node = Node().apply { failingPackageSaves = 1 }
    assertEquals(R.string.tools_route_failed, node.apply())
    assertTrue(old.matches(node.prefs))
    assertEquals(old, node.packages)
  }

  @Test
  fun failedAppRestoreAsksForReview() = runBlocking {
    val node = Node().apply { failingPackageSaves = 2 }
    assertEquals(R.string.tools_review, node.apply())
  }

  @Test
  fun routeOnlyChangeSkipsAppSelection() = runBlocking {
    val node = Node()
    assertEquals(R.string.tools_applied, node.apply(packagesChange = false))
    assertNull(node.packages)
  }

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun identicalResultsEachStayVisibleForFiveSeconds() = runTest {
    RoutingProfiles.showResult(this, R.string.tools_applied)
    advanceTimeBy(3000)
    RoutingProfiles.showResult(this, R.string.tools_applied)
    advanceTimeBy(4999)
    assertEquals(R.string.tools_applied, RoutingProfiles.result.value?.message)
    advanceTimeBy(1)
    runCurrent()
    assertNull(RoutingProfiles.result.value)
  }

  @Test
  fun unresolvedAutomaticExitCannotBeSavedAsAPreset() {
    assertNull(null.forRoutePreset())
    assertNull(Ipn.Prefs(ExitNodeID = "auto:any").forRoutePreset())
    for (prefs in listOf(Ipn.Prefs(), Ipn.Prefs(ExitNodeID = "exit"))) {
      assertSame(prefs, prefs.forRoutePreset())
    }
  }
}
