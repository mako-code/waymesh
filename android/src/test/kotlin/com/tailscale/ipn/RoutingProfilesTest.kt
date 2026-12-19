// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.runBlocking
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
    var readable = true
    val writes = mutableListOf<RoutePreset>()

    suspend fun apply(packagesChange: Boolean = true) =
        applyRoute(
            old,
            next,
            prefs,
            ready = { true },
            sameAccount = { account == "me" },
            write = { p ->
              writes += p
              if (failingWrites > 0) {
                failingWrites--
                if (applyFailingWrite) prefs = prefs.copy(ExitNodeID = p.exit, CorpDNS = p.dns)
                false
              } else {
                prefs = prefs.copy(ExitNodeID = p.exit, CorpDNS = p.dns)
                true
              }
            },
            read = { if (readable) prefs else null },
            savePackages =
                if (!packagesChange) null
                else
                    { p ->
                      if (failingPackageSaves > 0) {
                        failingPackageSaves--
                        false
                      } else {
                        packages = p
                        true
                      }
                    },
        )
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
          account = "other"
        }
    assertEquals(R.string.tools_route_failed, node.apply())
    assertEquals(listOf(next), node.writes)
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
}
