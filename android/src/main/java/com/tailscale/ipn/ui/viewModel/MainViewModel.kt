// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.ui.viewModel

import android.content.Intent
import android.net.VpnService
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.R
import com.tailscale.ipn.hasVpnConsent
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.model.Favorites
import com.tailscale.ipn.ui.model.Ipn.State
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.util.PeerCategorizer
import com.tailscale.ipn.ui.util.PeerSet
import com.tailscale.ipn.ui.util.TimeUtil
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.ui.util.withPinnedSection
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Prepare both filter modes once per peer update on Dispatchers.Default.
// Keep the original groups for TV. Equality only needs the source snapshot.
internal data class HomeDevices(
    val selfId: String?,
    val groups: List<PeerSet>,
    // Pinned rows retain the original owner's searchable name.
    val owners: Map<Long, String?> = groups.associate { it.id to it.title },
) {
  val all = buildList {
    for (group in groups) for (node in group.nodes) {
      if (node.StableID != selfId) add(node)
    }
  }
  val online = all.filter { it.Online == true }
  val pinned =
      groups
          .firstOrNull { it.isFavorite }
          ?.nodes
          ?.mapNotNullTo(mutableSetOf()) { it.StableID.takeUnless { id -> id == selfId } }
          .orEmpty()
}

internal data class SmartMatches(val self: String, val query: String, val nodes: List<Tailcfg.Node>)

// A profile change can reach the UI before the background search index catches up.
internal data class SearchPeers(private val selfId: String, private val groups: List<PeerSet>) {
  fun groupsFor(currentId: String?): List<PeerSet> =
      if (selfId == currentId) groups else emptyList()
}

// Both selfNode and the index are computed in the background. Recheck the raw
// snapshot at tap time, even when the displayed rows still agree with selfNode.
internal fun MainViewModel.peerForAction(renderedSelfId: String?, id: String): Tailcfg.Node? {
  if (ipnState.value != State.Running) return null
  val current = netmap.value ?: return null
  if (current.SelfNode.StableID != renderedSelfId) return null
  return current.getPeer(id)
}

// MainActivity keeps Home ready across destinations. A short grace period
// bridges activity recreation, then the service can run without updating a
// second device list when the app is in the background. Keep the last list, so
// Home returns to the same rows and scroll position.
internal val RetainedDevices = SharingStarted.WhileSubscribed(stopTimeoutMillis = 500)

private class DeviceIndex(val selfId: String, val categorizer: PeerCategorizer)

