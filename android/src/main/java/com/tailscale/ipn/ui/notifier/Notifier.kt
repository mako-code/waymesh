// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import com.tailscale.ipn.App
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.ui.model.Health
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Ipn.Notify
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.NodeID
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.util.InlineShareInboxStore
import com.tailscale.ipn.util.PendingInlineShare
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.jsonObject

// A field the model cannot decode must not drop the rest of the message, in
// particular network map deltas that the bus never resends.
@OptIn(ExperimentalSerializationApi::class)
internal fun Json.decodeNotify(bytes: ByteArray): Notify =
    try {
      decodeFromStream<Notify>(bytes.inputStream())
    } catch (e: IllegalArgumentException) {
      val fields =
          parseToJsonElement(bytes.decodeToString()).jsonObject.filter { (key, value) ->
            runCatching { decodeFromJsonElement<Notify>(JsonObject(mapOf(key to value))) }
                .onFailure {
                  val descriptor = Notify.serializer().descriptor
                  val field = if (descriptor.getElementIndex(key) >= 0) key else "unknown"
                  TSLog.e(
                      "Notifier",
                      "dropped undecodable IPN bus field $field: ${it.javaClass.simpleName}",
                  )
                }
                .isSuccess
          }
      decodeFromJsonElement(JsonObject(fields))
    }

internal fun Notify.hasNetworkMapChanges(): Boolean =
    InitialStatus != null ||
        SelfChange != null ||
        !PeersChanged.isNullOrEmpty() ||
        !PeerChangedPatch.isNullOrEmpty() ||
        !PeersRemoved.isNullOrEmpty() ||
        !UserProfiles.isNullOrEmpty()

// Keep the original list when a DERP-only, redundant or stale update
// arrives. Copy at most one list per batch and just the nodes that changed.
internal fun applyPeerPatches(
    peers: List<Tailcfg.Node>,
    patches: List<Ipn.PeerPatch>,
): List<Tailcfg.Node> {
  if (
      peers.isEmpty() ||
          patches.none {
            it.Online != null ||
                it.LastSeen != null ||
                it.Endpoints != null ||
                it.Key != null ||
                it.KeyExpiry != null ||
                it.CapMap != null
          }
  )
      return peers
  val single = patches.singleOrNull()
  // Normally the bus sends a single merged patch per ID. When it sends
  // several, the last explicit value wins independently for each field.
  val byID =
      if (single != null) null
      else
          patches
              .groupingBy { it.NodeID }
              .reduce { _, old, new ->
                new.copy(
                    Online = new.Online ?: old.Online,
                    LastSeen = new.LastSeen ?: old.LastSeen,
                    Endpoints = new.Endpoints ?: old.Endpoints,
                    Key = new.Key ?: old.Key,
                    KeyExpiry = new.KeyExpiry ?: old.KeyExpiry,
                    CapMap = new.CapMap ?: old.CapMap,
                )
              }
  var changed: MutableList<Tailcfg.Node>? = null
  for ((index, peer) in peers.withIndex()) {
    val patch = single?.takeIf { it.NodeID == peer.ID } ?: byID?.get(peer.ID) ?: continue
    val online = patch.Online ?: peer.Online
    val lastSeen = patch.LastSeen ?: peer.LastSeen
    val endpoints = patch.Endpoints ?: peer.Endpoints
    val key = patch.Key ?: peer.Key
    val expiry = patch.KeyExpiry ?: peer.KeyExpiry
    val caps = patch.CapMap ?: peer.CapMap
    // The deprecated list may still contain capabilities removed by a new map.
    val legacy =
        if (patch.CapMap == null || peer.Capabilities == null) peer.Capabilities
        else peer.Capabilities?.filter { it in patch.CapMap }
    if (
        peer.Online != online ||
            peer.LastSeen != lastSeen ||
            peer.Endpoints != endpoints ||
            peer.Key != key ||
            peer.KeyExpiry != expiry ||
            peer.CapMap != caps ||
            peer.Capabilities != legacy
    ) {
      if (changed == null) changed = peers.toMutableList()
      changed[index] =
          peer.copy(
              Online = online,
              LastSeen = lastSeen,
              Endpoints = endpoints,
              Key = key,
              KeyExpiry = expiry,
              CapMap = caps,
              Capabilities = legacy,
          )
    }
    if (single != null) break
  }
  return changed ?: peers
}

