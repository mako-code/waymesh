// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

// Subnet edits, the exit-node switch and TV Stop all replace the same AdvertiseRoutes list.
// Hold this across the fresh read and PATCH, including when two screens overlap.
internal val advertisedRouteEdits = Mutex()

// The local API normally times out after 30 seconds. A missing callback must not hold the
// editor or the shared lock indefinitely, or allow a late read to start a write.
internal suspend fun routePrefsRequest(
    start: ((Result<Ipn.Prefs>) -> Unit) -> Unit,
): Result<Ipn.Prefs> =
    withTimeoutOrNull(35_000L) { awaitSingleCallback(start) }
        ?: Result.failure(TimeoutException("Routing settings request timed out."))

internal suspend fun SubnetRoutingDataSource.currentRoutePrefs(
    scope: CoroutineScope,
): Result<Ipn.Prefs> {
  val before = prefs.value ?: return Result.failure(IllegalStateException("Missing preferences"))
  return routePrefsRequest { reloadPrefs(scope, it) }
      .mapCatching { fresh ->
        // Don't replace a newer list that arrived while the read was in flight.
        val now = prefs.value
        check(
            now != null &&
                before.ControlURL == now.ControlURL &&
                (now.AdvertiseRoutes == before.AdvertiseRoutes ||
                    now.AdvertiseRoutes == fresh.AdvertiseRoutes),
        ) {
          "Subnet routes changed. Try again."
        }
        fresh
      }
}

interface SubnetRoutingDataSource {
  val prefs: StateFlow<Ipn.Prefs?>

  fun editPrefs(
      scope: CoroutineScope,
      prefsOut: Ipn.MaskedPrefs,
      callback: (Result<Ipn.Prefs>) -> Unit,
  )

  fun reloadPrefs(
      scope: CoroutineScope,
      callback: (Result<Ipn.Prefs>) -> Unit,
  )
}

class SubnetRoutingDataSourceImpl : SubnetRoutingDataSource {
  override val prefs: StateFlow<Ipn.Prefs?> = Notifier.prefs

  override fun editPrefs(
      scope: CoroutineScope,
      prefsOut: Ipn.MaskedPrefs,
      callback: (Result<Ipn.Prefs>) -> Unit,
  ) {
    Client(scope).editPrefs(prefsOut, callback)
  }

  override fun reloadPrefs(
      scope: CoroutineScope,
      callback: (Result<Ipn.Prefs>) -> Unit,
  ) {
    Client(scope).prefs(callback)
  }
}
