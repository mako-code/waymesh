// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.dataSource.deleteInactiveProfile
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

@OptIn(ExperimentalCoroutinesApi::class)
class AccountActionTest {
  private val first = LoginProfile("one", "one", Tailcfg.UserProfile())
  private val second = first.copy(ID = "two", Name = "two")
  private val blank = first.copy(ID = "")
  private val originalLogger = TSLog.libtailscaleWrapper

  private class Source : UserSwitcherDataSource by mock<UserSwitcherDataSource>() {
    override val state = MutableStateFlow(Ipn.State.Running)
    override val prefs = MutableStateFlow<Ipn.Prefs?>(null)
    override val netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
    val listReads = mutableListOf<(Result<List<LoginProfile>>) -> Unit>()
    val profileReads = mutableListOf<(Result<LoginProfile>) -> Unit>()
    val switches = mutableListOf<(Result<String>) -> Unit>()
    var logouts = 0
    var adds = 0
    var addReply: ((Result<String>) -> Unit)? = null
    var addScope: CoroutineScope? = null

    override fun loadProfiles(
        scope: CoroutineScope,
        onProfiles: (Result<List<LoginProfile>>) -> Unit,
        onCurrentProfile: (Result<LoginProfile>) -> Unit,
    ) {
      listReads.add(onProfiles)
      profileReads.add(onCurrentProfile)
    }

    override fun logout(scope: CoroutineScope, completionHandler: (Result<String>) -> Unit) {
      logouts++
      completionHandler(Result.success(""))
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

  private fun Source.resolve(current: LoginProfile) {
    listReads.last()(Result.success(listOf(first, second)))
    profileReads.last()(Result.success(current))
  }

  @Before
  fun setUp() {
    Dispatchers.setMain(StandardTestDispatcher())
    TSLog.libtailscaleWrapper = mock()
  }

  @After
  fun tearDown() {
    TSLog.libtailscaleWrapper = originalLogger
    Dispatchers.resetMain()
  }

  @Test
  fun failedSwitchReleasesTheGateAndDuplicateTapsAreIgnored() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock()) { backgroundScope }
    val completions = mutableListOf<Result<String>>()
    val failure = IllegalStateException()
    try {
      runCurrent()
      source.resolve(blank)
      vm.switchProfile(first) { completions.add(it) }
      vm.switchProfile(second) { fail() }
      vm.addProfile { fail() }
      runCurrent()
      assertEquals(first.ID, vm.switchingTo.value)
      assertEquals(0, source.adds)
      // The stop preceding a switch can trigger another read before the switch replies.
      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      vm.switchProfile(second) { fail() }
      runCurrent()
      val reply = source.switches.single()
      reply(Result.failure(failure))
      reply(Result.success("late"))
      runCurrent()
      assertSame(failure, completions.single().exceptionOrNull())
      assertNull(vm.switchingTo.value)
      assertFalse(LoadingIndicator.isBusy)
      source.resolve(blank)
      vm.switchProfile(second) { completions.add(it) }
      runCurrent()
      assertEquals(2, source.switches.size)
    } finally {
      vm.viewModelScope.cancel()
    }
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
    source.switches.last()(Result.success("after Back"))
    runCurrent()
    assertSame(failure, completions.single().exceptionOrNull())
    assertFalse(LoadingIndicator.isBusy)
  }

  @Test
  fun backReleasesTheOverlayButOnlyBackendCompletionAllowsAnotherSwitch() = runTest {
    val old = Source()
    val original = UserSwitcherViewModel(old, mock()) { backgroundScope }
    runCurrent()
    old.resolve(first)
    original.switchProfile(second) { fail("screen is gone") }
    runCurrent()
    original.viewModelScope.cancel()
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)