class MainViewModelFactory(private val appViewModel: AppViewModel) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
      return MainViewModel(appViewModel) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class")
  }
}

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class MainViewModel(private val appViewModel: AppViewModel) : IpnViewModel() {
  internal val browserLogin =
      BrowserLogin(
          viewModelScope,
          ::diagnoseLogin,
          onAbandoned = { App.get().releaseLoginService() },
          errors = Notifier.errors,
      ) {
        recoverBrowserNotification()
      }

  init {
    viewModelScope.launch {
      Notifier.state.collect {
        if (it == State.Running || it == State.NeedsMachineAuth) browserLogin.finish()
      }
    }
  }

  fun refreshVpnConsent() {
    appViewModel.setVpnPrepared(App.get().hasVpnConsent())
  }

  // An abandoned alternate login leaves its server in the engine's preferences.
  // Change it back only after an explicit selection on an unmanaged device.
  fun signInWithTailscale() {
    if (AccountMutations.state.value.busy || !MDMSettings.loginURL.flow.value.value.isNullOrBlank())
        return
    browserLogin.start { completion ->
      Everyday.onManualConnect()
      val prefs =
          com.tailscale.ipn.ui.model.Ipn.MaskedPrefs().apply {
            ControlURL = "https://$CONTROL_HOST"
          }
      loginActionsDataSource.login(this, prefs, completionHandler = completion)
    }
  }

  internal fun trackedLogin(): TrackedLoginDataSource =
      LoginActionsDataSourceImpl().let { TrackedLoginDataSource(browserLogin, it, it) }

  fun startBrowserLogin() {
    if (AccountMutations.state.value.busy) return
    browserLogin.start { completion ->
      Everyday.onManualConnect()
      loginActionsDataSource.login(this, completionHandler = completion)
    }
  }

  // The user readable state of the system
  val stateRes: StateFlow<Int> = MutableStateFlow(userStringRes(State.NoState, State.NoState, true))

  // The expected state of the VPN toggle
  private val _vpnToggleState = MutableStateFlow(false)
  val vpnToggleState: StateFlow<Boolean> = _vpnToggleState

  // Keeps track of whether a toggle operation is in progress. This ensures that toggleVpn cannot be
  // invoked until the current operation is complete.
  private val _isToggleInProgress = MutableStateFlow(false)
  val isToggleInProgress: StateFlow<Boolean> = _isToggleInProgress

  // Permission to prepare VPN
  private var vpnPermissionLauncher: ActivityResultLauncher<Intent>? = null

  // The current state of the IPN for determining view visibility
  val ipnState = Notifier.state

  // Kept here because Home leaves the composition while another page is open.
  val startStalled: StateFlow<Boolean> =
      Notifier.state.startStalled().stateIn(viewModelScope, SharingStarted.Eagerly, false)

  private val favoritesManager = App.get().favoritesManager
  val favorites: StateFlow<Favorites?> = favoritesManager.favorites
  val isWritingFavorites: StateFlow<Boolean> = favoritesManager.writing

  // The active search term for filtering peers
  private val _searchTerm = MutableStateFlow("")
  val searchTerm: StateFlow<String> = _searchTerm
  var autoFocusSearch by mutableStateOf(true)
    private set

  // Only watch the current key and policy while the screen is visible. A busy
  // peer list should never trigger repeated date parsing, and a quiet one must
  // still show the warning when the threshold passes.
  val showExpiry: StateFlow<Boolean> =
      combine(
              selfNode.map { it?.KeyExpiry }.distinctUntilChanged(),
              MDMSettings.keyExpirationNotice.flow,
          ) { expiry, notice ->
            expiry to notice.value
          }
          .distinctUntilChanged()
          .transformLatest { (expiry, notice) ->
            val wait = expiryWarningDelay(expiry, notice, Instant.now())
            if (wait == null || wait > 0) emit(false)
            if (wait != null) {
              if (wait > 0) delay(wait)
              emit(true)
            }
          }
          .stateIn(
              viewModelScope,
              SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
              false,
          )

  // The peer for which the dropdown menu is currently expanded. Null if no menu is expanded
  var expandedMenuPeer: StateFlow<Tailcfg.Node?> = MutableStateFlow(null)

  val pingViewModel: PingViewModel = PingViewModel()

  // Self-contained controller for the Taildrop in-app banner/list sheet.
  val pendingTaildrop: PendingTaildropViewModel = PendingTaildropViewModel()

  val isVpnPrepared: StateFlow<Boolean> = appViewModel.vpnPrepared

  val isVpnActive: StateFlow<Boolean> = appViewModel.vpnActive

  // Icon displayed in the button to present the health view
  val healthIcon: StateFlow<Int?> = MutableStateFlow(null)

  fun updateSearchTerm(term: String) {
    _searchTerm.value = term
  }

  fun hidePeerDropdownMenu() {
    expandedMenuPeer.set(null)
  }

  fun togglePin(peer: Tailcfg.Node) {
    favoritesManager.toggleDevice(peer.StableID)
  }

  fun startPing(peer: Tailcfg.Node) {
    this.pingViewModel.startPing(peer)
  }

  fun onPingDismissal() {
    this.pingViewModel.handleDismissal()
  }

  // Returns true if we should skip all of the user-interactive permissions prompts
  // (with the exception of the VPN permission prompt)
  fun skipPromptsForAuthKeyLogin(): Boolean {
    val v = MDMSettings.authKey.flow.value.value
    return v != null && v != ""
  }

  private val index =
      combine(runningMap.deviceListUpdates(), MDMSettings.hiddenNetworkDevices.flow) { map, _ ->
            map?.let {
              DeviceIndex(
                  it.SelfNode.StableID,
                  PeerCategorizer().apply { regenerateGroupedPeers(it) },
              )
            }
          }
          .flowOn(Dispatchers.Default)
          .stateIn(viewModelScope, RetainedDevices, null)

  internal val homeDevices: StateFlow<HomeDevices> =
      combine(index, favorites) { current, pins ->
            val groups = current?.categorizer?.peerSets.orEmpty()
            HomeDevices(
                current?.selfId,
                groups.withPinnedSection(pins?.deviceIds.orEmpty()),
                groups.associate { it.id to it.title },
            )
          }
          .flowOn(Dispatchers.Default)
          .stateIn(viewModelScope, RetainedDevices, HomeDevices(null, emptyList()))

  internal val smartMatches =
      combine(index, _searchTerm.debounce { if (it.isBlank()) 0L else 120L }, isVpnActive) {
              current,
              term,
              connected ->
            if (current == null || !connected) null
            else
                SmartMatches(
                    current.selfId,
                    term,
                    com.tailscale.ipn.ui.util.resolveDeviceNames(
                        current.categorizer.peerSets,
                        term,
                    ),
                )
          }
          .flowOn(Dispatchers.Default)
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), null)

  internal val searchViewPeers: StateFlow<SearchPeers?> =
      combine(index, _searchTerm.debounce { if (it.isBlank()) 0L else 120L }) { current, term ->
            current?.let {
              SearchPeers(it.selfId, it.categorizer.groupedAndFilteredPeers(term.trim()))
            }
          }
          .flowOn(Dispatchers.Default)
          .stateIn(
              viewModelScope,
              // Reopening search must not show the results of the last query.
              SharingStarted.WhileSubscribed(stopTimeoutMillis = 500, replayExpirationMillis = 0),
              null,
          )

  init {
    viewModelScope.launch {
      var previousState: State? = null
      combine(Notifier.state, isVpnActive) { state, active -> state to active }
          .collect { (currentState, active) ->
            // Determine the correct state resource string
            stateRes.set(userStringRes(currentState, previousState, active))
            // Determine if the VPN toggle should be on
            val isOn =
                when {
                  active && (currentState == State.Running || currentState == State.Starting) ->
                      true
                  previousState == State.NoState && currentState == State.Starting -> true
                  else -> false
                }
            // Update the VPN toggle state
            _vpnToggleState.value = isOn
            // Update the previous state
            previousState = currentState
          }
    }

    viewModelScope.launch {
      selfNode.map { it?.StableID }.distinctUntilChanged().collect { hidePeerDropdownMenu() }
    }

    viewModelScope.launch {
      App.get().healthNotifier?.currentIcon?.collect { icon -> healthIcon.set(icon) }
    }
  }

  override fun onCleared() {
    pingViewModel.handleDismissal()
    pingViewModel.viewModelScope.cancel()
    pendingTaildrop.viewModelScope.cancel()
    vpnPermissionLauncher = null
  }

  // Only a dispatched command should hold the toggle while waiting for the engine.
  fun showVPNPermissionLauncherIfUnauthorized(): Boolean {
    val vpnIntent = VpnService.prepare(App.get())
    if (vpnIntent != null) {
      vpnPermissionLauncher?.launch(vpnIntent)
      return false
    }
    appViewModel.setVpnPrepared(true)
    if (Notifier.state.value == State.NeedsLogin) {
      startBrowserLogin()
      return false
    }
    if (startVPN()) return true
    App.get().notifyVpnFailure(R.string.title_connection_failed)
    return false
  }

  fun toggleVpn(desiredState: Boolean) {
    if (!_isToggleInProgress.compareAndSet(false, true)) return

    viewModelScope.launch {
      try {
        val currentState = Notifier.state.value
        val dispatched =
            when {
              desiredState && (currentState != State.Running || !isVpnActive.value) ->
                  showVPNPermissionLauncherIfUnauthorized()
              !desiredState && currentState.canStopVpn(Notifier.prefs.value?.WantRunning == true) ->
                  stopVPN()
              else -> return@launch
            }
        // Launching a service merely schedules the change. Ignore rapid
        // duplicate taps until the service responds, but let a failed start retry.
        if (dispatched && isVpnPrepared.value)
            awaitVpnToggle(desiredState, Notifier.state, isVpnActive)
      } finally {
        _isToggleInProgress.value = false
      }
    }
  }

  fun enableSearchAutoFocus() {
    autoFocusSearch = true
  }

  fun disableSearchAutoFocus() {
    autoFocusSearch = false
  }

  fun setVpnPermissionLauncher(launcher: ActivityResultLauncher<Intent>) {
    // No intent means we're already authorized
    vpnPermissionLauncher = launcher
  }
}

