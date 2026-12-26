// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.SetupStep
import com.tailscale.ipn.ui.view.setupStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CurrentProfileTest {
  private val first = LoginProfile("one", "one", Tailcfg.UserProfile())
  private val second = first.copy(ID = "two")
  private val blank = first.copy(ID = "", ControlURL = "https://control.example")
  private val state = MutableStateFlow(Ipn.State.Running)
  private val self = MutableStateFlow<Tailcfg.Node?>(Tailcfg.Node(StableID = "self"))
  private val prefs = MutableStateFlow<Ipn.Prefs?>(null)
  private val requests = mutableListOf<(Result<LoginProfile>) -> Unit>()

  private fun TestScope.observe() =
      currentProfileUpdates(state, self, prefs) { awaitSingleCallback { requests.add(it) } }
          .stateIn(backgroundScope, SharingStarted.Eagerly, null)

  private fun CurrentProfile.setup() = setupStep(true, true, state, false, needsLogin)

  @Test
  fun aServerChangeInvalidatesTheRenderedProfileBeforeTheNextRead() = runTest {
    val old = Ipn.Prefs(ControlURL = "https://one.example")
    prefs.value = old
    val current = observe()
    runCurrent()
    requests.single()(Result.success(first.copy(ControlURL = old.ControlURL)))
    runCurrent()
    val rendered = requireNotNull(current.value)
    prefs.value = old.copy(ShieldsUp = true)
    runCurrent()
    assertEquals(1, requests.size)
    assertTrue(rendered.matches(state.value, self.value, prefs.value?.ControlURL))

    prefs.value = old.copy(ControlURL = "https://two.example")
    assertFalse(rendered.matches(state.value, self.value, prefs.value?.ControlURL))
    runCurrent()
    assertNull(current.value?.user)
    assertEquals(2, requests.size)
    val updated = first.copy(ControlURL = prefs.value?.ControlURL)
    requests.last()(Result.success(updated))
    runCurrent()
    assertEquals(updated, current.value?.user)
  }

  @Test
  fun stoppedOffersConnectDuringAReadAndAfterFailureUntilABlankIsConfirmed() = runTest {
    state.value = Ipn.State.Stopped
    self.value = null
    val current = observe()
    runCurrent()
    val checking = requireNotNull(current.value)
    assertTrue(checking.matches(state.value, self.value, prefs.value?.ControlURL))
    assertNull(checking.user)
    assertFalse(checking.needsLogin)
    assertEquals(SetupStep.Paused, checking.setup())

    requests.single()(Result.failure(IllegalStateException("profile unavailable")))
    runCurrent()
    assertSame(checking, current.value)
    advanceTimeBy(1_000)
    runCurrent()
    requests.last()(Result.success(blank))
    runCurrent()
    val signedOut = requireNotNull(current.value)
    assertNull(signedOut.user)
    assertEquals(blank, signedOut.profile)
    assertTrue(signedOut.needsLogin)
    assertEquals(SetupStep.SignIn, signedOut.setup())
  }

  @Test
  fun needsLoginAllowsRenewalEvenIfTheReadFailsOrTheProfileIsNonempty() = runTest {
    state.value = Ipn.State.NeedsLogin
    self.value = null
    val current = observe()
    runCurrent()
    requests.single()(Result.failure(IllegalStateException()))
    runCurrent()
    assertEquals(SetupStep.SignIn, current.value?.setup())
    advanceTimeBy(1_000)
    runCurrent()
    requests.last()(Result.success(first))
    runCurrent()
    assertEquals(first, current.value?.user)
    assertEquals(SetupStep.SignIn, current.value?.setup())
  }

  @Test
  fun anOldLoginButtonIsInvalidAsSoonAsASwitchStartsAndAfterItEnds() = runTest {
    state.value = Ipn.State.Stopped
    self.value = null
    val current = observe()
    runCurrent()
    requests.single()(Result.success(blank))
    runCurrent()
    val rendered = requireNotNull(current.value)
    assertTrue(rendered.needsLogin)
    assertTrue(rendered.matches(state.value, self.value, prefs.value?.ControlURL))
    assertFalse(rendered.matches(Ipn.State.Running, self.value, prefs.value?.ControlURL))
    assertFalse(
        rendered.matches(state.value, Tailcfg.Node(StableID = "new"), prefs.value?.ControlURL),
    )

    val reply = CompletableDeferred<Result<String>>()
    AccountMutations.start(backgroundScope) { reply.await() }
    // The collector has not yet handled the invalidation.
    assertSame(rendered, current.value)
    assertFalse(rendered.matches(state.value, self.value, prefs.value?.ControlURL))
    state.value = Ipn.State.NeedsLogin
    runCurrent()
    assertNull(current.value)
    state.value = Ipn.State.Stopped
    runCurrent()
    assertNull(current.value)
    assertEquals(1, requests.size)
    reply.complete(Result.success("switched"))
    runCurrent()
    assertFalse(rendered.matches(state.value, self.value, prefs.value?.ControlURL))
    assertEquals(SetupStep.Paused, current.value?.setup())
    requests.last()(Result.success(second))
    runCurrent()
    assertEquals(second, current.value?.user)
    assertEquals(SetupStep.Paused, current.value?.setup())
  }

  @Test
  fun changingIdentityImmediatelyDropsTheOwnerAndFailedReadsRetryWithoutAnotherEvent() = runTest {
    val current = observe()
    runCurrent()
    requests.single()(Result.success(first))
    runCurrent()
    assertEquals(first, current.value?.user)
    self.value = self.value!!.copy(Endpoints = listOf("127.0.0.1:123"))
    runCurrent()
    assertEquals(1, requests.size)
    self.value = self.value!!.copy(StableID = "other")
    runCurrent()
    assertNull(current.value?.user)
    requests.last()(Result.failure(IllegalStateException("profile unavailable")))
    runCurrent()
    assertNull(current.value?.user)
    assertEquals(2, requests.size)
    advanceTimeBy(1_000)
    runCurrent()
    assertEquals(3, requests.size)
    requests.last()(Result.success(second))
    runCurrent()
    assertEquals(second, current.value?.user)
  }

  @Test
  fun lateRepliesAndOldRetriesCannotReplaceAConfirmedBlankProfile() = runTest {
    val current = observe()
    runCurrent()
    val late = requests.single()
    self.value = self.value!!.copy(User = 123)
    runCurrent()
    assertEquals(2, requests.size)
    requests.last()(Result.failure(IllegalStateException()))
    runCurrent()
    state.value = Ipn.State.NeedsLogin
    runCurrent()
    requests.last()(Result.success(blank))
    runCurrent()
    late(Result.success(first))
    advanceTimeBy(60_000)
    runCurrent()
    assertEquals(blank, current.value?.profile)
    assertEquals(3, requests.size)
  }

  @Test
  fun stoppedToStoppedSwitchWithoutANewMapForcesAFreshReadEvenOnFailure() = runTest {
    state.value = Ipn.State.Stopped
    self.value = null
    val current = observe()
    runCurrent()
    requests.single()(Result.success(first))
    runCurrent()
    assertEquals(first, current.value?.user)

    val reply = CompletableDeferred<Result<String>>()
    AccountMutations.start(backgroundScope) { reply.await() }
    runCurrent()
    assertNull(current.value)
    assertEquals(1, requests.size)
    reply.complete(Result.failure(IllegalStateException("lost response")))
    runCurrent()
    assertEquals(2, requests.size)
    assertNull(current.value?.user)
    assertEquals(false, current.value?.needsLogin)
    requests.last()(Result.success(second))
    runCurrent()
    assertEquals(second, current.value?.user)
  }
}
