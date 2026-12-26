// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.RunExitNodeDataSource
import com.tailscale.ipn.ui.dataSource.RunExitNodeDataSourceImpl
import com.tailscale.ipn.ui.dataSource.advertisedRouteEdits
import com.tailscale.ipn.ui.dataSource.currentRoutePrefs
import com.tailscale.ipn.ui.dataSource.routePrefsRequest
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.util.AdvertisedRoutesHelper
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

open class IpnViewModel(
    protected val loginActionsDataSource: LoginActionsDataSource = LoginActionsDataSourceImpl(),
    private val runExitNodeDataSource: RunExitNodeDataSource = RunExitNodeDataSourceImpl(),
) : ViewModel() {
  protected val TAG = this::class.simpleName

  val prefs = Notifier.prefs
  val netmap = Notifier.netmap
  protected val runningMap = Notifier.state.runningNetworkMap(netmap)
  val managedByOrganization = MDMSettings.managedByOrganizationName.flow

  // Identity, expiry and the account menu all need self. An account switch
  // can also happen with the tunnel stopped. Filter remote peer traffic
  // before waking main-thread collectors, and retain self across navigation.
  val selfNode: StateFlow<Tailcfg.Node?> =
      combine(
              netmap
                  .map { it?.SelfNode }
                  .distinctUntilChanged { old, new -> old === new }
                  .distinctUntilChanged { old, new -> old.sameDeviceRow(new) },
              Notifier.state.map { it > Ipn.State.NeedsLogin }.distinctUntilChanged(),
          ) { node, signedIn ->
            if (signedIn) node else null
          }
          .flowOn(Dispatchers.Default)
          .stateIn(
              viewModelScope,
              SharingStarted.Eagerly,
              if (Notifier.state.value > Ipn.State.NeedsLogin) netmap.value?.SelfNode else null,
          )

  // Share the read across screens. Drop the cached owner when unobserved so
  // returning to a tool never exposes another account's saved settings.
  internal val currentProfile: StateFlow<CurrentProfile?> by lazy {
    val client = Client(viewModelScope)
    currentProfileUpdates(Notifier.state, selfNode, prefs) {
          awaitSingleCallback(client::currentProfile).onFailure {
            TSLog.e(TAG, "Error loading current profile: ${it.message}")
          }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(500, replayExpirationMillis = 0),
            null,
        )
  }

  val loggedInUser: StateFlow<IpnLocal.LoginProfile?> by lazy {
    currentProfile
        .map { it?.user }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)
  }

  // A tap can reach a retained screen before the background selfNode collector catches up.
  internal fun isCurrent(profile: CurrentProfile): Boolean {
    val state = Notifier.state.value
    val self = if (state > Ipn.State.NeedsLogin) netmap.value?.SelfNode else null
    return currentProfile.value == profile && profile.matches(state, self, prefs.value?.ControlURL)
  }

  enum class NodeState {
    NONE,
    ACTIVE_AND_RUNNING,

    // Last selected exit node is active but is not being used.
    ACTIVE_NOT_RUNNING,

    // Last selected exit node is currently offline.
    OFFLINE_ENABLED,

    // The saved peer is offline or its online status isn't known. It can't be enabled.
    OFFLINE_DISABLED,

    // The active exit node is managed by an administrator and is unavailable.
    OFFLINE_MDM,

    // The engine picks the exit node and has not found one yet.
    WAITING,
    RUNNING_AS_EXIT_NODE,
  }

  // TV also shows the prior selection. Start with the current account when that screen opens.
  internal val exitStatusUpdates: Flow<ExitStatus?> by lazy {
    combine(prefs, runningMap, MDMSettings.exitNodeID.flow) { prefs, map, policy ->
          resolveExitStatus(prefs, map, policy.value != null)
        }
        .flowOn(Dispatchers.Default)
  }

  // Share the resolved peer across Home and Settings. Seed on first use to avoid flashing None.
  internal val exitStatus: StateFlow<ExitStatus?> by lazy {
    exitStatusUpdates.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(500),
        resolveExitStatus(
            prefs.value,
            netmap.value.takeIf { Notifier.state.value == Ipn.State.Running },
            MDMSettings.exitNodeID.flow.value.value != null,
        ),
    )
  }

  val nodeState: StateFlow<NodeState> by lazy {
    exitStatus
        .map { it?.state ?: NodeState.NONE }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(500),
            exitStatus.value?.state ?: NodeState.NONE,
        )
  }

  init {
    TSLog.d(TAG, "Created")
  }

  fun startVPN() = UninitializedApp.get().startVPN()

  fun stopVPN() = UninitializedApp.get().stopVPN()

  internal fun toggleExitNode(displayed: ExitStatus?) {
    viewModelScope.launch {
      if (displayed == null || !LoadingIndicator.tryStart()) return@launch
      try {
        advertisedRouteEdits.withLock {
          // The toggle endpoint uses the backend's current selection, which can be ahead of
          // the bus. Stopping advertising also needs the latest subnets to keep in the PATCH.
          val current =
              runExitNodeDataSource.currentRoutePrefs(viewModelScope).getOrElse {
                TSLog.e(TAG, "Could not read exit node settings")
                return@launch
              }
          val map = netmap.value.takeIf { Notifier.state.value == Ipn.State.Running }
          val managed = MDMSettings.exitNodeID.flow.value.value != null
          if (displayed != resolveExitStatus(prefs.value, map, managed)) return@launch
          val action = displayed.actionFor(current, map, managed) ?: return@launch
          routePrefsRequest { done ->
            when (action) {
              ExitAction.STOP ->
                  runExitNodeDataSource.setRunningExitNode(viewModelScope, current, false, done)
              ExitAction.ENABLE,
              ExitAction.DISABLE ->
                  Client(viewModelScope).setUseExitNode(action == ExitAction.ENABLE, done)
            }
          }
              .onFailure { TSLog.e(TAG, "Could not change exit node") }
        }
      } finally {
        LoadingIndicator.stop()
      }
    }
  }
}

