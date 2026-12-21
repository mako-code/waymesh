// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

interface UserSwitcherDataSource {
  val state: StateFlow<Ipn.State>
  val netmap: StateFlow<Netmap.NetworkMap?>

  fun loadProfiles(
      scope: CoroutineScope,
      onProfiles: (Result<List<IpnLocal.LoginProfile>>) -> Unit,
      onCurrentProfile: (Result<IpnLocal.LoginProfile>) -> Unit,
  )

  fun logout(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit)

  fun switchProfile(
      scope: CoroutineScope,
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  )

  fun addProfile(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit)

  fun deleteProfile(
      scope: CoroutineScope,
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  )

  fun startVPN()
}

class UserSwitcherDataSourceImpl : UserSwitcherDataSource {
  private val tag = "AndroidUserSwitcherDataSource"

  override val state = Notifier.state
  override val netmap = Notifier.netmap

  override fun loadProfiles(
      scope: CoroutineScope,
      onProfiles: (Result<List<IpnLocal.LoginProfile>>) -> Unit,
      onCurrentProfile: (Result<IpnLocal.LoginProfile>) -> Unit,
  ) {
    val client = Client(scope)
    client.profiles(onProfiles)
    client.currentProfile(onCurrentProfile)
  }

  override fun logout(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit) {
    val app = App.get()
    app.applicationScope.launch {
      val client = Client(this)
      val result =
          logoutAfterDisconnect(
              state,
              app.getAppScopedViewModel().vpnActive,
              currentProfile = {
                awaitSingleCallback<IpnLocal.LoginProfile>(client::currentProfile).map { it.ID }
              },
              pause = {
                awaitSingleCallback<Ipn.Prefs> { done ->
                      client.editPrefs(Ipn.MaskedPrefs().apply { WantRunning = false }, done)
                    }
                    .map { it.WantRunning }
              },
              logout = { awaitSingleCallback(client::logout) },
          )
      result.onFailure { TSLog.e(tag, "Logout failed: ${it.message}") }
      scope.launch { completionHandler(result) }
    }
  }

  override fun switchProfile(
      scope: CoroutineScope,
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    val app = App.get()
    val reconnect =
        reconnectAfterSwitch(
            state.value,
            app.getAppScopedViewModel().vpnActive.value || app.tunnelRequested.value,
        )
    val keepOff = keepOffAfterSwitch(state.value, reconnect, Everyday.held())
    // Finish the pause/switch pair if the user leaves this screen mid-request.
    // Only the UI callback belongs to the screen.
    val client = Client(app.applicationScope)
    client.editPrefs(Ipn.MaskedPrefs().apply { WantRunning = false }) { result ->
      result
          .onSuccess {
            client.switchProfile(profile) { switched ->
              if (reconnect) startVPN()
              if (keepOff && switched.isSuccess) {
                // An account left through Add account is still saved as connected. Pause it before
                // Home opens, because Home connects a running account.
                client.editPrefs(Ipn.MaskedPrefs().apply { WantRunning = false }) { paused ->
                  paused.onFailure { TSLog.e(tag, "Failed to keep the VPN off after a switch") }
                  scope.launch { completionHandler(switched) }
                }
              } else scope.launch { completionHandler(switched) }
            }
          }
          .onFailure {
            TSLog.e(tag, "Failed to pause VPN for account change")
            scope.launch { completionHandler(Result.failure(it)) }
          }
    }
  }

  override fun addProfile(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit) {
    Client(scope).addProfile(completionHandler)
  }

  override fun deleteProfile(
      scope: CoroutineScope,
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    val client = Client(scope)
    deleteInactiveProfile(
        profile.ID,
        client::currentProfile,
        { client.deleteProfile(profile, it) },
        completionHandler,
    )
  }

  override fun startVPN() {
    UninitializedApp.get().startVPN()
  }
}

// The engine can run without a tunnel while another VPN is active. Switching accounts must not take
// over from that VPN.
internal fun reconnectAfterSwitch(state: Ipn.State, ownTunnel: Boolean): Boolean =
    ownTunnel && (state == Ipn.State.Running || state == Ipn.State.Starting)

// Leaving an unfinished sign-in is not a disconnect, so the previous account may come back on.
internal fun keepOffAfterSwitch(state: Ipn.State, reconnect: Boolean, held: Boolean): Boolean =
    !reconnect && (state == Ipn.State.Stopped || held)

// Deleting the current profile would disconnect the VPN. The screen can be out of date,
// so ask the engine which profile is current.
internal fun deleteInactiveProfile(
    id: String,
    currentProfile: ((Result<IpnLocal.LoginProfile>) -> Unit) -> Unit,
    delete: ((Result<String>) -> Unit) -> Unit,
    completionHandler: (Result<String>) -> Unit,
) = currentProfile { current ->
  current
      .onFailure { completionHandler(Result.failure(it)) }
      .onSuccess {
        if (it.ID == id)
            completionHandler(Result.failure(IllegalStateException("Account is in use")))
        else delete(completionHandler)
      }
}

// The backend publishes Stopped before engine reconfiguration finishes. Wait for
// both the preference reply and Android's descriptor release before revoking
// the node key. A direct logout is still valid for inactive or expired accounts.
internal suspend fun logoutAfterDisconnect(
    state: StateFlow<Ipn.State>,
    vpnActive: StateFlow<Boolean>,
    currentProfile: suspend () -> Result<String>,
    pause: suspend () -> Result<Boolean>,
    logout: suspend () -> Result<String>,
): Result<String> {
  fun idle(session: Ipn.State, active: Boolean) =
      !active &&
          session != Ipn.State.Running &&
          session != Ipn.State.Starting &&
          session != Ipn.State.Stopping

  if (idle(state.value, vpnActive.value)) return logout()

  val owner =
      currentProfile().getOrElse {
        return Result.failure(it)
      }
  if (owner.isBlank()) return Result.failure(IllegalStateException("No active account"))
  val wantRunning =
      pause().getOrElse {
        return Result.failure(it)
      }
  if (wantRunning) return Result.failure(IllegalStateException("VPN stop rejected"))
  if (withTimeoutOrNull(5_000) { combine(state, vpnActive, ::idle).first { it } } == null)
      return Result.failure(IllegalStateException("VPN did not close before logout"))

  val current =
      currentProfile().getOrElse {
        return Result.failure(it)
      }
  if (current != owner || !idle(state.value, vpnActive.value))
      return Result.failure(IllegalStateException("Session changed during logout"))
  return logout()
}