// Maps are already unique. Index only the delta, then copy surviving peers once.
// A replacement can change its numeric ID while keeping the same stable ID.
// Never throw away the rest of the notification when this happens.
internal fun mergeDeviceUpdates(
    self: Tailcfg.Node,
    previous: List<Tailcfg.Node>,
    changes: List<Tailcfg.Node>,
): List<Tailcfg.Node> {
  val byId = mutableMapOf<NodeID, Tailcfg.Node>()
  val byStable = mutableMapOf<StableNodeID, NodeID>()
  for (node in changes) {
    if (node.ID == self.ID || node.StableID == self.StableID || node.StableID.isBlank()) continue
    byId.remove(node.ID)?.let { byStable.remove(it.StableID) }
    byStable.put(node.StableID, node.ID)?.let { byId.remove(it) }
    byId[node.ID] = node
  }
  if (previous.isEmpty()) return byId.values.toList()
  return buildList(previous.size) {
    for (old in previous) {
      val replacement = byId.remove(old.ID)
      if (replacement != null) add(replacement) else if (old.StableID !in byStable) add(old)
    }
    addAll(byId.values)
  }
}

data class SelfNodeUpdate(
    val revision: Long,
    val stableID: StableNodeID?,
)

// Providers can reuse a URI. Started distinguishes deliveries and PartialPath survives a rename.
internal val Ipn.PartialFile.transferId: String
  get() = "$Started:${PartialPath?.ifBlank { null } ?: FinalPath?.ifBlank { null } ?: Name}"

// ShareFileHelper reports the decoded file before returning its final URI to Go. The notification
// may be consumed before the bus publishes that URI, or before any screen observes the snapshot.
internal class InlineReceipts {
  private val awaitingSnapshot = linkedSetOf<String>()
  private var inlineTransfers = emptySet<String>()

  @Synchronized
  fun register(share: PendingInlineShare): PendingInlineShare {
    share.uri?.let { uri ->
      awaitingSnapshot.remove(uri)
      // Bound the unmatched URIs in case the watcher misses a completion.
      if (awaitingSnapshot.size >= 128) awaitingSnapshot.remove(awaitingSnapshot.first())
      awaitingSnapshot.add(uri)
    }
    return share.copy(taggedNotification = true)
  }

  @Synchronized
  fun receivedFile(uri: String) {
    // A provider can reuse the URI even if the previous completion never reached the bus.
    awaitingSnapshot.remove(uri)
  }

  @Synchronized
  fun filesOnly(incoming: List<Ipn.PartialFile>): List<Ipn.PartialFile> {
    if (awaitingSnapshot.isEmpty() && inlineTransfers.isEmpty()) return incoming
    val confirmed = mutableSetOf<String>()
    val files = incoming.filterNot { file ->
      val uri = file.FinalPath
      if (file.Done != true || uri.isNullOrBlank()) return@filterNot false
      val id = file.transferId
      val inline = id in inlineTransfers || id in confirmed || awaitingSnapshot.remove(uri)
      if (inline) confirmed.add(id)
      inline
    }
    // Once matched, keep only the identities still reported by the backend.
    inlineTransfers = confirmed
    return files
  }
}

// Notifier watches the IPN bus and publishes the engine's state as flows. The app
// runs one watcher for the lifetime of the process: start() begins watching the
// current backend and stop() ends it.
object Notifier {
  private val TAG = Notifier::class.simpleName
  private val decoder = Json { ignoreUnknownKeys = true }

