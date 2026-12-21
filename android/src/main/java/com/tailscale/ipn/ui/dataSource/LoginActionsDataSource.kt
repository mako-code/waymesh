// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.App
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.deepCopy
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

interface LoginActionsDataSource {
  fun login(
      scope: CoroutineScope,
      maskedPrefs: Ipn.MaskedPrefs? = null,
      authKey: String? = null,
      completionHandler: (Result<Unit>) -> Unit = {},
  )
}

interface AuthKeyLoginDataSource {
  fun loginWithAuthKey(
      scope: CoroutineScope,
      authKey: String,
      completionHandler: (Result<Unit>) -> Unit = {},
  )
}

interface CustomControlURLLoginDataSource {
  fun loginWithCustomControlURL(
      scope: CoroutineScope,
      controlURL: String,
      completionHandler: (Result<Unit>) -> Unit = {},
  )
}

class LoginActionsDataSourceImpl :
    LoginActionsDataSource, AuthKeyLoginDataSource, CustomControlURLLoginDataSource {
  private val tag = "AndroidLoginActionsDataSource"

  override fun loginWithAuthKey(
      scope: CoroutineScope,
      authKey: String,
      completionHandler: (Result<Unit>) -> Unit,
  ) {
    loginToNewAccount(scope, maskedPrefs = null, authKey, completionHandler)
  }

  override fun loginWithCustomControlURL(
      scope: CoroutineScope,
      controlURL: String,
      completionHandler: (Result<Unit>) -> Unit,
  ) {
    val prefs = Ipn.MaskedPrefs().apply { ControlURL = controlURL }
    loginToNewAccount(scope, prefs, authKey = null, completionHandler)
  }

  private fun loginToNewAccount(
      scope: CoroutineScope,
      maskedPrefs: Ipn.MaskedPrefs?,
      authKey: String?,
      completionHandler: (Result<Unit>) -> Unit,
  ) {
    // Finish adding the account if the user leaves the form mid-request.
    // Only the UI callback belongs to the screen.
    val appScope = App.get().applicationScope
    val client = Client(appScope)
    val done = { result: Result<Unit> ->
      scope.launch { completionHandler(result) }
      Unit
    }
    useBlankProfile(client::currentProfile, client::addProfile) { result ->
      result
          .onFailure {
            TSLog.e(tag, "Preparing a new account failed: ${it.message}")
            done(Result.failure(it))
          }
          .onSuccess { login(appScope, maskedPrefs, authKey, done) }
    }
  }

  override fun login(
      scope: CoroutineScope,
      maskedPrefs: Ipn.MaskedPrefs?,
      authKey: String?,
      completionHandler: (Result<Unit>) -> Unit,
  ) {
    // Start the IPNService foreground notification so that Android
    // does not freeze the process or cut network access while the user is in the browser
    // completing auth. The foreground service transitions to a full VPN service later when
    // startVPN() is called after the backend reaches Running state.
    UninitializedApp.get().startForegroundForLogin()
    val client = Client(scope)

    val finalMaskedPrefs = maskedPrefs?.deepCopy() ?: Ipn.MaskedPrefs()

    // Don't set WantRunning=true in the masked prefs. Setting it in editPrefs() triggers
    // cc.Login(LoginDefault) in the Go backend on the existing control client; start() then
    // triggers resetControlClientLocked(), cancelling the existing control client and creating a
    // new one. On a slow connection, the first control client's register is still in flight when
    // it is canceled. editPrefsAndStart() sets WantRunning through start() instead, which resets
    // the control client first.
    if (authKey != null) {
      finalMaskedPrefs.LoggedOut = false
    }

    client.editPrefsAndStart(finalMaskedPrefs, authKey) { startResult ->
      startResult
          .onFailure {
            TSLog.e(tag, "Starting login failed: ${it.message}")
            completionHandler(Result.failure(it))
          }
          .onSuccess {
            client.startLoginInteractive { loginResult ->
              loginResult
                  .onFailure {
                    TSLog.e(tag, "startLoginInteractive() failed: ${it.message}")
                    completionHandler(Result.failure(it))
                  }
                  .onSuccess { completionHandler(Result.success(Unit)) }
            }
          }
    }
  }
}

// A login replaces the account in the current profile, so a signed-in one needs a new profile
// first. A blank profile is reused, because it may already hold the server for this login.
internal fun useBlankProfile(
    currentProfile: ((Result<IpnLocal.LoginProfile>) -> Unit) -> Unit,
    addProfile: ((Result<String>) -> Unit) -> Unit,
    completionHandler: (Result<Unit>) -> Unit,
) = currentProfile { current ->
  current
      .onFailure { completionHandler(Result.failure(it)) }
      .onSuccess { profile ->
        if (profile.isEmpty()) completionHandler(Result.success(Unit))
        else addProfile { added -> completionHandler(added.map {}) }
      }
}
