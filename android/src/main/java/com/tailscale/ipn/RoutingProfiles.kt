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
  val rules = app.selectedAppRules()
  return RoutePreset(
      name,
      prefs.activeExitNodeID.orEmpty(),
      prefs.CorpDNS,
      rules.include,
      rules.packages - app.builtInDisallowedPackageNames.toSet(),
  )
}

// Writes the exit node and DNS, then the app selection, and restores the previous
// settings when a step fails. Never restores over a different account. Returns a
// tools_* message. Check the installed rules after either a save or a rollback.
internal suspend fun applyRoute(
    old: RoutePreset,
    next: RoutePreset,
    prefs: Ipn.Prefs,
    ready: () -> Boolean,
    sameAccount: suspend () -> Boolean,
    write: suspend (Ipn.MaskedPrefs) -> Ipn.Prefs?,
    read: suspend () -> Ipn.Prefs?,
    savePackages: ((RoutePreset) -> Boolean)?,
    refreshPackages: (() -> Boolean)?,
): Int {
  val fail = R.string.tools_route_failed
  val changeExit = next.exit != prefs.activeExitNodeID.orEmpty()
  val changeDns = next.dns != prefs.CorpDNS

  // An explicit exit edit disables automatic selection. An empty ID also forgets the paused peer.
  fun mask(route: RoutePreset, automatic: String? = null) =
      Ipn.MaskedPrefs().apply {
        if (changeExit) {
          ExitNodeID = route.exit
          if (!automatic.isNullOrEmpty()) AutoExitNode = automatic
        }
        if (changeDns) CorpDNS = route.dns
      }

  // LocalAPI cannot set InternalExitNodePrior directly. Check it before promising a full rollback.
  fun restored(observed: Ipn.Prefs) =
      old.matches(observed) &&
          observed.selectedExitNodeID == prefs.selectedExitNodeID &&
          observed.AutoExitNode.orEmpty() == prefs.AutoExitNode.orEmpty()

  suspend fun restorePrefs() = write(mask(old, prefs.AutoExitNode))?.let(::restored) == true

  // Looking up the active account can itself suspend while the tunnel changes.
  suspend fun canContinue() = ready() && sameAccount() && ready()

  if (!canContinue()) return fail
  val changePrefs = changeExit || changeDns
  if (changePrefs) {
    val applied = write(mask(next))
    if (!canContinue()) return R.string.tools_review
    if (applied == null || !next.matches(applied)) {
      // Both the read and any rollback target whichever account is current at that point.
      val observed = read() ?: return R.string.tools_review
      if (!canContinue()) return R.string.tools_review
      if (!restored(observed) && (!next.matches(observed) || !restorePrefs()))
          return R.string.tools_review
      return fail
    }
  }
  if (savePackages != null && !runCatching { savePackages(next) }.getOrDefault(false)) {
    val appsRestored = runCatching { savePackages(old) }.getOrDefault(false)
    // A reconnect may have read the in-memory edit before commit() failed.
    val refreshed = refreshPackages?.invoke() != false
    return if (appsRestored && canContinue() && (!changePrefs || restorePrefs()) && refreshed) fail
    else R.string.tools_review
  }
  if (refreshPackages?.invoke() == false) return R.string.tools_review
  return R.string.tools_applied
}

internal object RoutingProfiles {

  // Each operation has its own identity, even when two messages have the same resource ID.
  class Result(val message: Int)

  val busy = MutableStateFlow(false)
  val result = MutableStateFlow<Result?>(null)

  internal fun showResult(scope: CoroutineScope, message: Int) {
    val shown = Result(message)
    result.value = shown
    scope.launch {
      delay(5000)
      result.compareAndSet(shown, null)
    }
  }

  fun apply(owner: String, profile: RoutePreset? = null, exit: String = "") {
    if (!LoadingIndicator.tryStart()) return
    busy.value = true
    result.value = null
    App.get().applicationScope.launch {
      try {
        val message =
            withTimeoutOrNull(20000) { applyChecked(owner, profile, exit) } ?: R.string.tools_review
        showResult(this, message)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        showResult(this, R.string.tools_route_failed)
      } finally {
        busy.value = false
        LoadingIndicator.stop()
      }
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
                AdvertisedRoutesHelper.exitNodeOnFromPrefs(prefs)
        )
            return@coroutineScope fail
        if (
            next.include &&
                next.packages.none {
                  runCatching { app.packageManager.getApplicationInfo(it, 0) }.isSuccess
                }
        )
            return@coroutineScope fail
        val packages =
            profile != null && (old.packages != next.packages || old.include != next.include)
        val result =
            applyRoute(
                old,
                next,
                prefs,
                ::ready,
                { activeAccount() == owner },
                { mask ->
                  awaitSingleCallback<Ipn.Prefs> { client.editPrefs(mask, it) }.getOrNull()
                },
                { awaitSingleCallback(client::prefs).getOrNull() },
                if (packages) { p -> app.saveProfilePackages(p.packages, p.include) } else null,
                if (profile != null) app::refreshAppRulesIfNeeded else null,
            )
        if (result == R.string.tools_applied) Everyday.log(Event.ROUTE)
        result
      }
}
