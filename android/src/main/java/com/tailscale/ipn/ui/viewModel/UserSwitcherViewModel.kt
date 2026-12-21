// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

data class UserSwitcherNav(
    val backToSettings: () -> Unit,
    val onNavigateHome: () -> Unit,
    val onNavigateCustomControl: () -> Unit,
    val onNavigateToAuthKey: () -> Unit,
)

class UserSwitcherViewModelFactory(
    private val dataSource: UserSwitcherDataSource,
    private val loginActions: LoginActionsDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(UserSwitcherViewModel::class.java)) {
      return UserSwitcherViewModel(dataSource, loginActions) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class UserSwitcherViewModel(
    private val dataSource: UserSwitcherDataSource,
    private val loginActions: LoginActionsDataSource,
    private val appScope: () -> CoroutineScope = { App.get().applicationScope },
) : ViewModel() {

  private val tag = this::class.simpleName

  val netmap = dataSource.netmap
  private val _loggedInUser = MutableStateFlow<IpnLocal.LoginProfile?>(null)
  val loggedInUser: StateFlow<IpnLocal.LoginProfile?> = _loggedInUser

  // Null until the engine has said which profile is current. Empty for a blank profile.
  private val _currentProfileId = MutableStateFlow<String?>(null)
  val currentProfileId: StateFlow<String?> = _currentProfileId.asStateFlow()

  private val _loginProfiles = MutableStateFlow<List<IpnLocal.LoginProfile>?>(null)
  val loginProfiles: StateFlow<List<IpnLocal.LoginProfile>?> = _loginProfiles

  // Set to a non-null value to show the appropriate error dialog
  private val _errorDialog = MutableStateFlow<ErrorDialogType?>(null)
  val errorDialog: StateFlow<ErrorDialogType?> = _errorDialog.asStateFlow()

  private var profileRequest = 0L
  private val _switchingTo = MutableStateFlow<String?>(null)
  val switchingTo = _switchingTo.asStateFlow()

  init {
    viewModelScope.launch {
      combine(dataSource.state, dataSource.netmap) { state, map ->
            state to map?.SelfNode?.StableID
          }
          .distinctUntilChanged()
          .collect { loadProfiles() }
    }
  }

  private fun loadProfiles() {
    val request = ++profileRequest
    dataSource.loadProfiles(
        scope = viewModelScope,
        onProfiles = { result ->
          if (request == profileRequest)
              result
                  .onSuccess { _loginProfiles.value = it }
                  .onFailure { TSLog.e(tag, "Error loading profiles: ${it.message}") }
        },
        onCurrentProfile = { result ->
          if (request == profileRequest)
              result
                  .onSuccess {
                    _loggedInUser.value = if (it.isEmpty()) null else it
                    _currentProfileId.value = it.ID
                  }
                  .onFailure {
                    _currentProfileId.value = null
                    TSLog.e(tag, "Error loading current profile: ${it.message}")
                  }
        },
    )
  }

  // Adding a profile, logging out and switching all edit the same backend.
  // Ignore rapid overlapping requests, and release the overlay even on Back.
  private fun <T> perform(
      profileId: String? = null,
      completion: (Result<T>) -> Unit,
      action: ((Result<T>) -> Unit) -> Unit,
  ) {
    viewModelScope.launch {
      if (!LoadingIndicator.tryStart()) return@launch
      _switchingTo.value = profileId
      val result =
          try {
            awaitSingleCallback(action)
          } finally {
            _switchingTo.value = null
            LoadingIndicator.stop()
          }
      loadProfiles()
      completion(result)
    }
  }

  fun login() {
    perform<Unit>(
        completion = { result ->
          if (result.isFailure) showErrorDialog(ErrorDialogType.LOGIN_FAILED)
        },
    ) { done ->
      loginActions.login(scope = viewModelScope, completionHandler = done)
    }
  }

  fun logout(completionHandler: (Result<String>) -> Unit = {}) {
    perform(completion = completionHandler) { done -> dataSource.logout(viewModelScope, done) }
  }

  fun switchProfile(
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    perform(profile.ID, completionHandler) { done ->
      dataSource.switchProfile(viewModelScope, profile, done)
    }
  }

  fun addProfile(completionHandler: (Result<String>) -> Unit) {
    perform(completion = completionHandler) { done ->
      // The engine changes profile at once. Start the sign-in even if the user leaves
      // this screen mid-request, or they would be left on a blank account.
      val scope = appScope()
      dataSource.addProfile(scope) { result ->
        result.fold(
            onSuccess = { profile ->
              loginActions.login(scope) { login -> done(login.map { profile }) }
            },
            onFailure = { done(Result.failure(it)) },
        )
      }
    }
  }

  fun deleteProfile(
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    perform(completion = completionHandler) { done ->
      dataSource.deleteProfile(viewModelScope, profile, done)
    }
  }

  fun showErrorDialog(type: ErrorDialogType) {
    _errorDialog.value = type
  }

  fun clearErrorDialog() {
    _errorDialog.value = null
  }
}