  // General IPN Bus State
  private val _state = MutableStateFlow(Ipn.State.NoState)
  val state: StateFlow<Ipn.State> = _state
  private val _netmap = MutableStateFlow<Netmap.NetworkMap?>(null)
  val netmap: StateFlow<Netmap.NetworkMap?> = _netmap
  val prefs: StateFlow<Ipn.Prefs?> = MutableStateFlow(null)
  internal val browseToURL = MutableStateFlow<String?>(null)
  // Startup can fail before a screen subscribes. Login errors are separate, transient events.
  private val _startupFailed = MutableStateFlow(false)
  internal val startupFailed: StateFlow<Boolean> = _startupFailed
  private val _errors =
      MutableSharedFlow<String>(
          extraBufferCapacity = 1,
          onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )
  internal val errors: SharedFlow<String> = _errors
  val health: StateFlow<Health.State?> = MutableStateFlow(null)

  // Taildrop-specific State
  val outgoingFiles: StateFlow<List<Ipn.OutgoingFile>?> = MutableStateFlow(null)
  val incomingFiles: StateFlow<List<Ipn.PartialFile>?> = MutableStateFlow(null)

  // Seeded from disk so pending shares survive process death, e.g. if the app is killed
  // in the background before the user acts on a share that couldn't be surfaced as a
  // notification because POST_NOTIFICATIONS was denied.
  private val _inlineShareInbox = MutableStateFlow(InlineShareInboxStore.load())
  private val inboxLock = Any()
  val inlineShareInbox: StateFlow<List<PendingInlineShare>> = _inlineShareInbox

  private val _selfNodeUpdate = MutableStateFlow<SelfNodeUpdate?>(null)
  val selfNodeUpdate: StateFlow<SelfNodeUpdate?> = _selfNodeUpdate

  fun appendInlineShare(p: PendingInlineShare) = editInbox {
    it + TaildropNotifier.inlineReceipts.register(p)
  }

  fun removeInlineShare(id: String) = editInbox { list -> list.filterNot { it.id == id } }

  // Receiver and UI actions may race incoming files. Persist in the same order
  // as publication, without holding the network map's lock during encryption.
  private inline fun editInbox(edit: (List<PendingInlineShare>) -> List<PendingInlineShare>) {
    synchronized(inboxLock) {
      val previous = _inlineShareInbox.value
      val next = edit(previous)
      if (next == previous) return
      InlineShareInboxStore.save(next)
      _inlineShareInbox.value = next
    }
  }

  private val userProfiles = mutableMapOf<String, Tailcfg.UserProfile>()

  private lateinit var app: libtailscale.Application
  private var watchJob: Job? = null

  @Synchronized
  @JvmStatic
  fun setApp(newApp: libtailscale.Application) {
    if (::app.isInitialized && app !== newApp) stop()
    if (!::app.isInitialized || app !== newApp) _startupFailed.value = false
    app = newApp
  }

