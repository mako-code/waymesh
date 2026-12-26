// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.tailscale.ipn.App
import com.tailscale.ipn.EverydayTools
import com.tailscale.ipn.MemoryPreferences
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.viewModel.ExitStatus
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import com.tailscale.ipn.ui.viewModel.MainViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.*

@OptIn(ExperimentalCoroutinesApi::class)
class RunningVpnTest : LifecycleOwner {
  override val lifecycle = LifecycleRegistry.createUnsafe(this)
  private val state = MutableStateFlow(Ipn.State.Running)
  private val prepared = MutableStateFlow(true)
  private val active = MutableStateFlow(false)
  private val toggling = MutableStateFlow(false)
  private val requested = MutableStateFlow(false)
  private val waiting = MutableStateFlow(true)
  private val prefs = MemoryPreferences()
  private val tools = EverydayTools { prefs }
  private val connectivity = mock<ConnectivityManager>()
  private val app =
      mock<App> {
        on { tunnelRequested } doReturn requested
        on { awaitingBrowser } doReturn waiting
        on { getSystemService(Context.CONNECTIVITY_SERVICE) } doReturn connectivity
        on { startAutomaticVPN(0) } doReturn true
      }
  private val model =
      mock<MainViewModel> {
        on { ipnState } doReturn state
        on { isVpnPrepared } doReturn prepared
        on { isVpnActive } doReturn active
        on { isToggleInProgress } doReturn toggling
      }

  @Before
  fun setup() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    lifecycle.currentState = Lifecycle.State.STARTED
  }

  @After
  fun cleanup() {
    lifecycle.currentState = Lifecycle.State.DESTROYED
    Dispatchers.resetMain()
  }

  private suspend fun attachAfter(change: () -> Unit) = coroutineScope {
    lifecycle.currentState = Lifecycle.State.STARTED
    val pending =
        async(start = CoroutineStart.UNDISPATCHED) { lifecycle.attachRunningVpn(model, app, tools) }
    assertFalse(pending.isCompleted)
    change()
    lifecycle.currentState = Lifecycle.State.RESUMED
    pending.await()
  }

  private fun assertNoStart() {
    verify(app, never()).startAutomaticVPN(any())
    verify(app, never()).startVPN()
    verify(app, never()).notifyVpnFailure(any())
    verify(model, never()).showVPNPermissionLauncherIfUnauthorized()
  }

  @Test
  fun tvHomeWaitsForANewExitBeforeShowingAnActionAfterResume() = runTest {
    val updates = MutableSharedFlow<ExitStatus?>()
    val shown = mutableListOf<ExitStatus?>()
    backgroundScope.launch { lifecycle.observeTvExit(updates) { shown.add(it) } }
    runCurrent()
    val first = ExitStatus(NodeState.ACTIVE_AND_RUNNING, "office")
    val second = ExitStatus(NodeState.OFFLINE_MDM, "work")
    updates.emit(first)
    runCurrent()
    assertEquals(listOf(first), shown)
    lifecycle.currentState = Lifecycle.State.CREATED
    runCurrent()
    assertEquals(listOf(first, null), shown)
    updates.emit(first)
    lifecycle.currentState = Lifecycle.State.STARTED
    runCurrent()
    assertNull(shown.last())
    updates.emit(second)
    runCurrent()
    assertEquals(listOf(first, null, second), shown)
  }

  @Test
  fun stayDisconnectedWinsEvenWhileTheEngineStillReportsRunning() = runTest {
    assertFalse(attachAfter { tools.holdAutomation(true) })
    assertTrue(tools.held())
    assertFalse(waiting.value)
    assertNoStart()
  }

  @Test
  fun onlyTheWorkerMayResumeATimedPause() = runTest {
    assertFalse(attachAfter { prefs.edit().putLong("resume", 55).apply() })
    assertEquals(55L, tools.deadline())
    assertNoStart()
  }

  @Test
  fun rechecksTheSessionAndDoesNotDuplicateAnExistingRequest() = runTest {
    for (flag in listOf(active, toggling, requested)) {
      assertTrue(attachAfter { flag.value = true })
      flag.value = false
    }
    assertFalse(attachAfter { prepared.value = false })
    prepared.value = true
    assertFalse(attachAfter { state.value = Ipn.State.NeedsLogin })
    assertNoStart()
    verify(model, never()).startBrowserLogin()
  }

  @Test
  fun anotherVpnTakingOverWhileAwayReleasesTheLoginService() = runTest {
    val network = mock<Network>()
    val caps =
        mock<NetworkCapabilities> {
          on { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } doReturn true
        }
    whenever(connectivity.getNetworkCapabilities(network)).thenReturn(caps)
    assertFalse(attachAfter { whenever(connectivity.activeNetwork).thenReturn(network) })
    assertFalse(waiting.value)
    assertNoStart()
  }

  @Test
  fun approvedLoginAttachesOnceWithTheServiceDeliveryGuard() = runTest {
    tools.holdAutomation(true)
    tools.onManualConnect()
    assertTrue(attachAfter { verify(app, never()).startAutomaticVPN(any()) })
    lifecycle.currentState = Lifecycle.State.STARTED
    lifecycle.currentState = Lifecycle.State.RESUMED
    verify(app).startAutomaticVPN(0)
    verify(app, never()).startVPN()
    verify(model, never()).showVPNPermissionLauncherIfUnauthorized()
  }

  @Test
  fun rejectedStartOffersManualConnectAndReleasesTheLoginService() = runTest {
    whenever(app.startAutomaticVPN(0)).thenReturn(false)
    assertFalse(attachAfter {})
    assertFalse(waiting.value)
    verify(app).notifyVpnFailure(R.string.title_connection_failed)
  }
}
