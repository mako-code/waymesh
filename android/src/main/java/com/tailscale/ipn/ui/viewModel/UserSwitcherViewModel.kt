// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.launch

data class UserSwitcherNav(
    val backToSettings: () -> Unit,
    val onNavigateHome: () -> Unit,
    val onNavigateCustomControl: () -> Unit,
    val onNavigateToAuthKey: () -> Unit,
)

internal sealed interface AccountProfiles {
  data object Loading : AccountProfiles

  data object Failed : AccountProfiles

  data class Ready(
      val users: List<IpnLocal.LoginProfile>,
      val current: IpnLocal.LoginProfile,
  ) : AccountProfiles {
    val loggedInUser
      get() = current.takeUnless { it.isEmpty() }

    val firstLogin
      get() = users.isEmpty() && current.isEmpty()
  }
}

// Back removes the overlay, but the backend may still be changing accounts. A fresh
// idle state also forces a reread when a fast switch never publishes a new IPN state.
internal object AccountMutations {
  class State(val busy: Boolean)

  private val _state = MutableStateFlow(State(false))
  val state = _state.asStateFlow()

  fun <T> start(
      scope: CoroutineScope,
      expected: State = state.value,
      action: suspend (CoroutineScope) -> Result<T>,
  ): Deferred<Result<T>>? {
    // A previous operation may have finished before the screen saw the refresh.
    if (expected.busy || !_state.compareAndSet(expected, State(true))) return null
    // Record a deliberate sign-in before yielding to a later Disconnect. Once
    // the first request suspends, the application scope owns the rest.
    return scope
        .async(start = CoroutineStart.UNDISPATCHED) {
          ensureActive()
          try {
            action(scope)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Result.failure(e)
          }
        }
        .also { it.invokeOnCompletion { _state.value = State(false) } }
  }
}

// A cancelled backend request must unblock any remaining screens. Back cancels
// the observer itself and should still suppress the UI callback.
internal suspend fun <T> Deferred<Result<T>>.awaitAccountResult(): Result<T> =
    try {
      await()
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      Result.failure(e)
    }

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
    private val onManualConnect: () -> Unit = { Everyday.onManualConnect() },
    private val appScope: () -> CoroutineScope = { App.get().applicationScope },
) : ViewModel() {

  private val tag = this::class.simpleName

  val netmap = dataSource.netmap
  private val _profiles = MutableStateFlow<AccountProfiles>(AccountProfiles.Loading)
  internal val profiles = _profiles.asStateFlow()

  // Set to a non-null value to show the appropriate error dialog
  private val _errorDialog = MutableStateFlow<ErrorDialogType?>(null)
  val errorDialog: StateFlow<ErrorDialogType?> = _errorDialog.asStateFlow()

  private var profileRequest = 0L
  private var loadedFor = AccountMutations.state.value
  private val _switchingTo = MutableStateFlow<String?>(null)
  val switchingTo = _switchingTo.asStateFlow()

  init {
    viewModelScope.launch {
      combine(dataSource.state, dataSource.netmap, AccountMutations.state.filterNot { it.busy }) {
              state,
              map,
              mutation ->
            Triple(state, map?.SelfNode?.profileIdentity(), mutation)
          }
          .distinctUntilChanged()
          .collect { loadProfiles() }
    }
  }

  fun loadProfiles() {
    val request = ++profileRequest
    _profiles.value = AccountProfiles.Loading
    val mutation = AccountMutations.state.value
    if (mutation.busy) return
    // Both replies must belong to this refresh. A blank current profile is a valid reply.
    var users: List<IpnLocal.LoginProfile>? = null
    var current: IpnLocal.LoginProfile? = null
    fun publish(error: Throwable?) {
      if (
          request != profileRequest ||
              mutation !== AccountMutations.state.value ||
              _profiles.value != AccountProfiles.Loading
      )
          return
      if (error != null) {
        TSLog.e(tag, "Error loading accounts: ${error.message}")
        _profiles.value = AccountProfiles.Failed
      } else {
        val ready = AccountProfiles.Ready(users ?: return, current ?: return)
        loadedFor = mutation
        _profiles.value = ready
      }
    }

    dataSource.loadProfiles(
        scope = viewModelScope,
        onProfiles = { result ->
          users = result.getOrNull()
          publish(result.exceptionOrNull())
        },
        onCurrentProfile = { result ->
          current = result.getOrNull()
          publish(result.exceptionOrNull())
        },
    )
  }

  // Only the overlay and UI completion belong to this screen.
  private fun <T> perform(
      profileId: String? = null,
      completion: (Result<T>) -> Unit,
      action: suspend (CoroutineScope) -> Result<T>,
  ) {
    viewModelScope.launch {
      if (AccountMutations.state.value.busy || !LoadingIndicator.tryStart()) return@launch
      val result =
          try {
            if (profiles.value !is AccountProfiles.Ready) {
              Result.failure(IllegalStateException("Accounts unavailable"))
            } else {
              val operation = AccountMutations.start(appScope(), loadedFor, action) ?: return@launch
              _switchingTo.value = profileId
              operation.awaitAccountResult()
            }
          } finally {
            _switchingTo.value = null
            LoadingIndicator.stop()
          }
      completion(result)
    }
  }

  fun login() {
    perform<Unit>(
        completion = { result ->
          if (result.isFailure) showErrorDialog(ErrorDialogType.LOGIN_FAILED)
        },
    ) { scope ->
      onManualConnect()
      awaitSingleCallback { loginActions.login(scope, completionHandler = it) }
    }
  }

  fun logout(completionHandler: (Result<String>) -> Unit = {}) {
    perform(completion = completionHandler) { scope ->
      awaitSingleCallback { dataSource.logout(scope, it) }
    }
  }

  fun switchProfile(
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    perform(profile.ID, completionHandler) { scope ->
      awaitSingleCallback { dataSource.switchProfile(scope, profile, it) }
    }
  }

  fun addProfile(completionHandler: (Result<String>) -> Unit) {
    perform(completion = completionHandler) { scope ->
      // The engine changes profile at once. Start the sign-in even if the user leaves
      // this screen mid-request, or they would be left on a blank account.
      onManualConnect()
      val profile =
          awaitSingleCallback<String> { dataSource.addProfile(scope, it) }
              .getOrElse {
                return@perform Result.failure(it)
              }
      awaitSingleCallback<Unit> { loginActions.login(scope, completionHandler = it) }
          .map { profile }
    }
  }

  fun deleteProfile(
      profile: IpnLocal.LoginProfile,
      completionHandler: (Result<String>) -> Unit,
  ) {
    perform(completion = completionHandler) { scope ->
      awaitSingleCallback { dataSource.deleteProfile(scope, profile, it) }
    }
  }

  fun showErrorDialog(type: ErrorDialogType) {
    _errorDialog.value = type
  }

  fun clearErrorDialog() {
    _errorDialog.value = null
  }
}
