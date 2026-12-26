// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.mdm.MDMSettings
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
  val prefs: StateFlow<Ipn.Prefs?>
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
}

class UserSwitcherDataSourceImpl : UserSwitcherDataSource {
  private val tag = "AndroidUserSwitcherDataSource"

  override val state = Notifier.state
  override val prefs = Notifier.prefs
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
              pause = app::pauseForAccountChange,
              startPending = app.tunnelRequested.value,
              logout = {
                awaitSingleCallback(client::logout).onSuccess { app.retireAccountRecovery() }
              },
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
    val session = state.value
    val reconnect =
        reconnectAfterSwitch(
            session,
            app.getAppScopedViewModel().vpnActive.value || app.tunnelRequested.value,
        )
    // Finish the pause/switch pair if the user leaves this screen mid-request.
    // Only the UI callback belongs to the screen.
    app.applicationScope.launch {
      val client = Client(this)
      val result =
          switchAfterPause(
              pause = app::pauseForAccountChange,
              switch = { awaitSingleCallback { client.switchProfile(profile, it) } },
              destinationIsCurrent = {
                awaitSingleCallback(client::currentProfile).getOrNull()?.let { it.ID == profile.ID }
              },
              // The service checks the hold and pause again when Android delivers the start.
              reconnect = if (reconnect) ({ app.startAutomaticVPN() }) else null,
              keepOff = { keepOffAfterSwitch(session, Everyday.held(), Everyday.paused()) },
              retireRecovery = app::retireAccountRecovery,
          )
      result.onFailure { TSLog.e(tag, "Account switch: ${it.message}") }
      scope.launch { completionHandler(result) }
    }
  }

  override fun addProfile(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit) {
    Client(scope).addProfile { result ->
      result.onSuccess { App.get().retireAccountRecovery() }
      completionHandler(result)
    }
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
        { MDMSettings.isMDMConfigured },
        { client.deleteProfile(profile, it) },
        completionHandler,
    )
  }
}

private suspend fun pauseFailure(pause: suspend () -> Result<Boolean>): Throwable? {
  val wantRunning =
      pause().getOrElse {
        return it
      }
  return if (wantRunning) IllegalStateException("VPN stop rejected") else null
}

internal class SwitchedProfileVpnFailure(val reconnect: Boolean, cause: Throwable? = null) :
    IllegalStateException("Account switched but VPN state could not be restored", cause)

internal class IncompleteProfileSwitch(cause: Throwable) :
    IllegalStateException("Account switched but backend setup was not confirmed", cause)

internal suspend fun switchAfterPause(
    pause: suspend () -> Result<Boolean>,
    switch: suspend () -> Result<String>,
    destinationIsCurrent: suspend () -> Boolean?,
    reconnect: (() -> Boolean)?,
    keepOff: () -> Boolean,
    retireRecovery: () -> Unit,
): Result<String> {
  pauseFailure(pause)?.let {
    return Result.failure(it)
  }
  val switched = switch()
  // Go installs the profile before resetting the backend. A failed reset or lost
  // response can therefore leave the destination's saved WantRunning in effect.
  val error = switched.exceptionOrNull()
  val switchedToDestination = if (error == null) true else destinationIsCurrent()
  // Capture a pause that arrived during either request before invalidating its deadline.
  val stayOff = keepOff()
  if (switchedToDestination != false) retireRecovery()
  // When neither reply arrived, we can't safely start either account. Still honour a stop.
  if (switchedToDestination == null) {
    if (stayOff)
        pauseFailure(pause)?.let {
          return Result.failure(it)
        }
    return switched
  }
  val accepted = if (stayOff) null else reconnect?.invoke()
  if (!switchedToDestination) return switched
  if (accepted == false) return Result.failure(SwitchedProfileVpnFailure(reconnect = true))
  // The destination may be saved as connected. Home would reconnect it immediately.
  if (stayOff) {
    pauseFailure(pause)?.let {
      return Result.failure(SwitchedProfileVpnFailure(reconnect = false, cause = it))
    }
  }
  return if (error == null) switched else Result.failure(IncompleteProfileSwitch(error))
}

// The engine can run without a tunnel while another VPN is active. Switching accounts must not take
// over from that VPN.
internal fun reconnectAfterSwitch(state: Ipn.State, ownTunnel: Boolean): Boolean =
    ownTunnel && (state == Ipn.State.Running || state == Ipn.State.Starting)

// Leaving an unfinished sign-in is not a disconnect, so the previous account may come back on.
internal fun keepOffAfterSwitch(state: Ipn.State, held: Boolean, paused: Boolean): Boolean =
    state == Ipn.State.Stopped || held || paused

// Deleting the current profile would disconnect the VPN. The screen can be out of date,
// so ask the engine which profile is current.
internal fun deleteInactiveProfile(
    id: String,
    currentProfile: ((Result<IpnLocal.LoginProfile>) -> Unit) -> Unit,
    managed: () -> Boolean,
    delete: ((Result<String>) -> Unit) -> Unit,
    completionHandler: (Result<String>) -> Unit,
) = currentProfile { current ->
  current
      .onFailure { completionHandler(Result.failure(it)) }
      .onSuccess {
        when {
          it.ID == id ->
              completionHandler(Result.failure(IllegalStateException("Account is in use")))
          managed() -> completionHandler(Result.failure(IllegalStateException("Managed device")))
          else -> delete(completionHandler)
        }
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
    startPending: Boolean = false,
    logout: suspend () -> Result<String>,
): Result<String> {
  fun idle(session: Ipn.State, active: Boolean) =
      !active &&
          session != Ipn.State.Running &&
          session != Ipn.State.Starting &&
          session != Ipn.State.Stopping

  if (!startPending && idle(state.value, vpnActive.value)) return logout()

  val owner =
      currentProfile().getOrElse {
        return Result.failure(it)
      }
  if (owner.isBlank()) return Result.failure(IllegalStateException("No active account"))
  pauseFailure(pause)?.let {
    return Result.failure(it)
  }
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