  @Synchronized
  fun start(scope: CoroutineScope) {
    TSLog.d(TAG, "Starting Notifier")
    if (!::app.isInitialized) {
      App.get()
    }
    if (watchJob?.isActive == true) return
    val backend = app
    watchJob =
        scope.launch(Dispatchers.IO) {
          val mask =
              NotifyWatchOpt.Prefs.value or
                  NotifyWatchOpt.InitialState.value or
                  NotifyWatchOpt.PeerChanges.value or
                  NotifyWatchOpt.PeerPatches.value or
                  NotifyWatchOpt.InitialStatus.value or
                  NotifyWatchOpt.InitialHealthState.value or
                  NotifyWatchOpt.SuspendWhenBehind.value
          val failed = CompletableDeferred<Unit>()
          val manager =
              backend.watchNotifications(mask.toLong()) { notification ->
                if (!isActive) return@watchNotifications
                runCatching {
                  val notify = decoder.decodeNotify(notification)
                  // This terminal event comes from the bridge before a watch could start.
                  if (
                      notify.ErrMessage == "backend startup failed" &&
                          notify.State == null &&
                          state.value == Ipn.State.NoState
                  ) {
                    _startupFailed.value = true
                    failed.complete(Unit)
                    return@watchNotifications
                  }
                  notify.State?.let { state.set(Ipn.State.fromInt(it)) }
                  if (BuildConfig.DEBUG) {
                    notify.InitialStatus?.let {
                      TSLog.d(
                          TAG,
                          "received initial status: peers=${it.Peer?.size ?: 0}, users=${it.User?.size ?: 0}",
                      )
                    }
                    val peersChanged = notify.PeersChanged?.size ?: 0
                    val peersRemoved = notify.PeersRemoved?.size ?: 0
                    val users = notify.UserProfiles?.size ?: 0
                    if (
                        notify.SelfChange != null ||
                            peersChanged > 0 ||
                            peersRemoved > 0 ||
                            users > 0
                    ) {
                      TSLog.d(
                          TAG,
                          "received bus update: self=${notify.SelfChange != null}, peersChanged=$peersChanged, peersRemoved=$peersRemoved, users=$users",
                      )
                    }
                  }
                  updateNetworkMap(notify)
                  _selfNodeUpdate.update { previous -> notify.nextSelfNodeUpdate(previous) }

                  notify.Prefs?.let(prefs::set)
                  // Never briefly publish a stale browser URL from a batch which
                  // already reports that login succeeded.
                  if (notify.LoginFinished != null) browseToURL.value = null
                  else notify.BrowseToURL?.let(browseToURL::set)
                  notify.ErrMessage?.let(_errors::tryEmit)
                  notify.OutgoingFiles?.let { files ->
                    outgoingFiles.set(files.map { it.withUnescapedName() })
                  }
                  notify.IncomingFiles?.let { files ->
                    incomingFiles.set(TaildropNotifier.inlineReceipts.filesOnly(files))
                  }
                  notify.Health?.let(health::set)
                }
                    .onFailure {
                      TSLog.e(TAG, "failed to process IPN notification: ${it.javaClass.simpleName}")
                    }
              }
          try {
            failed.await()
          } finally {
            manager.stop()
          }
        }
  }

  @Synchronized
  fun stop() {
    TSLog.d(TAG, "Stopping Notifier")
    watchJob?.cancel()
    watchJob = null
  }

  // NotifyWatchOpt is a bitmask of options supplied to the notifier to specify which
  // what we want to see on the Notify bus
  private enum class NotifyWatchOpt(val value: Int) {
    InitialState(2),
    Prefs(4),
    InitialHealthState(128),
    PeerChanges(4096),
    InitialStatus(16384),
    PeerPatches(1 shl 15),
    SuspendWhenBehind(1 shl 19),
  }

