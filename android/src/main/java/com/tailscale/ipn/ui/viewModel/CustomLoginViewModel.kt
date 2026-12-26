// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import com.tailscale.ipn.ui.dataSource.CustomControlURLLoginDataSource
import com.tailscale.ipn.ui.view.ErrorDialogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class CustomLoginNav(
    val backToSettings: () -> Unit,
    val onNavigateHome: () -> Unit,
)

// Both forms return to the sign-in screen, which then reports the outcome of the login.
internal class TrackedLoginDataSource(
    private val browserLogin: BrowserLogin,
    private val authKeyLogin: AuthKeyLoginDataSource,
    private val controlURLLogin: CustomControlURLLoginDataSource,
    private val onManualConnect: () -> Unit = { Everyday.onManualConnect() },
    private val appScope: () -> CoroutineScope = { App.get().applicationScope },
) : AuthKeyLoginDataSource, CustomControlURLLoginDataSource {
  private fun submit(
      formScope: CoroutineScope,
      completionHandler: (Result<Unit>) -> Unit,
      request: (CoroutineScope, (Result<Unit>) -> Unit) -> Unit,
  ) {
    // Claim the account before replacing the browser attempt. Back, browser
    // handoff and the UI timeout must all leave the backend request intact.
    val operation =
        AccountMutations.start(appScope()) {
          onManualConnect()
          coroutineScope { awaitSingleCallback<Unit> { done -> request(this, done) } }
        }
    if (operation != null) browserLogin.submit(operation)
    formScope.launch {
      completionHandler(
          operation?.awaitAccountResult()
              ?: Result.failure(IllegalStateException("Account change in progress")),
      )
    }
  }

  override fun loginWithAuthKey(
      scope: CoroutineScope,
      authKey: String,
      completionHandler: (Result<Unit>) -> Unit,
  ) =
      submit(scope, completionHandler) { loginScope, done ->
        authKeyLogin.loginWithAuthKey(loginScope, authKey, done)
      }

  override fun loginWithCustomControlURL(
      scope: CoroutineScope,
      controlURL: String,
      completionHandler: (Result<Unit>) -> Unit,
  ) =
      submit(scope, completionHandler) { loginScope, done ->
        controlURLLogin.loginWithCustomControlURL(loginScope, controlURL, done)
      }
}

class LoginWithAuthKeyViewModelFactory(
    private val loginActions: AuthKeyLoginDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(LoginWithAuthKeyViewModel::class.java)) {
      return LoginWithAuthKeyViewModel(loginActions) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class LoginWithAuthKeyViewModel(
    private val loginActions: AuthKeyLoginDataSource,
) : ViewModel() {
  private val _errorDialog = MutableStateFlow<ErrorDialogType?>(null)
  val errorDialog: StateFlow<ErrorDialogType?> = _errorDialog.asStateFlow()
  private val _submitting = MutableStateFlow(false)
  val submitting: StateFlow<Boolean> = _submitting.asStateFlow()

  // Sets the auth key and invokes the login flow
  fun setAuthKey(authKey: String, onSuccess: () -> Unit) {
    // The most basic of checks for auth key syntax
    if (authKey.isEmpty()) {
      _errorDialog.value = ErrorDialogType.INVALID_AUTH_KEY
      return
    }
    if (!_submitting.compareAndSet(false, true)) return
    loginActions.loginWithAuthKey(viewModelScope, authKey) {
      _submitting.value = false
      it.onFailure { _errorDialog.value = ErrorDialogType.ADD_PROFILE_FAILED }
      it.onSuccess { onSuccess() }
    }
  }

  fun clearErrorDialog() {
    _errorDialog.value = null
  }
}

class LoginWithCustomControlURLViewModelFactory(
    private val loginActions: CustomControlURLLoginDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(LoginWithCustomControlURLViewModel::class.java)) {
      return LoginWithCustomControlURLViewModel(loginActions) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class LoginWithCustomControlURLViewModel(
    private val loginActions: CustomControlURLLoginDataSource,
) : ViewModel() {
  private val _errorDialog = MutableStateFlow<ErrorDialogType?>(null)
  val errorDialog: StateFlow<ErrorDialogType?> = _errorDialog.asStateFlow()
  private val _submitting = MutableStateFlow(false)
  val submitting: StateFlow<Boolean> = _submitting.asStateFlow()

  // Sets the custom control URL and invokes the login flow
  fun setControlURL(urlStr: String, onSuccess: () -> Unit) {
    if (!validControlServer(urlStr)) {
      _errorDialog.value = ErrorDialogType.INVALID_CUSTOM_URL
      return
    }
    if (!_submitting.compareAndSet(false, true)) return
    loginActions.loginWithCustomControlURL(viewModelScope, urlStr) {
      _submitting.value = false
      it.onFailure { _errorDialog.value = ErrorDialogType.ADD_PROFILE_FAILED }
      it.onSuccess { onSuccess() }
    }
  }

  fun clearErrorDialog() {
    _errorDialog.value = null
  }
}

// The engine can fall back to its default if given a malformed control URL.
// Never silently send a self-hosted login to a different server.
internal fun validControlServer(value: String): Boolean {
  val uri =
      try {
        java.net.URI(value)
      } catch (_: java.net.URISyntaxException) {
        return false
      }
  return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
      !uri.host.isNullOrBlank() &&
      uri.userInfo == null &&
      uri.query == null &&
      uri.fragment == null &&
      !uri.rawAuthority.endsWith(':') &&
      (uri.port == -1 || uri.port in 1..65535)
}