// Match the self identity fields that reset the notifier's network map.
internal fun Tailcfg.Node.profileIdentity() = Triple(ID, StableID, User)

// Only the connect screens need to distinguish a confirmed blank from a pending or failed read.
internal data class CurrentProfile(
    val state: Ipn.State,
    private val identity: Triple<Long, String, Long>?,
    val mutation: AccountMutations.State,
    private val controlURL: String?,
    val profile: IpnLocal.LoginProfile? = null,
) {
  val user = profile?.takeUnless { it.isEmpty() }
  val needsLogin = state == Ipn.State.NeedsLogin || profile?.isEmpty() == true

  fun matches(state: Ipn.State, self: Tailcfg.Node?, server: String?): Boolean =
      this.state == state &&
          controlURL == server &&
          identity == self?.profileIdentity() &&
          mutation === AccountMutations.state.value &&
          !mutation.busy
}

// A managed server can change while the tunnel, node and account ID stay the same.
internal fun profileChanges(
    state: Flow<Ipn.State>,
    selfNode: Flow<Tailcfg.Node?>,
    prefs: Flow<Ipn.Prefs?>,
    mutations: Flow<AccountMutations.State>,
): Flow<CurrentProfile> =
    combine(
            state,
            selfNode.map { it?.profileIdentity() }.distinctUntilChanged(),
            mutations,
            prefs.map { it?.ControlURL }.distinctUntilChanged(),
        ) { state, identity, mutation, server ->
          CurrentProfile(state, identity, mutation, server)
        }
        .distinctUntilChanged()

// An account change suspends actions until it finishes. While the read is pending or retrying,
// an explicit Connect is still possible. A successful blank profile stops the retries.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun currentProfileUpdates(
    state: Flow<Ipn.State>,
    selfNode: Flow<Tailcfg.Node?>,
    prefs: Flow<Ipn.Prefs?>,
    read: suspend () -> Result<IpnLocal.LoginProfile>,
): Flow<CurrentProfile?> =
    profileChanges(state, selfNode, prefs, AccountMutations.state)
        .transformLatest { checking ->
          if (checking.mutation.busy) {
            emit(null)
            return@transformLatest
          }
          emit(checking)
          var backoff = 1_000L
          while (true) {
            val profile = read().getOrNull()
            if (checking.mutation !== AccountMutations.state.value) return@transformLatest
            if (profile != null) {
              emit(checking.copy(profile = profile))
              return@transformLatest
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000L)
          }
        }
        .buffer(0)

