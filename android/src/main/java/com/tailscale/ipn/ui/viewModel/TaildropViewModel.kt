// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.dataSource.TaildropDataSource
import com.tailscale.ipn.ui.dataSource.TaildropPeers
import com.tailscale.ipn.ui.dataSource.TaildropSender
import com.tailscale.ipn.ui.dataSource.currentTaildropSender
import com.tailscale.ipn.ui.dataSource.fileTargetChanges
import com.tailscale.ipn.ui.dataSource.taildropSenders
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
  private val currentSender
    get() = dataSource.netmap.currentTaildropSender()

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
  private data class Attempts(val sender: TaildropSender, val files: Map<String, Ipn.OutgoingFile>)

  private val requests = MutableStateFlow<Attempts?>(null)
  private val rejected = MutableStateFlow<Set<String>>(emptySet())
  private val _transfers = MutableStateFlow<List<Ipn.OutgoingFile>>(emptyList())
  val transfers: StateFlow<List<Ipn.OutgoingFile>> = _transfers

  // The total size of all pending files, or null if any of them has an unknown size.
  val totalSize: Long?
    get() = totalSize(requestedTransfers.value)

  // Publish the sender and both lists together so a tap identifies the account that drew the row.
  private val _peers = MutableStateFlow<TaildropPeers?>(null)
  val peers = _peers.asStateFlow()

  // Non-null if there's an error to be rendered.
  private val _showDialog = MutableStateFlow<ErrorDialogType?>(null)
  val showDialog: StateFlow<ErrorDialogType?> = _showDialog.asStateFlow()

  // Only a refresh for the same sender may keep the shown lists on failure.
  val loadFailed = MutableStateFlow(false)
  val loading = MutableStateFlow(true)
  private val retry = MutableStateFlow(0)

  fun retryDiscovery() {
    retry.value++
  }

  // The host collects only while visible. A fast switch can finish with the same map.
  // Observe the mutation as well so new taps get a fresh sender even then.
  suspend fun discover() {
    val targets = dataSource.netmap.fileTargetChanges()
    combine(ready, targets, retry, AccountMutations.state) { ready, _, _, _ -> ready }
        .collectLatest { ready ->
          val sender = currentSender
          if (!ready || _peers.value?.sender != sender) _peers.value = null
          if (!ready) return@collectLatest
          if (sender == null) {
            val busy = AccountMutations.state.value.busy
            loading.value = busy
            loadFailed.value = !busy
            return@collectLatest
          }
          if (_peers.value == null) {
            loading.value = true
            loadFailed.value = false
          }
          val result =
              kotlinx.coroutines.suspendCancellableCoroutine<Result<TaildropPeers>> { cont ->
                dataSource.loadPeers(kotlinx.coroutines.CoroutineScope(cont.context)) {
                  cont.resumeWith(Result.success(it))
                }
              }
          if (sender != currentSender) return@collectLatest
          result.onSuccess { if (it.sender == sender) _peers.value = it }
          loadFailed.value = _peers.value == null
          loading.value = false
        }
  }

  init {
    viewModelScope.launch {
      combine(dataSource.outgoingFiles, requests, rejected) { files, pending, errors ->
            // Some updates omit finished files. Retain their final result until
            // the next request or an explicit retry replaces that attempt ID.
            transferRows(
                pending?.files.orEmpty(),
                _transfers.value.filter { it.Finished } + files.orEmpty(),
                errors,
            )
          }
          .collect { _transfers.value = it }
    }
    viewModelScope.launch {
      // Discovery pauses behind the document picker. Identity changes must still invalidate
      // the old target list and any attempts that could be retried from it.
      combine(requestedTransfers, dataSource.netmap.taildropSenders()) { _, sender -> sender }
          .collect { sender ->
            if (_peers.value?.sender != sender) _peers.value = null
            requests.value = null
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

  // The combined flow and the last rendered row can lag a disconnect.
  private fun canSendTo(node: Tailcfg.Node, sender: TaildropSender): Boolean {
    val targets = _peers.value
    val target = targets?.find(node.StableID)
    _showDialog.value =
        when {
          sender != currentSender || sender != targets?.sender || target == null ->
              ErrorDialogType.SHARE_FAILED
          node.Online != true || target.Online != true -> ErrorDialogType.SHARE_DEVICE_NOT_CONNECTED
          !canSend(dataSource.state.value, dataSource.vpnActive.value) ->
              ErrorDialogType.SHARE_FAILED
          else -> return true
        }
    return false
  }

  fun share(node: Tailcfg.Node, sender: TaildropSender) {
    if (!canSendTo(node, sender)) return
    if (requests.value?.files?.values?.any { it.PeerID == node.StableID } == true) return
    send(sender, node, requestedTransfers.value.map { it.prepare(node.StableID) })
  }

  fun reselect(
      peer: String?,
      id: String?,
      uri: android.net.Uri,
      resolver: android.content.ContentResolver,
  ) {
    val attempts = requests.value
    val old = id?.let { attempts?.files?.get(it) }
    // A restored picker can outlive the share or the process that started it.
    if (old == null || old.PeerID != peer || attempts?.sender != currentSender) {
      _showDialog.value = ErrorDialogType.SHARE_FAILED
      return
    }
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
      val node = _peers.value?.find(old.PeerID)
      if (matches && node != null && requests.value?.files?.get(old.ID) === old)
          retryFile(node, old.ID, uri)
      else _showDialog.value = ErrorDialogType.SHARE_FAILED
    }
  }

  fun retryFile(node: Tailcfg.Node, id: String, replacement: android.net.Uri? = null) {
    val attempts = requests.value ?: return
    val old = attempts.files[id] ?: return
    if (!canSendTo(node, attempts.sender)) return
    val current =
        transferRows(
            attempts.files,
            _transfers.value.filter { it.Finished } + dataSource.outgoingFiles.value.orEmpty(),
            rejected.value,
        )
    if (
        current.none {
          it.ID == id && it.PeerID == node.StableID && it.Finished && !it.Succeeded
        }
    ) {
      if (replacement != null) _showDialog.value = ErrorDialogType.SHARE_FAILED
      return
    }
    val attempt = old.prepare(node.StableID)
    if (replacement != null) {
      attempt.uri = replacement
      attempt.inlineShare = null
    }
    rejected.value -= id
    send(attempts.sender, node, listOf(attempt), id)
  }

  private fun send(
      sender: TaildropSender,
      node: Tailcfg.Node,
      files: List<Ipn.OutgoingFile>,
      replace: String? = null,
  ) {
    if (files.isEmpty()) return
    val previous = requests.value?.takeIf { it.sender == sender }?.files.orEmpty()
    requests.value = Attempts(sender, (previous - replace.orEmpty()) + files.associateBy { it.ID })
    dataSource.sendFiles(sender, node, files) { id, result ->
      if (result.isFailure)
          viewModelScope.launch {
            if (id in requests.value?.files.orEmpty() && sender == currentSender) {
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