  @Synchronized
  private fun updateNetworkMap(notify: Notify) {
    // The engine enters NoState when the profile changes. It sends no self node with it, and the
    // new profile may never deliver one, so drop the previous account's devices here.
    if (notify.State == Ipn.State.NoState.value && notify.InitialStatus == null) {
      userProfiles.clear()
      _netmap.value = null
    }
    if (!notify.hasNetworkMapChanges()) return

    val initial = notify.InitialStatus
    if (initial != null) {
      userProfiles.clear()
      initial.User?.let { userProfiles.putAll(it) }
    }

    val cur = _netmap.value

    // InitialStatus is a snapshot of the current backend state, not a delta.
    // Replace the previous map even if the snapshot has no self node, which can
    // happen before login or after logout.
    var next =
        if (initial != null) {
          initial.toNetworkMapOrNull(userProfiles.toMap())
        } else {
          cur
        }

    if (initial != null && next == null) {
      _netmap.set(null)
      if (BuildConfig.DEBUG) {
        TSLog.d(TAG, "received empty initial status; cleared network map")
      }
      return
    }

    val self = notify.SelfChange
    if (initial == null && self != null) {
      if (next == null || !next.isSameSelf(self)) {
        // A self node change is a profile boundary. It resets the implicit bus
        // state, so the publisher must resend any UserProfiles referenced by the
        // new profile. Clear before applying this Notify's UserProfiles below so
        // profiles included in the same update are retained.
        userProfiles.clear()
        next = self.toEmptyNetworkMap()
        if (BuildConfig.DEBUG) {
          TSLog.d(
              TAG,
              "received self change for a different node; cleared peers and users before applying deltas",
          )
        }
      }
    }

    // Peer deltas require a self node to establish which tailnet they belong to.
    // Wait for InitialStatus or SelfChange to provide one.
    if (next == null) {
      return
    }

    notify.UserProfiles?.let { userProfiles.putAll(it) }

    if (!notify.UserProfiles.isNullOrEmpty()) {
      next = next.copy(UserProfiles = userProfiles.toMap())
    }
    if (self != null) {
      next =
          next.copy(
              SelfNode = self.withDisplayNames(next.magicDNSSuffix()),
              AllCaps = self.capabilities(),
          )
    }
    val removed = notify.PeersRemoved
    if (!removed.isNullOrEmpty()) {
      val removedIDs = removed.toSet()
      next = next.copy(Peers = next.Peers?.filterNot { removedIDs.contains(it.ID) })
    }
    val changed = notify.PeersChanged
    if (!changed.isNullOrEmpty()) {
      val suffix = next.magicDNSSuffix()
      next =
          next.copy(
              Peers =
                  mergeDeviceUpdates(
                      next.SelfNode,
                      next.Peers.orEmpty(),
                      changed.map { it.withDisplayNames(suffix) },
                  ),
          )
    }

    val patches = notify.PeerChangedPatch
    if (!patches.isNullOrEmpty()) {
      val peers = next.Peers.orEmpty()
      val patched = applyPeerPatches(peers, patches)
      if (patched !== peers) next = next.copy(Peers = patched)
    }
    // StateFlow already performs structural equality before publishing.
    if (next !== cur) _netmap.value = next
    if (initial != null) {
      if (BuildConfig.DEBUG) {
        TSLog.d(
            TAG,
            "updated network map from initial status: peers=${next.Peers?.size ?: 0}, users=${next.UserProfiles.size}, selfUser=${next.SelfNode.User}",
        )
      }
    }
  }

  private fun IpnState.Status.toNetworkMapOrNull(
      profiles: Map<String, Tailcfg.UserProfile>,
  ): Netmap.NetworkMap? {
    val self = loggedInSelf?.toNode(this) ?: return null
    return Netmap.NetworkMap(
        SelfNode = self,
        Peers =
            mergeDeviceUpdates(self, emptyList(), Peer?.values?.map { it.toNode(this) }.orEmpty()),
        Domain = CurrentTailnet?.Name.orEmpty(),
        UserProfiles = profiles,
        TKAEnabled = false,
        DNS = null,
        AllCaps = self.capabilities(),
    )
  }

  private fun Tailcfg.Node.capabilities() = CapMap?.keys?.toList() ?: Capabilities.orEmpty()

  private fun Tailcfg.Node.toEmptyNetworkMap(): Netmap.NetworkMap {
    val suffix = magicDNSSuffix()
    val self = withDisplayNames(suffix)
    return Netmap.NetworkMap(
        SelfNode = self,
        Peers = emptyList(),
        Domain = suffix,
        UserProfiles = emptyMap(),
        TKAEnabled = false,
        DNS = null,
        AllCaps = self.capabilities(),
    )
  }

