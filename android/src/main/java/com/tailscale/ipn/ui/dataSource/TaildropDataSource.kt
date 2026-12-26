// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import android.content.Context
import com.tailscale.ipn.App
import com.tailscale.ipn.TaildropSendService
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.connectOrOpenApp
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.KeyNodePublic
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.model.UserID
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.AccountMutations
import com.tailscale.ipn.util.TaildropUsageTracker
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Different control servers can assign identical stable IDs and users. Both initial status
// and self changes include this profile's public node key in the same self snapshot.
internal data class TaildropAccount(
    private val id: StableNodeID,
    private val user: UserID,
    private val key: KeyNodePublic,
) {
  override fun toString() = "TaildropAccount"

  // Preserve old numeric preference entries without attributing them to either server.
  fun recencyKey() =
      "node:" +
          MessageDigest.getInstance("SHA-256").digest("$user:$key:$id".toByteArray()).toHexString()
}

private val zeroNodeKey = "nodekey:" + "0".repeat(64)

private fun Netmap.NetworkMap?.taildropAccount() =
    this?.SelfNode?.takeIf {
          it.StableID.isNotBlank() && it.User != 0L && it.Key.isNotBlank() && it.Key != zeroNodeKey
        }
        ?.let { TaildropAccount(it.StableID, it.User, it.Key) }

// History belongs to the account, but taps and queued attempts expire even on A -> B -> A.
@ConsistentCopyVisibility
data class TaildropSender
internal constructor(
    internal val account: TaildropAccount,
    private val generation: AccountMutations.State,
)

internal fun StateFlow<Netmap.NetworkMap?>.currentTaildropSender(): TaildropSender? {
  val generation = AccountMutations.state.value
  if (generation.busy) return null
  val account = value.taildropAccount() ?: return null
  if (generation !== AccountMutations.state.value) return null
  return TaildropSender(account, generation)
}

internal fun StateFlow<Netmap.NetworkMap?>.taildropSenders(): Flow<TaildropSender?> =
    combine(this, AccountMutations.state) { _, _ -> currentTaildropSender() }.distinctUntilChanged()

data class TaildropPeers(
    val sender: TaildropSender,
    val recent: List<Tailcfg.Node>,
    val other: List<Tailcfg.Node>,
) {
  fun find(id: StableNodeID) =
      recent.firstOrNull { it.StableID == id } ?: other.firstOrNull { it.StableID == id }
}

interface TaildropDataSource {
  val netmap: StateFlow<Netmap.NetworkMap?>
  val requestedTransfers: StateFlow<List<Ipn.OutgoingFile>>
  val state: StateFlow<Ipn.State>
  val vpnActive: StateFlow<Boolean>
  val outgoingFiles: StateFlow<List<Ipn.OutgoingFile>?>

  fun loadPeers(
      scope: CoroutineScope,
      completionHandler: (Result<TaildropPeers>) -> Unit,
  )

  fun sendFiles(
      sender: TaildropSender,
      peer: Tailcfg.Node,
      files: List<Ipn.OutgoingFile>,
      completionHandler: (String, Result<String>) -> Unit,
  )

  fun startVPN()
}

private data class FileTargetState(
    val user: Long,
    val online: Boolean?,
    val name: String,
    val os: String?,
)

// Account and row changes affect discovery. Endpoint and DERP churn does not.
internal fun Flow<Netmap.NetworkMap?>.fileTargetChanges(): Flow<Map<String, Boolean?>?> =
    map { netmap ->
      val peers =
          netmap?.Peers?.associate {
            it.StableID to FileTargetState(it.User, it.Online, it.displayName, it.Hostinfo.OS)
          }
      netmap.taildropAccount() to peers
    }
    .distinctUntilChanged()
    .map { (_, peers) -> peers?.mapValues { it.value.online } }

