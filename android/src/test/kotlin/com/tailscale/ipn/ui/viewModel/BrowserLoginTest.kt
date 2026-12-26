// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import com.tailscale.ipn.ui.dataSource.CustomControlURLLoginDataSource
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserLoginTest {
  private class CustomLogin : CustomControlURLLoginDataSource {
    val requests = mutableListOf<(Result<Unit>) -> Unit>()

    override fun loginWithCustomControlURL(
        scope: CoroutineScope,
        controlURL: String,
        completionHandler: (Result<Unit>) -> Unit,
    ) {
      requests.add(completionHandler)
    }
  }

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
    val tracked = TrackedLoginDataSource(login, source, mock(), {}) { backgroundScope }
    tracked.loginWithAuthKey(form, "key") {
      error("The form is gone")
    }
    form.cancel()
    assertTrue(AccountMutations.state.value.busy)
    complete(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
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
    val source = CustomLogin()
    val tracked = TrackedLoginDataSource(login, mock(), source, {}) { backgroundScope }
    val replies = mutableListOf<Result<Unit>>()
    lateinit var original: (Result<Unit>) -> Unit
    login.start { original = it }
    tracked.loginWithCustomControlURL(this, "https://hs.example.com") { replies += it }
    assertEquals(LoginStatus.Waiting, login.state.value)
    original(Result.failure(IllegalStateException("late failure")))
    runCurrent()
    assertEquals(LoginStatus.Waiting, login.state.value)
    // The browser can open before the request returns.
    login.finish()
    assertTrue(AccountMutations.state.value.busy)
    source.requests.single()(Result.success(Unit))
    runCurrent()
    advanceUntilIdle()
    assertTrue(replies.single().isSuccess)
    assertEquals(LoginStatus.Idle, login.state.value)
    assertFalse(AccountMutations.state.value.busy)
  }

  @Test
  fun refusedFormDoesNotReplaceAnOlderRequestOrReleaseItsGuardOnUiTimeout() = runTest {
    val login = BrowserLogin(this)
    val source = CustomLogin()
    var connects = 0
    val tracked = TrackedLoginDataSource(login, mock(), source, { connects++ }) { backgroundScope }
    val replies = mutableListOf<Result<Unit>>()
    fun submit() =
        tracked.loginWithCustomControlURL(this, "https://hs.example.com") { replies += it }

    submit()
    advanceTimeBy(5_001)
    assertEquals(LoginStatus.Delayed, login.state.value)
    submit()
    runCurrent()
    assertTrue(replies.single().isFailure)
    assertEquals(1, connects)
    assertEquals(LoginStatus.Delayed, login.state.value)
    advanceTimeBy(25_000)
    assertEquals(LoginStatus.TimedOut, login.state.value)
    assertTrue(AccountMutations.state.value.busy)
    val old = source.requests.single()
    old(Result.failure(IllegalStateException("LocalAPI timeout")))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    assertEquals(LoginStatus.TimedOut, login.state.value)
    assertEquals(2, replies.size)

    submit()
    old(Result.success(Unit))
    runCurrent()
    assertTrue(AccountMutations.state.value.busy)
    assertEquals(LoginStatus.Waiting, login.state.value)
    assertEquals(2, connects)
    assertEquals(2, replies.size)
    source.requests.last()(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    assertTrue(replies.last().isSuccess)
    login.finish()
  }

  @Test
  fun thrownFormRequestReleasesTheGuardAndReportsFailure() = runTest {
    val login = BrowserLogin(this)
    val replies = mutableListOf<Result<Unit>>()
    val source =
        object : AuthKeyLoginDataSource {
          override fun loginWithAuthKey(
              scope: CoroutineScope,
              authKey: String,
              completionHandler: (Result<Unit>) -> Unit,
          ) {
            scope.launch { error("initialization failed") }
          }
        }
    val tracked = TrackedLoginDataSource(login, source, mock(), {}) { backgroundScope }
    tracked.loginWithAuthKey(this, "key") { replies += it }
    runCurrent()
    assertTrue(replies.single().isFailure)
    assertFalse(AccountMutations.state.value.busy)
    assertEquals(LoginStatus.Failed, login.state.value)
  }

  @Test
  fun cancellingBackendWorkReleasesTheGuardAndUnblocksALiveForm() = runTest {
    val backend = CoroutineScope(coroutineContext + Job())
    val login = BrowserLogin(this)
    val source = CustomLogin()
    val tracked = TrackedLoginDataSource(login, mock(), source, {}) { backend }
    val replies = mutableListOf<Result<Unit>>()
    tracked.loginWithCustomControlURL(this, "https://hs.example.com") { replies += it }
    assertTrue(AccountMutations.state.value.busy)
    backend.cancel()
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    assertTrue(replies.single().exceptionOrNull() is CancellationException)
    assertEquals(LoginStatus.Failed, login.state.value)
    source.requests.single()(Result.success(Unit))
    runCurrent()
    assertTrue(replies.single().isFailure)
    assertEquals(LoginStatus.Failed, login.state.value)
  }
}