    val source = Source()
    val reopened = UserSwitcherViewModel(source, mock()) { backgroundScope }
    try {
      runCurrent()
      assertEquals(AccountProfiles.Loading, reopened.profiles.value)
      reopened.switchProfile(first) { fail("overlapping switch") }
      reopened.logout { fail("overlapping logout") }
      runCurrent()
      assertEquals(0, source.logouts)
      assertTrue(source.switches.isEmpty())
      assertFalse(LoadingIndicator.isBusy)

      // Stopped to stopped may produce no other notification.
      val finish = old.switches.single()
      finish(Result.success(""))
      runCurrent()
      assertEquals(1, source.profileReads.size)
      source.resolve(second)
      val replies = mutableListOf<Result<String>>()
      reopened.switchProfile(first) { replies.add(it) }
      runCurrent()
      finish(Result.failure(IllegalStateException("duplicate")))
      runCurrent()
      assertTrue(AccountMutations.state.value.busy)
      assertTrue(LoadingIndicator.isBusy)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertEquals("done", replies.single().getOrThrow())
      assertFalse(AccountMutations.state.value.busy)
      assertFalse(LoadingIndicator.isBusy)
    } finally {
      reopened.viewModelScope.cancel()
    }
  }

  @Test
  fun aRetainedScreenCannotLogOutTheNewAccountBeforeItsRefreshRuns() = runTest {
    val source = Source()
    val retained = UserSwitcherViewModel(source, mock()) { backgroundScope }
    try {
      runCurrent()
      source.resolve(first)
      // Queue logout ahead of the refresh, then finish the switch before either runs.
      retained.logout { fail("stale logout completed") }
      assertNotNull(AccountMutations.start(backgroundScope) { Result.success(Unit) })
      assertFalse(AccountMutations.state.value.busy)
      runCurrent()
      assertEquals(0, source.logouts)
      assertEquals(AccountProfiles.Loading, retained.profiles.value)

      source.resolve(second)
      retained.logout {}
      runCurrent()
      assertEquals(1, source.logouts)
    } finally {
      retained.viewModelScope.cancel()
    }
  }

  @Test
  fun changingServersInvalidatesQueuedActionsAndLateReads() = runTest {
    val source = Source()
    val old = Ipn.Prefs(ControlURL = "https://one.example")
    source.prefs.value = old
    val vm = UserSwitcherViewModel(source, mock()) { backgroundScope }
    try {
      runCurrent()
      source.resolve(first)
      source.prefs.value = old.copy(CorpDNS = true)
      runCurrent()
      assertEquals(1, source.profileReads.size)

      vm.logout { fail("stale logout completed") }
      source.prefs.value = old.copy(ControlURL = "https://two.example")
      runCurrent()
      assertEquals(0, source.logouts)
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      val delayed = source.profileReads.last()
      source.listReads.last()(Result.success(listOf(first)))
      val server = "https://three.example"
      source.prefs.value = old.copy(ControlURL = server)
      runCurrent()
      assertEquals(3, source.profileReads.size)
      val updated = first.copy(ControlURL = server)
      source.profileReads.last()(Result.success(updated))
      source.listReads.last()(Result.success(listOf(updated)))
      delayed(Result.success(first))
      assertEquals(AccountProfiles.Ready(listOf(updated), updated), vm.profiles.value)

      vm.switchProfile(second) { assertEquals("done", it.getOrThrow()) }
      runCurrent()
      source.prefs.value = old
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      assertEquals(3, source.profileReads.size)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertEquals(4, source.profileReads.size)
      source.resolve(second)
      assertEquals(second, (vm.profiles.value as AccountProfiles.Ready).current)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun earlierAccountReadCannotReplaceCurrentProfile() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      runCurrent()
      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertEquals(2, source.profileReads.size)
      source.profileReads.last()(Result.success(second))
      source.profileReads.first()(Result.success(first))
      source.listReads.first()(Result.success(listOf(first)))
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      source.listReads.last()(Result.success(listOf(second)))
      assertEquals(AccountProfiles.Ready(listOf(second), second), vm.profiles.value)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun currentProfileIsUnknownUntilItsReadSucceeds() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      source.resolve(first)
      assertEquals(first, (vm.profiles.value as AccountProfiles.Ready).loggedInUser)
      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      val replies = mutableListOf<Result<String>>()
      source.listReads.last()(Result.success(listOf(first)))
      vm.logout { replies.add(it) }
      runCurrent()
      assertTrue(replies.single().isFailure)
      source.profileReads.last()(Result.failure(IllegalStateException()))
      assertEquals(AccountProfiles.Failed, vm.profiles.value)
      vm.logout { replies.add(it) }
      runCurrent()
      assertEquals(2, replies.size)
      assertTrue(replies.last().isFailure)
      assertEquals(0, source.logouts)
      assertFalse(LoadingIndicator.isBusy)

      vm.loadProfiles()
      source.profileReads.last()(Result.success(blank))
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      source.listReads.last()(Result.success(emptyList()))
      val loaded = vm.profiles.value as AccountProfiles.Ready
      assertEquals("", loaded.current.ID)
      assertNull(loaded.loggedInUser)
      assertTrue(loaded.firstLogin)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun failedListClearsOldRowsAndRequiresRetryBeforeChoosingAddOrLogin() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock())
    try {
      runCurrent()
      source.resolve(first)
      vm.loadProfiles()
      source.listReads.last()(Result.failure(IllegalStateException()))
      assertEquals(AccountProfiles.Failed, vm.profiles.value)
      source.profileReads.last()(Result.success(blank))
      assertEquals(AccountProfiles.Failed, vm.profiles.value)
      source.listReads.last()(Result.success(emptyList()))
      assertEquals(AccountProfiles.Failed, vm.profiles.value)

      vm.loadProfiles()
      source.profileReads.last()(Result.success(blank))
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      source.listReads.last()(Result.success(listOf(second)))
      val loaded = vm.profiles.value as AccountProfiles.Ready
      assertEquals(listOf(second), loaded.users)
      assertNull(loaded.loggedInUser)
      assertFalse(loaded.firstLogin)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun removalAsksTheEngineWhichAccountIsCurrent() {
    var deletes = 0
    fun remove(id: String, current: Result<LoginProfile>): Result<String> {
      val replies = mutableListOf<Result<String>>()
      deleteInactiveProfile(
          id,
          { it(current) },
          { false },
          {
            deletes++
            it(Result.success(""))
          },
      ) {
        replies.add(it)
      }
      return replies.single()
    }
    assertTrue(remove("one", Result.success(first)).isFailure)
    val error = IllegalStateException("profile read")
    assertSame(error, remove("two", Result.failure(error)).exceptionOrNull())
    assertEquals(0, deletes)
    assertTrue(remove("two", Result.success(first)).isSuccess)
    assertEquals(1, deletes)
  }

  @Test
  fun enrollmentWhileCheckingTheCurrentProfilePreventsRemoval() {
    var managed = false
    lateinit var reply: (Result<LoginProfile>) -> Unit
    val completions = mutableListOf<Result<String>>()
    deleteInactiveProfile(
        second.ID,
        { reply = it },
        { managed },
        { fail("unexpected delete") },
    ) {
      completions.add(it)
    }
    managed = true
    reply(Result.success(first))
    assertTrue(completions.single().isFailure)
  }

  @Test
  fun backDuringFormProfileReadBlocksSwitchingThroughInteractiveLogin() = runTest {
    val client = mock<Client>()
    var connects = 0
    var foregroundStarts = 0
    val actions = LoginActionsDataSourceImpl({ client }, { foregroundStarts++ })
    val form = CoroutineScope(coroutineContext + Job())
    val screen = CoroutineScope(coroutineContext + Job())
    val tracked =
        TrackedLoginDataSource(BrowserLogin(screen), actions, actions, { connects++ }) {
          backgroundScope
        }
    val source = Source()
    val accounts = UserSwitcherViewModel(source, actions, { fail() }) { backgroundScope }
    val server = "https://hs.example.com"
    try {
      runCurrent()
      source.resolve(first)
      tracked.loginWithCustomControlURL(form, server) { fail("form closed") }
      assertTrue(AccountMutations.state.value.busy)
      assertEquals(1, connects)
      runCurrent()
      val read = argumentCaptor<(Result<LoginProfile>) -> Unit>()
      verify(client).currentProfile(read.capture())
      form.cancel()
      screen.cancel()
      accounts.switchProfile(second) { fail("overlapping switch") }
      runCurrent()
      assertTrue(source.switches.isEmpty())
      assertTrue(AccountMutations.state.value.busy)

      read.firstValue(Result.success(first))
      read.firstValue(Result.success(blank))
      runCurrent()
      val add = argumentCaptor<(Result<String>) -> Unit>()
      verify(client).addProfile(add.capture())
      assertEquals(0, foregroundStarts)
      assertTrue(AccountMutations.state.value.busy)
      add.firstValue(Result.success(""))
      add.firstValue(Result.success("late"))
      runCurrent()
      val prefs = argumentCaptor<Ipn.MaskedPrefs>()
      val start = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).editPrefsAndStart(prefs.capture(), isNull(), start.capture())
      assertEquals(server, prefs.firstValue.ControlURL)
      assertEquals(1, connects)
      assertEquals(1, foregroundStarts)
      assertTrue(AccountMutations.state.value.busy)

      start.firstValue(Result.success(Unit))
      start.firstValue(Result.success(Unit))
      runCurrent()
      val interactive = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).startLoginInteractive(interactive.capture())
      assertTrue(AccountMutations.state.value.busy)
      interactive.firstValue(Result.success(Unit))
      runCurrent()
      assertFalse(AccountMutations.state.value.busy)
      source.resolve(blank)
      accounts.switchProfile(second) {}
      runCurrent()
      interactive.firstValue(Result.failure(IllegalStateException("late")))
      runCurrent()
      assertTrue(AccountMutations.state.value.busy)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertFalse(AccountMutations.state.value.busy)
    } finally {
      form.cancel()
      screen.cancel()
      accounts.viewModelScope.cancel()
    }
  }

  @Test
  fun accountLoginClearsAnOldHoldButAnInteractiveTimeoutPreservesANewerDisconnect() = runTest {
    val source = Source()
    val client = mock<Client>()
    var held = true
    val actions = LoginActionsDataSourceImpl({ client }, { assertFalse(held) })
    val vm = UserSwitcherViewModel(source, actions, { held = false }) { backgroundScope }
    try {
      runCurrent()
      source.resolve(blank)
      vm.login()
      runCurrent()
      val start = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).editPrefsAndStart(any(), isNull(), start.capture())
      assertFalse(held)
      held = true
      vm.login()
      start.firstValue(Result.success(Unit))
      runCurrent()
      val interactive = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).startLoginInteractive(interactive.capture())
      assertTrue(AccountMutations.state.value.busy)
      interactive.firstValue(Result.failure(IllegalStateException("timeout")))
      runCurrent()
      assertTrue(held)
      assertFalse(AccountMutations.state.value.busy)
      assertFalse(LoadingIndicator.isBusy)
      assertEquals(ErrorDialogType.LOGIN_FAILED, vm.errorDialog.value)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun leavingWhileAddingAnAccountStillStartsItsSignIn() = runTest {
    val source = Source()
    val logins = mutableListOf<CoroutineScope>()
    lateinit var finishLogin: (Result<Unit>) -> Unit
    val actions =
        object : LoginActionsDataSource {
          override fun login(
              scope: CoroutineScope,
              maskedPrefs: Ipn.MaskedPrefs?,
              authKey: String?,
              completionHandler: (Result<Unit>) -> Unit,
          ) {
            logins.add(scope)
            finishLogin = completionHandler
          }
        }
    var connects = 0
    val vm = UserSwitcherViewModel(source, actions, { connects++ }) { backgroundScope }
    runCurrent()
    source.resolve(first)
    vm.addProfile { fail() }
    vm.login()
    runCurrent()
    assertEquals(1, connects)
    vm.viewModelScope.cancel()
    runCurrent()
    assertSame(backgroundScope, source.addScope)
    source.addReply!!(Result.success(""))
    source.addReply!!(Result.success("duplicate"))
    runCurrent()
    assertSame(backgroundScope, logins.single())
    assertEquals(1, connects)
    assertFalse(LoadingIndicator.isBusy)
    assertTrue(AccountMutations.state.value.busy)
    finishLogin(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
  }
}
