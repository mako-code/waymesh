// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.dataSource.deleteInactiveProfile
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock

@OptIn(ExperimentalCoroutinesApi::class)
class AccountActionTest {
  private val first = LoginProfile("one", "one", "", Tailcfg.UserProfile(), LocalUserID = "")
  private val second = first.copy(ID = "two", Name = "two")

  private class Source : UserSwitcherDataSource by mock<UserSwitcherDataSource>() {
    override val state = MutableStateFlow(Ipn.State.Running)
    override val netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
    val profileReads = mutableListOf<(Result<LoginProfile>) -> Unit>()
    val switches = mutableListOf<(Result<String>) -> Unit>()
    var adds = 0
    var addReply: ((Result<String>) -> Unit)? = null
    var addScope: CoroutineScope? = null

    override fun loadProfiles(
        scope: CoroutineScope,
        onProfiles: (Result<List<LoginProfile>>) -> Unit,
        onCurrentProfile: (Result<LoginProfile>) -> Unit,
    ) {
      profileReads.add(onCurrentProfile)
    }

    override fun switchProfile(
        scope: CoroutineScope,
        profile: LoginProfile,
        completionHandler: (Result<String>) -> Unit,
    ) {
      switches.add(completionHandler)
    }

    override fun addProfile(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit) {
      adds++
      addReply = completionHandler
      addScope = scope
    }
  }

  @After fun reset() = Dispatchers.resetMain()

  @Test
  fun failedSwitchReleasesTheGateAndDuplicateTapsAreIgnored() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      var failures = 0
      vm.switchProfile(first) { if (it.isFailure) failures++ }
      vm.switchProfile(second) { fail() }
      vm.addProfile { fail() }
      runCurrent()
      assertEquals(first.ID, vm.switchingTo.value)
      assertEquals(0, source.adds)
      val reply = source.switches.single()
      reply(Result.failure(IllegalStateException()))
      reply(Result.success("late"))
      runCurrent()
      assertEquals(1, failures)
      assertNull(vm.switchingTo.value)
      assertFalse(LoadingIndicator.isBusy)
      vm.switchProfile(second) {}
      runCurrent()
      assertEquals(2, source.switches.size)
    } finally {
      vm.viewModelScope.cancel()
    }
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
    source.switches.last()(Result.success("after Back"))
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
  }

  @Test
  fun earlierAccountReadCannotReplaceCurrentProfile() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      runCurrent()
      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertEquals(2, source.profileReads.size)
      source.profileReads.last()(Result.success(second))
      source.profileReads.first()(Result.success(first))
      assertEquals(second, vm.loggedInUser.value)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun currentProfileIsUnknownUntilItsReadSucceeds() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val logs = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock()
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      runCurrent()
      assertNull(vm.currentProfileId.value)
      source.profileReads.last()(Result.success(first.copy(ID = "")))
      assertEquals("", vm.currentProfileId.value)
      source.profileReads.last()(Result.success(first))
      assertEquals(first.ID, vm.currentProfileId.value)
      source.profileReads.last()(Result.failure(IllegalStateException()))
      assertNull(vm.currentProfileId.value)
    } finally {
      vm.viewModelScope.cancel()
      TSLog.libtailscaleWrapper = logs
    }
  }

  @Test
  fun removalAsksTheEngineWhichAccountIsCurrent() {
    var deletes = 0
    var reply: Result<String>? = null
    fun remove(id: String, current: Result<LoginProfile>) =
        deleteInactiveProfile(
            id,
            { it(current) },
            {
              deletes++
              it(Result.success(""))
            },
        ) {
          reply = it
        }
    remove("one", Result.success(first))
    assertTrue(reply!!.isFailure)
    remove("two", Result.failure(IllegalStateException()))
    assertTrue(reply!!.isFailure)
    assertEquals(0, deletes)
    remove("two", Result.success(first))
    assertTrue(reply!!.isSuccess)
    assertEquals(1, deletes)
  }

  @Test
  fun leavingWhileAddingAnAccountStillStartsItsSignIn() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val source = Source()
    val logins = mutableListOf<CoroutineScope>()
    val actions =
        object : LoginActionsDataSource {
          override fun login(
              scope: CoroutineScope,
              maskedPrefs: Ipn.MaskedPrefs?,
              authKey: String?,
              completionHandler: (Result<Unit>) -> Unit,
          ) {
            logins.add(scope)
          }
        }
    val vm = UserSwitcherViewModel(source, actions) { backgroundScope }
    vm.addProfile { fail() }
    runCurrent()
    vm.viewModelScope.cancel()
    runCurrent()
    assertSame(backgroundScope, source.addScope)
    source.addReply!!(Result.success(""))
    assertSame(backgroundScope, logins.single())
    assertFalse(LoadingIndicator.isBusy)
  }
}
