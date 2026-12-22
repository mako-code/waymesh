// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserLoginTest {
  @Test
  fun temporaryServiceEndsOnFailureOrTimeoutButNotBrowserHandoff() = runTest {
    var releases = 0
    val login = BrowserLogin(this, onAbandoned = { releases++ })
    login.start { it(Result.success(Unit)) }
    login.finish()
    advanceUntilIdle()
    assertEquals(0, releases)
    login.start { it(Result.failure(Exception())) }
    advanceUntilIdle()
    assertEquals(1, releases)
    login.start { it(Result.success(Unit)) }
    advanceUntilIdle()
    assertEquals(2, releases)
  }

  @Test
  fun ignoresDuplicateTapsUntilHandoff() = runTest {
    val login = BrowserLogin(this)
    login.start { it(Result.success(Unit)) }
    login.start { error("Repeated tap restarted login") }
    assertEquals(LoginStatus.Waiting, login.state.value)
    login.finish()
    advanceUntilIdle()
    assertEquals(LoginStatus.Idle, login.state.value)
  }

  @Test
  fun timeoutAllowsRetryAndIgnoresOldFailure() = runTest {
    val login = BrowserLogin(this)
    lateinit var original: (Result<Unit>) -> Unit
    login.start { original = it }
    advanceTimeBy(30_000)
    runCurrent()
    assertEquals(LoginStatus.TimedOut, login.state.value)
    login.start { it(Result.success(Unit)) }
    original(Result.failure(Exception()))
    runCurrent()
    assertEquals(LoginStatus.Waiting, login.state.value)
    login.finish()
  }

  @Test
  fun failedRequestAllowsImmediateRetry() = runTest {
    val login = BrowserLogin(this)
    login.start { it(Result.failure(Exception())) }
    advanceUntilIdle()
    assertEquals(LoginStatus.Failed, login.state.value)
    login.start { it(Result.success(Unit)) }
    assertEquals(LoginStatus.Waiting, login.state.value)
    login.finish()
  }

  @Test
  fun serverRefusalEndsTheAttemptOnceWithItsReason() = runTest {
    var releases = 0
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val login = BrowserLogin(this, onAbandoned = { releases++ }, errors = errors)
    lateinit var complete: (Result<Unit>) -> Unit
    login.start { complete = it }
    runCurrent()
    // The previous login may still report an error until this request is accepted.
    errors.tryEmit("old")
    runCurrent()
    assertEquals(LoginStatus.Waiting, login.state.value)
    complete(Result.success(Unit))
    runCurrent()
    errors.tryEmit("invalid authkey")
    runCurrent()
    assertEquals(LoginStatus.Rejected("invalid authkey"), login.state.value)
    errors.tryEmit("retry")
    advanceUntilIdle()
    assertEquals(LoginStatus.Rejected("invalid authkey"), login.state.value)
    assertEquals(1, releases)
  }

  @Test
  fun leavingTheFormKeepsTheServerReason() = runTest {
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val login = BrowserLogin(this, errors = errors)
    val form = CoroutineScope(coroutineContext + Job())
    lateinit var complete: (Result<Unit>) -> Unit
    val source =
        object : AuthKeyLoginDataSource {
          // Like the real data source, reply on the scope it was given.
          override fun loginWithAuthKey(
              scope: CoroutineScope,
              authKey: String,
              completionHandler: (Result<Unit>) -> Unit,
          ) {
            complete = { scope.launch { completionHandler(it) } }
          }
        }
    TrackedLoginDataSource(login, source, mock()).loginWithAuthKey(form, "key") {
      error("The form is gone")
    }
    form.cancel()
    complete(Result.success(Unit))
    runCurrent()
    errors.tryEmit("invalid authkey")
    runCurrent()
    assertEquals(LoginStatus.Rejected("invalid authkey"), login.state.value)
  }

  @Test
  fun refusalNeverShowsAKey() {
    val hex = "0123456789abcdef".repeat(3)
    for (key in listOf("tskey-auth-k12-s3cret", "hskey-auth-ab_cd", hex)) {
      assertEquals(LoginStatus.Rejected("key … not valid"), loginRejection("key $key not\nvalid"))
    }
    assertEquals(LoginStatus.Failed, loginRejection(" "))
  }

  @Test
  fun submittedFormReplacesAPendingAttemptAndAlwaysGetsItsReply() = runTest {
    val login = BrowserLogin(this)
    lateinit var complete: (Result<Unit>) -> Unit
    var replies = 0
    login.start { it(Result.success(Unit)) }
    login.submit(this, { replies++ }) { _, done -> complete = done }
    assertEquals(LoginStatus.Waiting, login.state.value)
    // The browser can open before the request returns.
    login.finish()
    complete(Result.success(Unit))
    advanceUntilIdle()
    assertEquals(1, replies)
    assertEquals(LoginStatus.Idle, login.state.value)
  }
}
