// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.IncompleteProfileSwitch
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.SwitchedProfileVpnFailure
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.dataSource.deleteInactiveProfile
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.view.ErrorDialogType
import com.tailscale.ipn.ui.view.collectAccountCompletions
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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

  private class Screen : LifecycleOwner {
    override val lifecycle = LifecycleRegistry.createUnsafe(this)
  }

  private class Logins : LoginActionsDataSource {
    val scopes = mutableListOf<CoroutineScope>()
    var prefs: Ipn.MaskedPrefs? = null
    lateinit var reply: (Result<Unit>) -> Unit

    override fun login(
        scope: CoroutineScope,
        maskedPrefs: Ipn.MaskedPrefs?,
        authKey: String?,
        completionHandler: (Result<Unit>) -> Unit,
    ) {
      scopes.add(scope)
      prefs = maskedPrefs
      reply = completionHandler
    }
  }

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
    lateinit var deleteReply: (Result<String>) -> Unit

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

    override fun deleteProfile(
        scope: CoroutineScope,
        profile: LoginProfile,
        completionHandler: (Result<String>) -> Unit,
    ) {
      deleteReply = completionHandler
    }
  }

  private fun Source.resolve(
      current: LoginProfile,
      users: List<LoginProfile> = listOf(first, second),
  ) {
    listReads.last()(Result.success(users))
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
  fun accountLoginAndAddOnlyAttachTvOnRunningAndLeaveNavigationAlone() = runTest {
    for (tv in listOf(false, true)) {
      val source = Source().apply { state.value = Ipn.State.NeedsLogin }
      val actions = Logins()
      val login = TvAccountLogin(backgroundScope, source.state)
      val vm = UserSwitcherViewModel(source, actions, {}, login.takeIf { tv }) { backgroundScope }
      val screen = Screen()
      var attachments = 0
      screen.lifecycle.currentState = Lifecycle.State.RESUMED
      backgroundScope.launch { login.attachWhenRunning(screen.lifecycle) { attachments++ } }
      try {
        runCurrent()
        source.resolve(blank, emptyList())
        vm.login()
        runCurrent()
        // Approval can arrive before the interactive request returns.
        source.state.value = Ipn.State.Running
        runCurrent()
        assertEquals(0, attachments)
        assertNull(vm.completion.value)

        actions.reply(Result.success(Unit))
        runCurrent()
        assertEquals(if (tv) 1 else 0, attachments)
        source.resolve(first)
        vm.addProfile()
        runCurrent()
        source.addReply!!(Result.failure(IllegalStateException()))
        runCurrent()
        assertEquals(ErrorDialogType.ADD_PROFILE_FAILED, vm.errorDialog.value)
        assertEquals(1, actions.scopes.size)
        assertEquals(if (tv) 1 else 0, attachments)

        vm.clearErrorDialog()
        source.resolve(first)
        vm.addProfile()
        runCurrent()
        source.addReply!!(Result.success(""))
        runCurrent()
        assertEquals(2, actions.scopes.size)
        actions.reply(Result.success(Unit))
        runCurrent()
        // The last Running value still belongs to the old profile.
        assertEquals(if (tv) 1 else 0, attachments)
        source.state.value = Ipn.State.NeedsLogin
        runCurrent()
        assertEquals(if (tv) 1 else 0, attachments)
        source.state.value = Ipn.State.Running
        runCurrent()
        assertEquals(if (tv) 2 else 0, attachments)
        assertNull(vm.completion.value)
      } finally {
        screen.lifecycle.currentState = Lifecycle.State.DESTROYED
        vm.viewModelScope.cancel()
      }
    }
  }

  @Test
  fun failedOrReplacedTvLoginCannotAttachADifferentAccount() = runTest {
    val source = Source().apply { state.value = Ipn.State.NeedsLogin }
    val login = TvAccountLogin(backgroundScope, source.state)
    val actions = Logins()
    val vm = UserSwitcherViewModel(source, actions, {}, login) { backgroundScope }
    val screen = Screen()
    screen.lifecycle.currentState = Lifecycle.State.RESUMED
    backgroundScope.launch {
      login.attachWhenRunning(screen.lifecycle) { fail("unexpected tunnel") }
    }
    try {
      for (accepted in listOf(false, true)) {
        source.state.value = Ipn.State.NeedsLogin
        runCurrent()
        source.resolve(blank, emptyList())
        vm.login()
        runCurrent()
        assertEquals(if (accepted) 2 else 1, actions.scopes.size)
        actions.reply(
            if (accepted) Result.success(Unit) else Result.failure(IllegalStateException()),
        )
        runCurrent()
        if (accepted) AccountMutations.start(backgroundScope) { Result.success(Unit) }
        source.state.value = Ipn.State.Running
        runCurrent()
        vm.clearErrorDialog()
      }
    } finally {
      screen.lifecycle.currentState = Lifecycle.State.DESTROYED
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun aRetainedSwitchDeliversItsWarningOnceAndLogoutReturnsHomeOnResume() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock()) { backgroundScope }
    val screen = Screen()
    var homes = 0
    val warnings = mutableListOf<Int>()
    try {
      runCurrent()
      source.resolve(first)
      vm.switchProfile(second)
      runCurrent()
      source.switches.single()(Result.failure(IncompleteProfileSwitch(IllegalStateException())))
      runCurrent()
      screen.lifecycle.currentState = Lifecycle.State.STARTED
      backgroundScope.launch {
        screen.lifecycle.collectAccountCompletions(vm.completion, { homes++ }) {
          warnings.add(it)
        }
      }
      runCurrent()
      assertTrue(warnings.isEmpty())
      screen.lifecycle.currentState = Lifecycle.State.RESUMED
      runCurrent()
      assertEquals(listOf(R.string.account_switched_incomplete), warnings)
      for (reconnect in listOf(false, true)) {
        source.resolve(second)
        vm.switchProfile(first)
        runCurrent()
        source.switches.last()(Result.failure(SwitchedProfileVpnFailure(reconnect)))
        runCurrent()
        assertEquals(
            if (reconnect) R.string.account_switched_reconnect_failed
            else R.string.account_switched_pause_failed,
            warnings.last(),
        )
      }
      source.resolve(first)
      vm.logout()
      screen.lifecycle.currentState = Lifecycle.State.STARTED
      runCurrent()
      assertEquals(0, homes)
      screen.lifecycle.currentState = Lifecycle.State.RESUMED
      runCurrent()
      assertEquals(1, homes)
      assertEquals(3, warnings.size)
      assertNull(vm.completion.value)
    } finally {
      screen.lifecycle.currentState = Lifecycle.State.DESTROYED
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun deletingAnInactiveAccountRefreshesProfilesWithoutChangingTheSender() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock()) { backgroundScope }
    val inactive = first.copy(ID = "three", Name = "three")
    try {
      runCurrent()
      source.resolve(first, listOf(first, second, inactive))
      val initial = AccountMutations.state.value
      assertNotNull(initial.identity)
      vm.deleteProfile(inactive)
      runCurrent()
      val deleting = AccountMutations.state.value
      assertTrue(deleting.busy)
      assertSame(initial.identity, deleting.identity)
      source.deleteReply(Result.success(""))
      runCurrent()
      val refreshed = AccountMutations.state.value
      assertNotSame(initial, refreshed)
      assertFalse(refreshed.busy)
      assertSame(initial.identity, refreshed.identity)
      assertEquals(2, source.profileReads.size)

      source.resolve(first)
      vm.switchProfile(second)
      runCurrent()
      assertNull(AccountMutations.state.value.identity)
      source.switches.single()(Result.success(""))
      runCurrent()
      assertNotNull(AccountMutations.state.value.identity)
      assertNotSame(initial.identity, AccountMutations.state.value.identity)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun homeLoginHoldsTheAccountThroughTheInteractiveReplyEvenAfterHandoff() = runTest {
    val client = mock<Client>()
    val actions = LoginActionsDataSourceImpl({ client }, {})
    val source = Source()
    val vm = UserSwitcherViewModel(source, actions) { backgroundScope }
    val browser = BrowserLogin(backgroundScope)
    var connects = 0
    try {
      runCurrent()
      source.resolve(first)
      browser.startFromHome(actions, appScope = backgroundScope) { connects++ }
      assertTrue(AccountMutations.state.value.busy)
      assertEquals(1, connects)
      runCurrent()
      val start = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).editPrefsAndStart(any(), isNull(), start.capture())
      vm.switchProfile(second)
      runCurrent()
      assertTrue(source.switches.isEmpty())
      start.firstValue(Result.success(Unit))
      runCurrent()
      val interactive = argumentCaptor<(Result<Unit>) -> Unit>()
      verify(client).startLoginInteractive(interactive.capture())
      browser.finish()
      browser.startFromHome(actions, appScope = backgroundScope) { fail("still logging in") }
      vm.logout()
      runCurrent()
      assertEquals(LoginStatus.Idle, browser.state.value)
      assertEquals(0, source.logouts)
      assertTrue(AccountMutations.state.value.busy)
      interactive.firstValue(Result.success(Unit))
      runCurrent()
      assertFalse(AccountMutations.state.value.busy)
      assertEquals(LoginStatus.Idle, browser.state.value)
      assertEquals(2, source.profileReads.size)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun homeRecoveryBelongsToTheAccountThatFinishedTheRequest() = runTest {
    val app =
        CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
    for (change in listOf(false, true)) {
      val actions = Logins()
      var probes = 0
      val browser = BrowserLogin(backgroundScope, recover = { probes++ })
      browser.startFromHome(actions, appScope = app) {}
      runCurrent()
      actions.reply(Result.success(Unit))
      assertFalse(AccountMutations.state.value.busy)
      // The application can complete a switch before the main dispatcher observes login.
      if (change) AccountMutations.start(app) { Result.success(Unit) }
      advanceTimeBy(1_201)
      assertEquals(if (change) 0 else 1, probes)
      browser.finish()
    }
  }

  @Test
  fun homeRetriesRespectBothTheBrowserWaitAndOutstandingBackendWork() = runTest {
    val actions = Logins()
    val browser = BrowserLogin(backgroundScope, diagnose = { LoginStatus.Offline })
    val prefs = Ipn.MaskedPrefs().apply { ControlURL = "https://controlplane.tailscale.com" }
    var connects = 0
    fun submit() = browser.startFromHome(actions, prefs, backgroundScope) { connects++ }
    submit()
    assertEquals(prefs.ControlURL, actions.prefs?.ControlURL)
    actions.reply(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    submit()
    assertEquals(1, connects)
    advanceTimeBy(1_501)
    assertEquals(LoginStatus.Offline, browser.state.value)
    submit()
    assertEquals(2, connects)
    advanceTimeBy(30_001)
    assertTrue(AccountMutations.state.value.busy)
    submit()
    assertEquals(2, connects)
    assertEquals(LoginStatus.Offline, browser.state.value)
    actions.reply(Result.failure(IllegalStateException("late failure")))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    assertEquals(LoginStatus.Offline, browser.state.value)
  }

  @Test
  fun failedSwitchReleasesTheGateAndDuplicateTapsAreIgnored() = runTest {
    val source = Source()
    val vm = UserSwitcherViewModel(source, mock()) { backgroundScope }
    try {
      runCurrent()
      source.resolve(blank)
      vm.switchProfile(first)
      vm.switchProfile(second)
      vm.addProfile()
      runCurrent()
      assertEquals(first.ID, vm.switchingTo.value)
      assertEquals(0, source.adds)
      // The stop preceding a switch can trigger another read before the switch replies.
      source.state.value = Ipn.State.Stopped
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      vm.switchProfile(second)
      runCurrent()
      val reply = source.switches.single()
      reply(Result.failure(IllegalStateException()))
      reply(Result.success("late"))
      runCurrent()
      assertEquals(ErrorDialogType.SWITCH_USER_FAILED, vm.errorDialog.value)
      vm.clearErrorDialog()
      assertNull(vm.completion.value)
      assertNull(vm.switchingTo.value)
      assertFalse(LoadingIndicator.isBusy)
      source.resolve(blank)
      vm.switchProfile(second)
      runCurrent()
      assertEquals(2, source.switches.size)
    } finally {
      vm.viewModelScope.cancel()
    }
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)
    source.switches.last()(Result.success("after Back"))
    runCurrent()
    assertNull(vm.completion.value)
    assertNull(vm.errorDialog.value)
    assertFalse(LoadingIndicator.isBusy)
  }

  @Test
  fun backReleasesTheOverlayButOnlyBackendCompletionAllowsAnotherSwitch() = runTest {
    val old = Source()
    val original = UserSwitcherViewModel(old, mock()) { backgroundScope }
    runCurrent()
    old.resolve(first)
    original.switchProfile(second)
    runCurrent()
    original.viewModelScope.cancel()
    runCurrent()
    assertFalse(LoadingIndicator.isBusy)

    val source = Source()
    val reopened = UserSwitcherViewModel(source, mock()) { backgroundScope }
    try {
      runCurrent()
      assertEquals(AccountProfiles.Loading, reopened.profiles.value)
      reopened.switchProfile(first)
      reopened.logout()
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
      assertNull(original.completion.value)
      assertNull(reopened.completion.value)
      reopened.switchProfile(first)
      runCurrent()
      finish(Result.failure(IllegalStateException("duplicate")))
      runCurrent()
      assertTrue(AccountMutations.state.value.busy)
      assertTrue(LoadingIndicator.isBusy)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertEquals(AccountCompletion.Home, reopened.completion.value)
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
      retained.logout()
      assertNotNull(AccountMutations.start(backgroundScope) { Result.success(Unit) })
      assertFalse(AccountMutations.state.value.busy)
      runCurrent()
      assertEquals(0, source.logouts)
      assertNull(retained.completion.value)
      assertNull(retained.errorDialog.value)
      assertEquals(AccountProfiles.Loading, retained.profiles.value)

      source.resolve(second)
      retained.logout()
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

      vm.logout()
      source.prefs.value = old.copy(ControlURL = "https://two.example")
      runCurrent()
      assertEquals(0, source.logouts)
      assertNull(vm.completion.value)
      assertNull(vm.errorDialog.value)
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

      vm.switchProfile(second)
      runCurrent()
      source.prefs.value = old
      runCurrent()
      assertEquals(AccountProfiles.Loading, vm.profiles.value)
      assertEquals(3, source.profileReads.size)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertEquals(AccountCompletion.Home, vm.completion.value)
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
      source.listReads.last()(Result.success(listOf(first)))
      vm.logout()
      runCurrent()
      assertEquals(ErrorDialogType.LOGOUT_FAILED, vm.errorDialog.value)
      vm.clearErrorDialog()
      source.profileReads.last()(Result.failure(IllegalStateException()))
      assertEquals(AccountProfiles.Failed, vm.profiles.value)
      vm.logout()
      runCurrent()
      assertEquals(ErrorDialogType.LOGOUT_FAILED, vm.errorDialog.value)
      assertNull(vm.completion.value)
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
    val source = Source()
    val tvLogin = TvAccountLogin(backgroundScope, source.state)
    val activity = Screen()
    activity.lifecycle.currentState = Lifecycle.State.RESUMED
    var attachments = 0
    backgroundScope.launch { tvLogin.attachWhenRunning(activity.lifecycle) { attachments++ } }
    val tracked =
        TrackedLoginDataSource(
            BrowserLogin(screen, tvLogin = tvLogin),
            actions,
            actions,
            { connects++ },
        ) {
          backgroundScope
        }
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
      accounts.switchProfile(second)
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
      source.state.value = Ipn.State.NeedsLogin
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
      assertEquals(0, attachments)
      source.state.value = Ipn.State.Running
      runCurrent()
      assertEquals(1, attachments)
      source.resolve(blank)
      accounts.switchProfile(second)
      runCurrent()
      interactive.firstValue(Result.failure(IllegalStateException("late")))
      runCurrent()
      assertTrue(AccountMutations.state.value.busy)
      source.switches.single()(Result.success("done"))
      runCurrent()
      assertFalse(AccountMutations.state.value.busy)
    } finally {
      activity.lifecycle.currentState = Lifecycle.State.DESTROYED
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
      assertNull(vm.completion.value)
    } finally {
      vm.viewModelScope.cancel()
    }
  }

  @Test
  fun backDuringAddStillStartsSignInAndAttachesTvOnTheCurrentScreen() = runTest {
    val source = Source()
    val actions = Logins()
    var connects = 0
    val tvLogin = TvAccountLogin(backgroundScope, source.state)
    val vm = UserSwitcherViewModel(source, actions, { connects++ }, tvLogin) { backgroundScope }
    val activity = Screen()
    var attachments = 0
    activity.lifecycle.currentState = Lifecycle.State.RESUMED
    backgroundScope.launch { tvLogin.attachWhenRunning(activity.lifecycle) { attachments++ } }
    runCurrent()
    source.resolve(first)
    vm.addProfile()
    vm.login()
    runCurrent()
    assertEquals(1, connects)
    vm.viewModelScope.cancel()
    runCurrent()
    assertSame(backgroundScope, source.addScope)
    source.state.value = Ipn.State.NeedsLogin
    source.addReply!!(Result.success(""))
    source.addReply!!(Result.success("duplicate"))
    runCurrent()
    assertSame(backgroundScope, actions.scopes.single())
    assertEquals(1, connects)
    assertFalse(LoadingIndicator.isBusy)
    assertTrue(AccountMutations.state.value.busy)
    actions.reply(Result.success(Unit))
    runCurrent()
    assertFalse(AccountMutations.state.value.busy)
    assertNull(vm.completion.value)
    assertEquals(0, attachments)
    // Dismissing the QR code leaves Settings visible. Approval can finish while paused.
    activity.lifecycle.currentState = Lifecycle.State.DESTROYED
    val replacement = Screen()
    replacement.lifecycle.currentState = Lifecycle.State.STARTED
    backgroundScope.launch { tvLogin.attachWhenRunning(replacement.lifecycle) { attachments++ } }
    source.state.value = Ipn.State.NeedsMachineAuth
    runCurrent()
    source.state.value = Ipn.State.Running
    runCurrent()
    assertEquals(0, attachments)
    replacement.lifecycle.currentState = Lifecycle.State.RESUMED
    runCurrent()
    assertEquals(1, attachments)
    replacement.lifecycle.currentState = Lifecycle.State.STARTED
    replacement.lifecycle.currentState = Lifecycle.State.RESUMED
    runCurrent()
    assertEquals(1, attachments)
    replacement.lifecycle.currentState = Lifecycle.State.DESTROYED
  }
}
