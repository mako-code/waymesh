// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.util.AdvertisedRoutesHelper
import com.tailscale.ipn.ui.util.LoadingIndicator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun routeAllowed(p: RoutePreset, available: Set<String>) =
    (p.exit.isEmpty() || p.exit in available) &&
        (!p.include || p.packages.isNotEmpty()) &&
        p.packages.none { it.isBlank() }

internal fun RoutePreset.matches(p: Ipn.Prefs) =
    exit == p.activeExitNodeID.orEmpty() && dns == p.CorpDNS

internal fun currentRoute(name: String, prefs: Ipn.Prefs): RoutePreset {
  val app = App.get()
  return RoutePreset(
      name,
      prefs.activeExitNodeID.orEmpty(),
      prefs.CorpDNS,
      app.allowSelectedPackages(),
      app.selectedPackageNames().toSet() - app.builtInDisallowedPackageNames.toSet(),
  )
}

// Writes the exit node and DNS, then the app selection, and restores the previous
// settings when a step fails. Never restores over a different account. Returns a
// tools_* message; on tools_applied the caller restarts the VPN if packages changed.
internal suspend fun applyRoute(
    old: RoutePreset,
    next: RoutePreset,
    prefs: Ipn.Prefs,
    ready: () -> Boolean,
    sameAccount: suspend () -> Boolean,
    write: suspend (RoutePreset) -> Boolean,
    read: suspend () -> Ipn.Prefs?,
    savePackages: ((RoutePreset) -> Boolean)?,
): Int {
  val fail = R.string.tools_route_failed
  if (!next.matches(prefs) && !write(next)) {
    // Re-read after an ambiguous response.
    if (ready() && sameAccount()) {
      val observed = read() ?: return R.string.tools_review
      if (!old.matches(observed) && (!next.matches(observed) || !write(old)))
          return R.string.tools_review
    }
    return fail
  }
  if (!ready() || !sameAccount()) return R.string.tools_review
  if (savePackages != null && !runCatching { savePackages(next) }.getOrDefault(false)) {
    return if (savePackages(old) && sameAccount() && write(old)) fail else R.string.tools_review
  }
  return R.string.tools_applied
}

internal object RoutingProfiles {

  val busy = MutableStateFlow(false)
  val result = MutableStateFlow<Int?>(null)

  fun apply(owner: String, profile: RoutePreset? = null, exit: String = "") {
    if (!LoadingIndicator.tryStart()) return
    busy.value = true
    result.value = null
    App.get().applicationScope.launch {
      try {
        result.value =
            withTimeoutOrNull(20000) { applyChecked(owner, profile, exit) } ?: R.string.tools_review
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        result.value = R.string.tools_route_failed
      } finally {
        busy.value = false
        LoadingIndicator.stop()
      }
      val shown = result.value ?: return@launch
      delay(5000)
      result.compareAndSet(shown, null)
    }
  }

  private suspend fun applyChecked(owner: String, profile: RoutePreset?, exit: String): Int =
      coroutineScope {
        val app = App.get()
        val client = Client(this)
        val fail = R.string.tools_route_failed
        fun ready() =
            !MDMSettings.isMDMConfigured &&
                Notifier.state.value == Ipn.State.Running &&
                app.hasActiveVpn()
        if (!ready() || activeAccount() != owner) return@coroutineScope fail
        val prefs = awaitSingleCallback(client::prefs).getOrNull() ?: return@coroutineScope fail
        val old = currentRoute("", prefs)
        val next = profile ?: old.copy(exit = exit)
        val available =
            Notifier.netmap.value
                ?.Peers
                .orEmpty()
                .filter { it.isExitNode && it.Online == true }
                .map { it.StableID }
                .toSet()
        if (
            !routeAllowed(next, available) ||
                next.packages.any { it in app.builtInDisallowedPackageNames } ||
                AdvertisedRoutesHelper.exitNodeOnFromPrefs(prefs) ||
                !ready() ||
                activeAccount() != owner
        )
            return@coroutineScope fail
        if (
            next.include &&
                next.packages.none {
                  runCatching { app.packageManager.getApplicationInfo(it, 0) }.isSuccess
                }
        )
            return@coroutineScope fail
        suspend fun write(p: RoutePreset): Boolean {
          val mask =
              Ipn.MaskedPrefs().apply {
                ExitNodeID = p.exit
                if (profile != null) CorpDNS = p.dns
              }
          return awaitSingleCallback<Ipn.Prefs> { client.editPrefs(mask, it) }
              .getOrNull()
              ?.let { p.matches(it) } == true
        }
        val packages =
            profile != null && (old.packages != next.packages || old.include != next.include)
        val result =
            applyRoute(
                old,
                next,
                prefs,
                ::ready,
                { activeAccount() == owner },
                ::write,
                { awaitSingleCallback(client::prefs).getOrNull() },
                if (packages) { p -> app.saveProfilePackages(p.packages, p.include) } else null,
            )
        if (result == R.string.tools_applied) {
          if (packages) app.restartVPN()
          Everyday.log(Event.ROUTE)
        }
        result
      }
}