  private fun IpnState.PeerStatus.toNode(status: IpnState.Status): Tailcfg.Node {
    val computedName = displayName(status)
    val computedNameWithHost =
        if (HostName.isNotEmpty() && !computedName.equals(HostName, ignoreCase = true)) {
          "$computedName ($HostName)"
        } else {
          computedName
        }
    val allowedIPs =
        AllowedIPs
            ?: buildList {
              TailscaleIPs?.let { addAll(it) }
              PrimaryRoutes?.let { addAll(it) }
              if (ExitNodeOption) {
                add("0.0.0.0/0")
                add("::/0")
              }
            }
    return Tailcfg.Node(
        ID = NodeID,
        StableID = ID,
        Name = DNSName.ifEmpty { HostName },
        User = UserID,
        Sharer = AltSharerUserID.takeIf { it != 0L },
        Key = PublicKey,
        KeyExpiry = KeyExpiry,
        Addresses = TailscaleIPs,
        AllowedIPs = allowedIPs,
        Hostinfo =
            Tailcfg.Hostinfo(
                OS = OS,
                Hostname = HostName,
                ShareeNode = ShareeNode,
                Location = Location,
            ),
        LastSeen = LastSeen,
        Online = Online,
        Capabilities = Capabilities,
        CapMap = CapMap,
        ComputedName = computedName,
        ComputedNameWithHost = computedNameWithHost,
    )
  }

  private fun IpnState.PeerStatus.displayName(status: IpnState.Status): String {
    val computed = computedName(status)
    return computed.ifEmpty { HostName.ifEmpty { PublicKey } }
  }

  // isSameSelf reports whether self can be applied as a mutation to this
  // synthetic NetworkMap. This is intentionally a boundary check, not a full
  // node equality check: if any stable self identity field differs, a WatchIPNBus
  // delta stream has crossed to a different profile/tailnet and the peer set must
  // be rebuilt from that stream instead of merged with stale peers.
  private fun Netmap.NetworkMap.isSameSelf(self: Tailcfg.Node): Boolean {
    if (SelfNode.ID != 0L && self.ID != 0L && SelfNode.ID != self.ID) {
      return false
    }
    if (
        SelfNode.StableID.isNotEmpty() &&
            self.StableID.isNotEmpty() &&
            SelfNode.StableID != self.StableID
    ) {
      return false
    }
    if (SelfNode.User != 0L && self.User != 0L && SelfNode.User != self.User) {
      return false
    }
    return true
  }

  private fun Netmap.NetworkMap.magicDNSSuffix(): String = SelfNode.magicDNSSuffix()

  private fun Tailcfg.Node.magicDNSSuffix(): String {
    val name = Name.trim('.')
    val suffix = name.substringAfter('.', missingDelimiterValue = name)
    return suffix.trim('.')
  }

  private fun Tailcfg.Node.withDisplayNames(magicDNSSuffix: String): Tailcfg.Node {
    if (!ComputedName.isNullOrEmpty() && !ComputedNameWithHost.isNullOrEmpty()) {
      return this
    }
    val name = Name.trim('.').removeSuffix(".$magicDNSSuffix")
    var hostIfDifferent = Hostinfo.Hostname.orEmpty()
    if (name.equals(hostIfDifferent, ignoreCase = true)) {
      hostIfDifferent = ""
    }
    val computedName =
        when {
          name.isNotEmpty() -> name
          hostIfDifferent.isNotEmpty() -> {
            val host = hostIfDifferent
            hostIfDifferent = ""
            host
          }
          else -> Key
        }
    val computedNameWithHost =
        if (hostIfDifferent.isNotEmpty()) "$computedName ($hostIfDifferent)" else computedName
    return copy(ComputedName = computedName, ComputedNameWithHost = computedNameWithHost)
  }
}

internal fun Notify.nextSelfNodeUpdate(
    previous: SelfNodeUpdate?,
): SelfNodeUpdate? {
  if (InitialStatus == null && SelfChange == null) return previous

  return SelfNodeUpdate(
      revision = (previous?.revision ?: 0L) + 1,
      stableID = SelfChange?.StableID ?: InitialStatus?.loggedInSelf?.ID,
  )
}

// The engine always fills in Status.Self. Before login and after logout it has
// an empty identity, which means there is no self node.
private val IpnState.Status.loggedInSelf: IpnState.PeerStatus?
  get() = Self?.takeIf { it.ID.isNotEmpty() }