// Logout and account changes can leave a final network snapshot on the bus.
// Invalidate display data at the state boundary even if the UI stays subscribed.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Ipn.State>.runningNetworkMap(
    maps: Flow<Netmap.NetworkMap?>,
): Flow<Netmap.NetworkMap?> = map {
  it == Ipn.State.Running
}
    .distinctUntilChanged()
    .flatMapLatest { running -> if (running) maps else flowOf(null) }
    .buffer(0)

// Neither the device list nor its actions use transport endpoints or the last
// seen timestamp. Keep all other fields (including keys and capabilities)
// authoritative. The full map remains available to other screens.
internal fun Tailcfg.Node?.sameDeviceRow(next: Tailcfg.Node?): Boolean {
  if (this === next) return true
  if (this == null || next == null) return false
  return if (Endpoints === next.Endpoints && LastSeen === next.LastSeen) this == next
  else copy(Endpoints = next.Endpoints, LastSeen = next.LastSeen) == next
}

internal data class ExitStatus(
    val state: IpnViewModel.NodeState,
    val name: String? = null,
    val displayName: String? = name,
    val exitID: StableNodeID? = null,
    val selfID: StableNodeID? = null,
) {
  // The TV button may still be showing an earlier map or account. Names alone aren't unique.
  fun actionFor(prefs: Ipn.Prefs?, map: Netmap.NetworkMap?, managed: Boolean): ExitAction? {
    if (this != resolveExitStatus(prefs, map, managed)) return null
    if (state == IpnViewModel.NodeState.RUNNING_AS_EXIT_NODE) return ExitAction.STOP
    if (managed) return null
    return when (state) {
      IpnViewModel.NodeState.ACTIVE_NOT_RUNNING -> ExitAction.ENABLE
      IpnViewModel.NodeState.ACTIVE_AND_RUNNING,
      IpnViewModel.NodeState.OFFLINE_ENABLED,
      IpnViewModel.NodeState.WAITING -> ExitAction.DISABLE
      else -> null
    }
  }
}

internal enum class ExitAction {
  ENABLE,
  DISABLE,
  STOP,
}

private val NoExit = ExitStatus(IpnViewModel.NodeState.NONE)

internal fun resolveExitStatus(
    prefs: Ipn.Prefs?,
    map: Netmap.NetworkMap?,
    managed: Boolean,
): ExitStatus? {
  if (prefs == null || map == null) return null
  val selfID = map.SelfNode.StableID
  val active = prefs.activeExitNodeID
  if (prefs.waitingForExitNode)
      return ExitStatus(IpnViewModel.NodeState.WAITING, exitID = active, selfID = selfID)
  // Stopping local advertising takes precedence over enabling a previously used peer.
  if (active == null && AdvertisedRoutesHelper.exitNodeOnFromPrefs(prefs))
      return ExitStatus(IpnViewModel.NodeState.RUNNING_AS_EXIT_NODE, selfID = selfID)

  val id = active ?: prefs.selectedExitNodeID ?: return NoExit
  val peer = map.Peers?.find { it.StableID == id }
  if (active == null) {
    if (peer?.isExitNode != true) return NoExit
    // Match the picker. Only a confirmed online peer can be selected again.
    val state =
        if (peer.Online == true) IpnViewModel.NodeState.ACTIVE_NOT_RUNNING
        else IpnViewModel.NodeState.OFFLINE_DISABLED
    return ExitStatus(state, displayName = peer.exitNodeName, exitID = id, selfID = selfID)
  }

  // Traffic stays blocked if the active node disappears or loses its exit routes. Unknown
  // presence alone doesn't mean an existing connection has gone offline.
  val unavailable = peer?.isExitNode != true || peer.Online == false
  val state =
      when {
        unavailable && managed -> IpnViewModel.NodeState.OFFLINE_MDM
        unavailable -> IpnViewModel.NodeState.OFFLINE_ENABLED
        else -> IpnViewModel.NodeState.ACTIVE_AND_RUNNING
      }
  return ExitStatus(state, peer?.exitNodeName, exitID = id, selfID = selfID)
}
