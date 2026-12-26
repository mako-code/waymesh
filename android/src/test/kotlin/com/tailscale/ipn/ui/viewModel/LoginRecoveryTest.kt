// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.LOGIN_HOST
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions

@OptIn(ExperimentalCoroutinesApi::class)
class LoginRecoveryTest {
  private val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
  private val state = MutableStateFlow(Ipn.State.NeedsLogin)
  private val pending = MutableStateFlow<String?>(null)
  private val accepted = Result.success(IpnState.Status("NeedsLogin", "https://login.example"))

  private fun TestScope.recover(client: Client) = backgroundScope.launch {
    recoverBrowserNotification(backgroundScope, { client }, state, pending)
  }

  @Test
  fun recoveryNeverUsesStatusFromBeforeAnAccountChange() = runTest {
    for (finished in listOf(false, true)) {
      val client = mock<Client>()
      recover(client)
      runCurrent()
      val read = argumentCaptor<(Result<IpnState.Status>) -> Unit>()
      verify(client).loginStatus(read.capture())
      val switch = CompletableDeferred<Result<Unit>>()
      AccountMutations.start(backgroundScope) { switch.await() }
      if (finished) switch.complete(Result.success(Unit))
      runCurrent()
      assertEquals(!finished, AccountMutations.state.value.busy)
      read.firstValue(accepted)
      runCurrent()
      verify(client, never()).startLoginInteractive(any())
      switch.complete(Result.success(Unit))
      runCurrent()
    }
  }

  @Test
  fun recoveryDoesNotProbeWhileSwitchingOrAfterASwitchDuringTheDelay() = runTest {
    var probes = 0
    val login = BrowserLogin(backgroundScope, recover = { probes++ })
    login.start { it(Result.success(Unit)) }
    runCurrent()
    val switch = CompletableDeferred<Result<Unit>>()
    AccountMutations.start(backgroundScope) { switch.await() }
    val client = mock<Client>()
    recover(client)
    runCurrent()
    verifyNoInteractions(client)
    switch.complete(Result.success(Unit))
    advanceTimeBy(1_201)
    assertEquals(0, probes)
    login.finish()
  }

  @Test
  fun validRecoveryStillProtectsTheInteractiveReplyAfterBrowserHandoff() = runTest {
    val client = mock<Client>()
    val observer = recover(client)
    runCurrent()
    val read = argumentCaptor<(Result<IpnState.Status>) -> Unit>()
    verify(client).loginStatus(read.capture())
    read.firstValue(accepted)
    runCurrent()
    val interactive = argumentCaptor<(Result<Unit>) -> Unit>()
    verify(client).startLoginInteractive(interactive.capture())
    observer.cancel()
    runCurrent()
    assertTrue(AccountMutations.state.value.busy)
    interactive.firstValue(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
  }

  @Test
  fun unavailablePlatformServicesDoNotCancelRetryTimer() = runTest {
    val login =
        BrowserLogin(
            this,
            diagnose = { throw SecurityException() },
            recover = { throw IllegalStateException() },
        )
    login.start { it(Result.success(Unit)) }
    advanceTimeBy(5001)
    assertEquals(LoginStatus.Delayed, login.state.value)
    advanceUntilIdle()
    assertEquals(LoginStatus.TimedOut, login.state.value)
    login.start { throw IllegalStateException() }
    assertEquals(LoginStatus.Failed, login.state.value)
  }

  @Test
  fun lateGenericErrorDoesNotReplaceDnsAdvice() = runTest {
    val login = BrowserLogin(this, diagnose = { LoginStatus.ControlDns })
    lateinit var complete: (Result<Unit>) -> Unit
    login.start { complete = it }
    advanceTimeBy(1501)
    complete(Result.failure(Exception()))
    advanceUntilIdle()
    assertEquals(LoginStatus.ControlDns, login.state.value)
  }

  @Test
  fun resolvesOnlyOfficialServersAndAcceptsOneWorkingFamily() {
    assertNull(loginDnsIssue("https://controlplane.tailscale.com/") { arrayOf(address) })
    assertNull(
        loginDnsIssue("https://custom.example") {
          error("Private server must not query Tailscale")
        },
    )
    assertEquals(
        LoginStatus.LoginDns,
        loginDnsIssue("") { if (it == LOGIN_HOST) emptyArray() else arrayOf(address) },
    )
    assertEquals(LoginStatus.ControlDns, loginDnsIssue("") { throw UnknownHostException() })
  }

  @Test
  fun filteredAnswersGiveSpecificAdviceAndImmediateRetry() = runTest {
    val blocked = arrayOf(InetAddress.getByName("0.0.0.0"), InetAddress.getByName("::"))
    val login = BrowserLogin(this, diagnose = { loginDnsIssue("") { blocked } })
    login.start { it(Result.success(Unit)) }
    advanceTimeBy(1501)
    assertEquals(LoginStatus.ControlDns, login.state.value)
    advanceUntilIdle()
    assertEquals(LoginStatus.ControlDns, login.state.value)
    login.start { it(Result.success(Unit)) }
    assertEquals(LoginStatus.Waiting, login.state.value)
    login.finish()
  }

  @Test
  fun lateDiagnosticAndCallbacksCannotOverwriteRetry() = runTest {
    val login =
        BrowserLogin(
            this,
            diagnose = {
              delay(4500)
              LoginStatus.Offline
            },
        )
    lateinit var stale: (Result<Unit>) -> Unit
    login.start { stale = it }
    advanceTimeBy(5001)
    assertEquals(LoginStatus.Delayed, login.state.value)
    login.start { it(Result.success(Unit)) }
    stale(Result.failure(Exception()))
    advanceTimeBy(1100)
    assertEquals(LoginStatus.Waiting, login.state.value)
    login.finish()
  }

  @Test
  fun missingEventTriggersOneRecoveryAndNormalHandoffDoesNoExtraWork() = runTest {
    var checks = 0
    var probes = 0
    val login =
        BrowserLogin(
            this,
            diagnose = {
              probes++
              null
            },
            recover = { checks++ },
        )
    login.start { it(Result.success(Unit)) }
    advanceTimeBy(1100)
    login.finish()
    advanceUntilIdle()
    assertEquals(0, checks)
    assertEquals(0, probes)
    login.start { it(Result.success(Unit)) }
    advanceTimeBy(5001)
    assertEquals(1, checks)
    assertEquals(1, probes)
    login.finish()
    assertEquals(LoginStatus.Idle, login.state.value)
  }
}
