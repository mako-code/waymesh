// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.net.ConnectivityManager
import com.tailscale.ipn.App
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.CONTROL_HOST
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.LOGIN_HOST
import com.tailscale.ipn.ui.model.isTailscaleControl
import com.tailscale.ipn.ui.notifier.Notifier
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

// Do not send queries to public Tailscale hosts for a custom control server.
// Only report what Android can observe. An empty answer doesn't identify a DNS provider.
internal fun loginDnsIssue(
    control: String,
    resolve: (String) -> Array<InetAddress>,
): LoginStatus? {
  if (!isTailscaleControl(control)) return null
  for (host in listOf(CONTROL_HOST, LOGIN_HOST)) {
    val usable =
        try {
          resolve(host).any { !it.isAnyLocalAddress && !it.isLoopbackAddress }
        } catch (_: UnknownHostException) {
          false
        }
    if (!usable) return if (host == CONTROL_HOST) LoginStatus.ControlDns else LoginStatus.LoginDns
  }
  return null
}

internal suspend fun diagnoseLogin(): LoginStatus? =
    withContext(Dispatchers.IO) {
      val network =
          App.get().getSystemService(ConnectivityManager::class.java)?.activeNetwork
              ?: return@withContext LoginStatus.Offline
      val server = Notifier.prefs.value?.ControlURL ?: return@withContext null
      try {
        loginDnsIssue(server, network::getAllByName)
      } catch (_: SecurityException) {
        null
      }
    }

// Use the engine's normal interactive endpoint so URL validation and expiry stay
// in the backend. Never launch, log or persist the raw URL from local status.
internal suspend fun CoroutineScope.recoverBrowserNotification(
    appScope: CoroutineScope = App.get().applicationScope,
    clientFor: (CoroutineScope) -> Client = { Client(it) },
    state: StateFlow<Ipn.State> = Notifier.state,
    pending: StateFlow<String?> = Notifier.browseToURL,
    tvLogin: TvAccountLogin? = null,
) {
  val owner = AccountMutations.state.value
  if (owner.busy) return
  val client = clientFor(this)
  val snapshot = awaitSingleCallback(client::loginStatus).getOrNull() ?: return
  if (
      snapshot.BackendState == "NeedsLogin" &&
          snapshot.AuthURL.isNotBlank() &&
          state.value == Ipn.State.NeedsLogin &&
          pending.value == null
  ) {
    // Both profiles can need login. Claim only the exact state that owned this status read,
    // and keep the interactive call alive if its URL ends the browser observer early.
    AccountMutations.start(appScope, owner, onSuccess = tvLogin?.onAccepted()) {
          coroutineScope { awaitSingleCallback(clientFor(this)::startLoginInteractive) }
        }
        ?.awaitAccountResult()
  }
}
