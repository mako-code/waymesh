// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

sealed interface LoginStatus {
  data object Idle : LoginStatus

  data object Waiting : LoginStatus

  data object Delayed : LoginStatus

  data object Offline : LoginStatus

  data object ControlDns : LoginStatus

  data object LoginDns : LoginStatus

  data object Failed : LoginStatus

  data object TimedOut : LoginStatus

  data class Rejected(val reason: String) : LoginStatus
}

// A server could repeat the auth key it rejects. Never show a key, and keep the reason short.
private val secrets = Regex("""(?i)\b(?:ts|hs)key-\S+|\b[0-9a-f]{32,}\b""")

internal fun loginRejection(message: String): LoginStatus {
  val reason = message.replace(secrets, "…").replace(Regex("""\s+"""), " ").trim()
  return if (reason.isEmpty()) LoginStatus.Failed else LoginStatus.Rejected(reason.take(200))
}

// All state transitions run on the ViewModel's main dispatcher. The network engine
// can accept a request long before it has a link, or never obtain one at all.
internal class BrowserLogin(
    private val scope: CoroutineScope,
    private val diagnose: suspend () -> LoginStatus? = { null },
    private val onAbandoned: () -> Unit = {},
    private val errors: Flow<String> = emptyFlow(),
    private val tvLogin: TvAccountLogin? = null,
    private val recover: suspend CoroutineScope.() -> Unit = {},
) {
  private val status = MutableStateFlow<LoginStatus>(LoginStatus.Idle)
  val state = status.asStateFlow()
  private var active: Job? = null

  fun startFromHome(
      actions: LoginActionsDataSource,
      prefs: Ipn.MaskedPrefs? = null,
      appScope: CoroutineScope = App.get().applicationScope,
      onManualConnect: () -> Unit = Everyday::onManualConnect,
  ) {
    // The interactive request can return before the browser opens. Ignore a second
    // tap during that wait, even though the account is already available again.
    if (status.value == LoginStatus.Waiting) return
    submit(appScope, onManualConnect) { scope, completion ->
      actions.login(scope, prefs, completionHandler = completion)
    }
  }

  fun start(
      recoveryOwner: () -> AccountMutations.State? = { AccountMutations.state.value },
      request: CoroutineScope.((Result<Unit>) -> Unit) -> Unit,
  ) {
    if (status.value == LoginStatus.Waiting) return
    active?.cancel()
    val attempt = Job(scope.coroutineContext[Job])
    active = attempt
    val work = CoroutineScope(scope.coroutineContext + attempt)
    status.value = LoginStatus.Waiting
    work.launch {
      delay(5_000)
      if (status.value == LoginStatus.Waiting) status.value = LoginStatus.Delayed
      delay(25_000)
      // Preserve specific diagnostics after the retry window ends.
      finish(if (status.value == LoginStatus.Delayed) LoginStatus.TimedOut else status.value)
    }
    work.launch {
      delay(1_500)
      val issue = optionalLoginCheck { diagnose() }
      if (issue != null && active === attempt) status.value = issue
    }
    try {
      work.request { result ->
        val owner = recoveryOwner()
        work.launch {
          if (result.isFailure) {
            if (status.value == LoginStatus.Waiting || status.value == LoginStatus.Delayed)
                finish(LoginStatus.Failed)
            else finish(status.value)
          } else {
            // Earlier errors can belong to the login this request replaced. The engine
            // retries a rejected one, so it repeats an error that arrived too soon.
            work.launch { errors.firstOrNull()?.let { finish(loginRejection(it)) } }
            // A normal handoff cancels this job before the first status read.
            delay(1_200)
            if (owner === AccountMutations.state.value) optionalLoginCheck { recover() }
          }
        }
      }
    } catch (cancelled: CancellationException) {
      finish()
      throw cancelled
    } catch (_: Exception) {
      finish(LoginStatus.Failed)
    }
  }

  // Claim the account before replacing the browser attempt. Back, browser handoff and
  // the UI deadline may stop our observer, but the backend owns the entire request.
  fun submit(
      appScope: CoroutineScope,
      onManualConnect: () -> Unit,
      request: (CoroutineScope, (Result<Unit>) -> Unit) -> Unit,
  ): Deferred<Result<Unit>>? {
    // Capture this request's state before another switch can finish on a busy main dispatcher.
    var owner: AccountMutations.State? = null
    val accepted = tvLogin?.onAccepted()
    val operation =
        AccountMutations.start(
            appScope,
            onSuccess = {
              owner = it
              accepted?.invoke(it)
            },
        ) {
          onManualConnect()
          coroutineScope { awaitSingleCallback<Unit> { done -> request(this, done) } }
        } ?: return null
    finish()
    start(recoveryOwner = { owner }) { completion ->
      launch { completion(operation.awaitAccountResult()) }
    }
    return operation
  }

  // An unavailable DNS or status service must never cancel the login attempt
  // or its deadline. Cancellation of the attempt itself still propagates.
  private suspend fun <T> optionalLoginCheck(check: suspend () -> T): T? =
      try {
        check()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }

  fun finish(result: LoginStatus = LoginStatus.Idle) {
    active?.cancel()
    active = null
    status.value = result
    if (result != LoginStatus.Idle) onAbandoned()
  }
}