private fun Netmap.NetworkMap?.sameDeviceList(next: Netmap.NetworkMap?): Boolean {
  if (this === next) return true
  if (
      this == null ||
          next == null ||
          Domain != next.Domain ||
          UserProfiles != next.UserProfiles ||
          !SelfNode.sameDeviceRow(next.SelfNode)
  )
      return false
  val before = Peers.orEmpty()
  val after = next.Peers.orEmpty()
  if (before === after) return true
  if (before.size != after.size) return false
  for (i in before.indices) if (!before[i].sameDeviceRow(after[i])) return false
  return true
}

// Compare adjacent snapshots, even when skipping an emission. The notifier
// shares unchanged nodes, so each transport-only patch compares just its own
// replacements in depth and never accumulates work across skipped updates.
internal fun Flow<Netmap.NetworkMap?>.deviceListUpdates(): Flow<Netmap.NetworkMap?> = flow {
  var previous: Netmap.NetworkMap? = null
  var initial = true
  collect { current ->
    if (initial || !previous.sameDeviceList(current)) emit(current)
    previous = current
    initial = false
  }
}

// The switch can show on before a connection is up, and turning it off must cancel that.
internal fun State.canStopVpn(wantRunning: Boolean) =
    this == State.Running || isConnecting(wantRunning)

