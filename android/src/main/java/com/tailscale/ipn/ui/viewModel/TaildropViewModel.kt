// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.TaildropDataSource
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.view.ErrorDialogType
import kotlin.collections.filter
import kotlin.collections.orEmpty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class TaildropViewModelFactory(
    private val dataSource: TaildropDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(TaildropViewModel::class.java)) {
      return TaildropViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

class TaildropViewModel(
    private val dataSource: TaildropDataSource,
) : ViewModel() {
  private val TAG = "TaildropViewModel"
  private val requestedTransfers = dataSource.requestedTransfers

  // Represents the state of a file transfer
  enum class TransferState {
    SENDING,
    SENT,
    FAILED,
  }

  // The backend can be running without a tunnel, and then no peer is reachable.
  private fun canSend(state: Ipn.State, vpnActive: Boolean) =
      state == Ipn.State.Running && vpnActive

  val ready: StateFlow<Boolean> =
      combine(dataSource.state, dataSource.vpnActive, ::canSend)
          .stateIn(
              viewModelScope,
              SharingStarted.Eagerly,
              canSend(dataSource.state.value, dataSource.vpnActive.value),
          )

  // The backend status drops the content URI. Keep only this share's
  // originals, keyed by attempt ID (two documents can have the same name).
  private val requests = MutableStateFlow<Map<String, Ipn.OutgoingFile>>(emptyMap())
  private val rejected = MutableStateFlow<Set<String>>(emptySet())
  private val _transfers = MutableStateFlow<List<Ipn.OutgoingFile>>(emptyList())
  val transfers: StateFlow<List<Ipn.OutgoingFile>> = _transfers

  // The total size of all pending files, or null if any of them has an unknown size.
  val totalSize: Long?
    get() = totalSize(requestedTransfers.value)

  // Recently shared-to devices (capped at 3) and everything else.
  private val _recentPeers = MutableStateFlow<List<Tailcfg.Node>>(emptyList())
  val recentPeers: StateFlow<List<Tailcfg.Node>> = _recentPeers.asStateFlow()
  private val _otherPeers = MutableStateFlow<List<Tailcfg.Node>>(emptyList())
  val otherPeers: StateFlow<List<Tailcfg.Node>> = _otherPeers.asStateFlow()

  // Non-null if there's an error to be rendered.
  private val _showDialog = MutableStateFlow<ErrorDialogType?>(null)
  val showDialog: StateFlow<ErrorDialogType?> = _showDialog.asStateFlow()

  // Both describe only the first load. Later reloads keep the shown lists, even on failure.
  val loadFailed = MutableStateFlow(false)
  val loading = MutableStateFlow(true)
  private val retry = MutableStateFlow(0)
  private var loaded = false

  fun retryDiscovery() {
    retry.value++
  }

  // The host collects only while visible. A peer list change or an explicit retry
  // triggers discovery, never an idle timer. Cancellation invalidates old results.
  suspend fun discover() {
    combine(ready, dataSource.peerChanges, retry) { ready, _, _ -> ready }
        .collectLatest { ready ->
          if (!ready) {
            loaded = false
            _recentPeers.value = emptyList()
            _otherPeers.value = emptyList()
            return@collectLatest
          }
          if (!loaded) {
            loading.value = true
            loadFailed.value = false
          }
          val result =
              kotlinx.coroutines.suspendCancellableCoroutine<
                  Result<com.tailscale.ipn.ui.dataSource.TaildropPeers>,
              > { cont ->
                dataSource.loadPeers(kotlinx.coroutines.CoroutineScope(cont.context)) {
                  cont.resumeWith(Result.success(it))
                }
              }
          result.onSuccess {
            loaded = true
            _recentPeers.value = it.recent
            _otherPeers.value = it.other
          }
          loadFailed.value = !loaded
          loading.value = false
        }
  }

  init {
    viewModelScope.launch {
      // Map the outgoing files by their PeerId since we need to display them for each peer
      // We only need to track files which are pending send, everything else is irrelevant.
      combine(dataSource.outgoingFiles, requests, rejected) { files, pending, errors ->
            // Some updates omit finished files. Retain their final result until
            // the next request or an explicit retry replaces that attempt ID.
            transferRows(pending, _transfers.value.filter { it.Finished } + files.orEmpty(), errors)
          }
          .collect { _transfers.value = it }
    }
    viewModelScope.launch {
      requestedTransfers.collect {
        requests.value = emptyMap()
        rejected.value = emptySet()
      }
    }
  }

  private fun totalSize(files: List<Ipn.OutgoingFile>): Long? =
      if (files.any { it.DeclaredSize < 0 }) null else files.sumOf { it.DeclaredSize }

  // Calculates the overall progress for a set of outgoing files, or null if it is unknown
  private fun progress(transfers: List<Ipn.OutgoingFile>): Double? {
    val total = totalSize(transfers)?.toDouble() ?: return null
    val sent = transfers.sumOf { it.Sent }.toDouble()
    if (total < 0.1) return 0.0
    return (sent / total).coerceIn(0.0, 1.0)
  }

  // Calculates the overall state of a set of file transfers.
  // peerId: The peer ID to check for transfers.
  // transfers: The list of outgoing file transfers for the peer.
  private fun transferState(transfers: List<Ipn.OutgoingFile>): TransferState? {
    // No transfers? Nothing state
    if (transfers.isEmpty()) return null

    return if (transfers.all { it.Finished }) {
      // Everything done?  SENT if all succeeded, FAILED if any failed.
      if (transfers.any { !it.Succeeded }) TransferState.FAILED else TransferState.SENT
    } else {
      // Not complete, we're still sending
      TransferState.SENDING
    }
  }

  // Commences the file transfer to the specified node iff
  fun share(node: Tailcfg.Node) {
    if (node.Online != true) {
      _showDialog.value = ErrorDialogType.SHARE_DEVICE_NOT_CONNECTED
      return
    }

    if (requests.value.values.any { it.PeerID == node.StableID }) return
    send(node, requestedTransfers.value.map { it.prepare(node.StableID) })
  }

  fun reselect(
      peer: String,
      id: String,
      uri: android.net.Uri,
      resolver: android.content.ContentResolver,
  ) {
    val old = requests.value[id] ?: return
    viewModelScope.launch {
      val matches =
          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                  val columns =
                      arrayOf(
                          android.provider.OpenableColumns.DISPLAY_NAME,
                          android.provider.OpenableColumns.SIZE,
                      )
                  resolver.query(uri, columns, null, null, null)?.use { cursor ->
                    cursor.moveToFirst() &&
                        cursor.getString(0) == old.Name &&
                        (old.DeclaredSize < 0 ||
                            (!cursor.isNull(1) && cursor.getLong(1) == old.DeclaredSize))
                  } == true
                }
                .getOrDefault(false)
          }
      if (requests.value[id] !== old) return@launch
      val node = (_recentPeers.value + _otherPeers.value).firstOrNull { it.StableID == peer }
      if (matches && node != null) retryFile(node, id, uri)
      else _showDialog.value = ErrorDialogType.SHARE_FAILED
    }
  }

  fun retryFile(node: Tailcfg.Node, id: String, replacement: android.net.Uri? = null) {
    val old = requests.value[id] ?: return
    if (node.Online != true) {
      _showDialog.value = ErrorDialogType.SHARE_DEVICE_NOT_CONNECTED
      return
    }
    val current =
        transferRows(
            requests.value,
            _transfers.value.filter { it.Finished } + dataSource.outgoingFiles.value.orEmpty(),
            rejected.value,
        )
    if (
        !ready.value ||
            current.none {
              it.ID == id && it.PeerID == node.StableID && it.Finished && !it.Succeeded
            }
    )
        return
    val attempt = old.prepare(node.StableID)
    if (replacement != null) {
      attempt.uri = replacement
      attempt.inlineShare = null
    }
    rejected.value -= id
    send(node, listOf(attempt), id)
  }

  private fun send(node: Tailcfg.Node, files: List<Ipn.OutgoingFile>, replace: String? = null) {
    if (files.isEmpty()) return
    requests.value = (requests.value - replace.orEmpty()) + files.associateBy { it.ID }
    dataSource.sendFiles(node, files) { id, result ->
      if (result.isFailure)
          viewModelScope.launch {
            if (id in requests.value) {
              rejected.value += id
              _showDialog.value = ErrorDialogType.SHARE_FAILED
            }
          }
    }
  }

  fun dismissDialog() {
    _showDialog.value = null
  }

  fun startVPN() = dataSource.startVPN()

  data class PeerTransferStatus(
      val state: TransferState,
      val progress: Double?,
  )

  fun transferStatusForPeer(files: List<Ipn.OutgoingFile>): PeerTransferStatus? {
    val status = transferState(files) ?: return null
    val progress = if (status == TransferState.SENDING) progress(files) else 0.0
    return PeerTransferStatus(status, progress)
  }
}

internal fun transferRows(
    requests: Map<String, Ipn.OutgoingFile>,
    updates: List<Ipn.OutgoingFile>,
    rejected: Set<String>,
): List<Ipn.OutgoingFile> {
  val status = updates.associateBy { it.ID }
  return requests.values.map { file ->
    val row = status[file.ID]?.takeIf { it.PeerID == file.PeerID }
    when {
      file.ID in rejected -> file.copy(Finished = true, Succeeded = false)
      else -> row ?: file
    }
  }
}
