// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.IncompleteProfileSwitch
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.SwitchedProfileVpnFailure
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.util.TSLog
import java.util.UUID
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
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class UserSwitcherNav(
    val backToSettings: () -> Unit,
    val onNavigateHome: () -> Unit,
    val onNavigateCustomControl: () -> Unit,
    val onNavigateToAuthKey: () -> Unit,
)

internal enum class AccountCompletion {
  Home,
  IncompleteSwitch,
  ReconnectFailed,
  PauseFailed,
}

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
  // A transfer can keep using the current sender while another, inactive account is removed.
  // Every mutation still publishes fresh State instances to invalidate profile lists.
  // The token can travel through Android without exposing a profile ID or control URL.
  class State(val busy: Boolean, val identity: UUID? = if (busy) null else UUID.randomUUID())

  private val _state = MutableStateFlow(State(false))
  val state = _state.asStateFlow()

  fun <T> start(
      scope: CoroutineScope,
      expected: State = state.value,
      preserveIdentity: Boolean = false,
      onSuccess: ((State) -> Unit)? = null,
      action: suspend (CoroutineScope) -> Result<T>,
  ): Deferred<Result<T>>? {
    // A previous operation may have finished before the screen saw the refresh.
    val identity = if (preserveIdentity) expected.identity else null
    if (expected.busy || !_state.compareAndSet(expected, State(true, identity))) return null
    val idle = State(false, identity ?: UUID.randomUUID())
    // Record a deliberate sign-in before yielding to a later Disconnect. Once
    // the first request suspends, the application scope owns the rest.
    return scope
        .async(start = CoroutineStart.UNDISPATCHED) {
          ensureActive()
          try {
            action(scope).onSuccess { onSuccess?.invoke(idle) }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Result.failure(e)
          }
        }
        .also { it.invokeOnCompletion { _state.value = idle } }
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

class UserSwitcherViewModel
internal constructor(
    private val dataSource: UserSwitcherDataSource,
    private val loginActions: LoginActionsDataSource,
    private val onManualConnect: () -> Unit = { Everyday.onManualConnect() },
    private val tvLogin: TvAccountLogin? = null,
    private val appScope: () -> CoroutineScope = { App.get().applicationScope },
) : ViewModel() {

  private val tag = this::class.simpleName

  val netmap = dataSource.netmap
  internal val completion = MutableStateFlow<AccountCompletion?>(null)
  private val _profiles = MutableStateFlow<AccountProfiles>(AccountProfiles.Loading)
  internal val profiles = _profiles.asStateFlow()

  private val _errorDialog = MutableStateFlow<ErrorDialogType?>(null)
  val errorDialog: StateFlow<ErrorDialogType?> = _errorDialog.asStateFlow()

  private var profileRequest = 0L
  private var loadedFor: CurrentProfile? = null
  private val _switchingTo = MutableStateFlow<String?>(null)
  val switchingTo = _switchingTo.asStateFlow()

  init {
    viewModelScope.launch {
      profileChanges(
              dataSource.state,
              netmap.map { it?.SelfNode },
              dataSource.prefs,
              AccountMutations.state.filterNot { it.busy },
          )
          .collect { loadProfiles() }
    }
  }

  private fun CurrentProfile.isCurrent() =
      matches(dataSource.state.value, netmap.value?.SelfNode, dataSource.prefs.value?.ControlURL)

  fun loadProfiles() {
    val request = ++profileRequest
    _profiles.value = AccountProfiles.Loading
    val owner =
        CurrentProfile(
            dataSource.state.value,
            netmap.value?.SelfNode?.profileIdentity(),
            AccountMutations.state.value,
            dataSource.prefs.value?.ControlURL,
        )
    if (owner.mutation.busy) return
    // Both replies must belong to this refresh. A blank current profile is a valid reply.
    var users: List<IpnLocal.LoginProfile>? = null
    var current: IpnLocal.LoginProfile? = null
    fun publish(error: Throwable?) {
      if (
          request != profileRequest ||
              !owner.isCurrent() ||
              _profiles.value != AccountProfiles.Loading
      )
          return
      if (error != null) {
        TSLog.e(tag, "Error loading accounts: ${error.message}")
        _profiles.value = AccountProfiles.Failed
      } else {
        val ready = AccountProfiles.Ready(users ?: return, current ?: return)
        loadedFor = owner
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
      error: ErrorDialogType,
      success: AccountCompletion? = null,
      profileId: String? = null,
      preserveIdentity: Boolean = false,
      login: TvAccountLogin? = null,
      action: suspend (CoroutineScope) -> Result<T>,
  ) {
    viewModelScope.launch {
      if (AccountMutations.state.value.busy || !LoadingIndicator.tryStart()) return@launch
      val result =
          try {
            if (profiles.value !is AccountProfiles.Ready) {
              Result.failure(IllegalStateException("Accounts unavailable"))
            } else {
              val owner = loadedFor?.takeIf { it.isCurrent() } ?: return@launch
              val operation =
                  AccountMutations.start(
                      appScope(),
                      owner.mutation,
                      preserveIdentity,
                      onSuccess = login?.onAccepted(),
                      action = action,
                  ) ?: return@launch
              _switchingTo.value = profileId
              operation.awaitAccountResult()
            }
          } finally {
            _switchingTo.value = null
            LoadingIndicator.stop()
          }
      when (val cause = result.exceptionOrNull()) {
        null -> completion.value = success
        is IncompleteProfileSwitch -> completion.value = AccountCompletion.IncompleteSwitch
        is SwitchedProfileVpnFailure ->
            completion.value =
                if (cause.reconnect) AccountCompletion.ReconnectFailed
                else AccountCompletion.PauseFailed
        else -> _errorDialog.value = error
      }
    }
  }

  fun login() {
    perform<Unit>(ErrorDialogType.LOGIN_FAILED, login = tvLogin) { scope ->
      onManualConnect()
      awaitSingleCallback { loginActions.login(scope, completionHandler = it) }
    }
  }

  fun logout() {
    perform<String>(ErrorDialogType.LOGOUT_FAILED, AccountCompletion.Home) { scope ->
      awaitSingleCallback { dataSource.logout(scope, it) }
    }
  }

  fun switchProfile(profile: IpnLocal.LoginProfile) {
    perform<String>(
        ErrorDialogType.SWITCH_USER_FAILED,
        AccountCompletion.Home,
        profileId = profile.ID,
    ) { scope ->
      awaitSingleCallback { dataSource.switchProfile(scope, profile, it) }
    }
  }

  fun addProfile() {
    perform<Unit>(ErrorDialogType.ADD_PROFILE_FAILED, login = tvLogin) { scope ->
      // The engine changes profile at once. Start the sign-in even if the user leaves
      // this screen mid-request, or they would be left on a blank account.
      onManualConnect()
      val failure =
          awaitSingleCallback<String> { dataSource.addProfile(scope, it) }.exceptionOrNull()
      if (failure != null) return@perform Result.failure(failure)
      awaitSingleCallback { loginActions.login(scope, completionHandler = it) }
    }
  }

  fun deleteProfile(profile: IpnLocal.LoginProfile) {
    perform<String>(ErrorDialogType.REMOVE_ACCOUNT_FAILED, preserveIdentity = true) { scope ->
      awaitSingleCallback { dataSource.deleteProfile(scope, profile, it) }
    }
  }

  fun clearErrorDialog() {
    _errorDialog.value = null
  }
}