class TaildropDataSourceImpl(
    override val requestedTransfers: StateFlow<List<Ipn.OutgoingFile>>,
    context: Context,
    private val applicationScope: CoroutineScope,
) : TaildropDataSource {
  companion object {
    // Outlives the share screen.
    internal val failedSends = FailedSends()
  }

  private val appContext = context.applicationContext

  override val netmap = Notifier.netmap
  override val state = Notifier.state
  override val vpnActive = App.get().getAppScopedViewModel().vpnActive
  override val outgoingFiles = Notifier.outgoingFiles

  override fun loadPeers(
      scope: CoroutineScope,
      completionHandler: (Result<TaildropPeers>) -> Unit,
  ) {
    val sender = netmap.currentTaildropSender()
    if (sender == null) {
      completionHandler(Result.failure(IllegalStateException("Missing Taildrop sender")))
      return
    }
    Client(scope).fileTargets { result ->
      result
          .onSuccess { targets ->
            if (sender != netmap.currentTaildropSender()) {
              completionHandler(Result.failure(IllegalStateException("Taildrop sender changed")))
              return@onSuccess
            }
            val (recent, other) =
                TaildropUsageTracker.partitionByRecency(
                    appContext,
                    sender.account.recencyKey(),
                    targets.map { it.Node },
                )
            val onlineFirst =
                other.sortedWith(
                    compareByDescending<Tailcfg.Node> { it.Online ?: false }
                        .thenBy { (it.ComputedName ?: it.Name).lowercase() },
                )
            completionHandler(Result.success(TaildropPeers(sender, recent, onlineFirst)))
          }
          .onFailure { completionHandler(Result.failure(it)) }
    }
  }

  override fun sendFiles(
      sender: TaildropSender,
      peer: Tailcfg.Node,
      files: List<Ipn.OutgoingFile>,
      completionHandler: (String, Result<String>) -> Unit,
  ) {
    val peerId = peer.StableID
    val uris = files.filter { it.inlineShare == null }.map { it.uri }
    val releaseAccess = TaildropSendService.holdAccess(appContext, uris)
    applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
      try {
        // The multipart endpoint keys its manifest by name and can report successful
        // progress even when the receiver returns an HTTP error. Serialize independent
        // requests so each file gets an authoritative response, including duplicate names.
        val client = Client(applicationScope)
        failedSends.sendBatch(
            sender,
            files,
            currentSender = netmap::currentTaildropSender,
            completionHandler = completionHandler,
            recordUsage = { account ->
              TaildropUsageTracker.updateLastUsed(appContext, account.recencyKey(), peerId)
            },
        ) { file, isCurrentSender ->
          awaitSingleCallback { done ->
            client.putTaildropFiles(appContext, peerId, listOf(file), isCurrentSender, done)
          }
        }
      } finally {
        releaseAccess()
      }
    }
  }

  override fun startVPN() {
    appContext.connectOrOpenApp()
  }
}

internal data class FailedSend(val sender: TaildropSender, val file: Ipn.OutgoingFile)

/**
 * The backend reports a send the receiver refused as successful, and does not know about files that
 * could not be opened.
 */
internal class FailedSends {
  private val _sends = MutableStateFlow<List<FailedSend>>(emptyList())
  val sends: StateFlow<List<FailedSend>> = _sends

  suspend fun sendBatch(
      sender: TaildropSender?,
      files: List<Ipn.OutgoingFile>,
      currentSender: () -> TaildropSender?,
      completionHandler: (String, Result<String>) -> Unit,
      recordUsage: (TaildropAccount) -> Unit,
      send: suspend (file: Ipn.OutgoingFile, isCurrentSender: () -> Boolean) -> Result<String>,
  ) {
    var stopped = false
    // Both the queue and the final dispatch check this. Once either sees a change, finish
    // every remaining row as skipped even if the original account becomes active again.
    fun isCurrentSender(): Boolean {
      if (!stopped) stopped = sender == null || currentSender() != sender
      return !stopped
    }
    var recorded = false
    for (file in files) {
      val result =
          track(sender, file) {
            if (isCurrentSender()) send(file, ::isCurrentSender)
            else Result.failure(IllegalStateException("Taildrop sender changed"))
          }
      completionHandler(file.ID, result)
      if (result.isSuccess && !recorded && sender != null) {
        recorded = true
        recordUsage(sender.account)
      }
    }
  }

  suspend fun track(
      sender: TaildropSender?,
      file: Ipn.OutgoingFile,
      send: suspend () -> Result<String>,
  ): Result<String> {
    val result = send()
    if (result.isFailure && sender != null) {
      val failed =
          file.copy(
              Started = java.time.Instant.now().toString(),
              Finished = true,
              Succeeded = false,
          )
      _sends.update { (it + FailedSend(sender, failed)).takeLast(MAX) }
    }
    return result
  }

  companion object {
    // More than the Taildrop page lists, because these also correct rows from the backend.
    const val MAX = 100
  }
}

// Combines what the backend reports with the failures only the app knows about. The backend can
// still report files of the previous account after a switch, so those are corrected too, but only
// failures of the current one add rows.
internal fun withFailedSends(
    reported: List<Ipn.OutgoingFile>,
    failed: List<FailedSend>,
    sender: TaildropSender?,
): List<Ipn.OutgoingFile> {
  if (failed.isEmpty()) return reported
  val failedIds = failed.mapTo(mutableSetOf()) { it.file.ID }
  val reportedIds = reported.mapTo(mutableSetOf()) { it.ID }
  val rows = reported.map {
    if (it.ID in failedIds) it.copy(Finished = true, Succeeded = false) else it
  }
  val unreported =
      failed
          .filter { it.sender.account == sender?.account && it.file.ID !in reportedIds }
          .map { it.file }
  return (rows + unreported).sortedBy {
    runCatching { java.time.OffsetDateTime.parse(it.Started).toInstant() }
        .getOrDefault(java.time.Instant.MIN)
  }
}