// Launched offline, the engine reports no state while it still means to connect.
internal fun State.isConnecting(wantRunning: Boolean) =
    this == State.Starting || (this == State.NoState && wantRunning)

// The engine stays in Starting for as long as it cannot reach the network. A normal
// start needs no explanation, so report only a wait that has become unusual.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<State>.startStalled(): Flow<Boolean> = transformLatest { state ->
  emit(false)
  if (state == State.NoState || state == State.Starting) {
    delay(12_000)
    emit(true)
  }
}

internal suspend fun awaitVpnToggle(
    desired: Boolean,
    state: StateFlow<State>,
    active: StateFlow<Boolean>,
) {
  withTimeoutOrNull(5_000) {
    combine(state, active) { current, installed ->
          installed == desired || current == State.NeedsLogin || current == State.NeedsMachineAuth
        }
        .first { it }
  }
}

internal fun expiryWarningDelay(expiry: String?, notice: String?, now: Instant): Long? {
  if (expiry.isNullOrBlank() || expiry == "0001-01-01T00:00:00Z") return null
  return runCatching {
    val window = notice?.let { TimeUtil.duration(it) } ?: Duration.ofHours(24)
    Duration.between(now, Instant.parse(expiry).minus(window)).toMillis().coerceAtLeast(0)
  }
      .getOrNull()
}

private fun userStringRes(currentState: State?, previousState: State?, vpnActive: Boolean): Int {
  return when {
    previousState == State.NoState && currentState == State.Starting -> R.string.starting
    currentState == State.NoState -> R.string.placeholder
    currentState == State.InUseOtherUser -> R.string.placeholder
    currentState == State.NeedsLogin ->
        if (vpnActive) R.string.please_login else R.string.connect_to_vpn
    currentState == State.NeedsMachineAuth -> R.string.needs_machine_auth
    currentState == State.Stopped -> R.string.stopped
    currentState == State.Starting -> R.string.starting
    currentState == State.Running -> if (vpnActive) R.string.connected else R.string.placeholder
    else -> R.string.placeholder
  }
}
