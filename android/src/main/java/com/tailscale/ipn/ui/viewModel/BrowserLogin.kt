// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
    private val recover: suspend CoroutineScope.() -> Unit = {},
) {
  private val status = MutableStateFlow<LoginStatus>(LoginStatus.Idle)
  val state = status.asStateFlow()
  private var active: Job? = null

  fun start(request: CoroutineScope.((Result<Unit>) -> Unit) -> Unit) {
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
            optionalLoginCheck { recover() }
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

  // Submitting a form replaces a pending attempt. The form gets its own reply, because
  // opening the browser ends the attempt before the request returns. Only that reply belongs
  // to the form: the attempt continues if the user leaves it.
  fun submit(
      formScope: CoroutineScope,
      completionHandler: (Result<Unit>) -> Unit,
      request: (CoroutineScope, (Result<Unit>) -> Unit) -> Unit,
  ) {
    finish()
    start { completion ->
      request(scope) { result ->
        completion(result)
        formScope.launch { completionHandler(result) }
      }
    }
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
