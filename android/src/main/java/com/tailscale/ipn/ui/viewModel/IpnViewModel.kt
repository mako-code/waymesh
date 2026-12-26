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
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Netmap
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

    // Last selected exit node has been de-selected and is currently offline.
    OFFLINE_DISABLED,

    // Exit node selection is managed by an administrator, and last selected exit node is currently
    // offline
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

  fun toggleExitNode() {
    val current = prefs.value ?: return
    if (current.activeExitNodeID == null && current.selectedExitNodeID == null) return
    changeExitNode { done ->
      Client(viewModelScope).setUseExitNode(current.activeExitNodeID == null, done)
    }
  }

  fun setRunningExitNode(isOn: Boolean) {
    val current = prefs.value ?: return
    changeExitNode { done ->
      runExitNodeDataSource.setRunningExitNode(viewModelScope, current, isOn, done)
    }
  }

  private fun changeExitNode(write: ((Result<Ipn.Prefs>) -> Unit) -> Unit) {
    viewModelScope.launch {
      if (!LoadingIndicator.tryStart()) return@launch
      try {
        awaitSingleCallback(write).onFailure { TSLog.e(TAG, "Could not change exit node") }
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
)

private val NoExit = ExitStatus(IpnViewModel.NodeState.NONE)
private val WaitingExit = ExitStatus(IpnViewModel.NodeState.WAITING)
private val AdvertisingExit = ExitStatus(IpnViewModel.NodeState.RUNNING_AS_EXIT_NODE)

internal fun resolveExitStatus(
    prefs: Ipn.Prefs?,
    map: Netmap.NetworkMap?,
    managed: Boolean,
): ExitStatus? {
  if (prefs == null || map == null) return null
  if (prefs.waitingForExitNode) return WaitingExit
  val active = prefs.activeExitNodeID
  val peer =
      (active ?: prefs.selectedExitNodeID)?.let { id -> map.Peers?.find { it.StableID == id } }
  // The engine keeps blocking traffic when the active node is gone or stops being an exit node.
  val lost = active != null && peer?.isExitNode != true
  if (peer == null && !lost) {
    return if (AdvertisedRoutesHelper.exitNodeOnFromPrefs(prefs)) AdvertisingExit else NoExit
  }
  val offline = lost || peer?.Online == false
  val state =
      when {
        offline && managed -> IpnViewModel.NodeState.OFFLINE_MDM
        offline && active != null -> IpnViewModel.NodeState.OFFLINE_ENABLED
        offline -> IpnViewModel.NodeState.OFFLINE_DISABLED
        active != null -> IpnViewModel.NodeState.ACTIVE_AND_RUNNING
        else -> IpnViewModel.NodeState.ACTIVE_NOT_RUNNING
      }
  val displayName = peer?.exitNodeName
  return ExitStatus(state, if (active == null) null else displayName, displayName)
}
