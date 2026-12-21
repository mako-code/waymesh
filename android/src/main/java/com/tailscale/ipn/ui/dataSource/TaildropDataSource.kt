// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.tailscale.ipn.App
import com.tailscale.ipn.MainActivity
import com.tailscale.ipn.TaildropSendService
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TaildropUsageTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TaildropPeers(
    val recent: List<Tailcfg.Node>,
    val other: List<Tailcfg.Node>,
)

interface TaildropDataSource {
  val peerChanges: kotlinx.coroutines.flow.Flow<*>
    get() = kotlinx.coroutines.flow.flowOf(Unit)

  val requestedTransfers: StateFlow<List<Ipn.OutgoingFile>>
  val state: StateFlow<Ipn.State>
  val vpnActive: StateFlow<Boolean>
  val outgoingFiles: StateFlow<List<Ipn.OutgoingFile>?>

  fun loadPeers(
      scope: CoroutineScope,
      completionHandler: (Result<TaildropPeers>) -> Unit,
  )

  fun sendFiles(
      peer: Tailcfg.Node,
      files: List<Ipn.OutgoingFile>,
      completionHandler: (String, Result<String>) -> Unit,
  )

  fun startVPN()
}

// Endpoint, DERP and similar updates arrive often and do not change who can receive files.
internal fun Flow<Netmap.NetworkMap?>.fileTargetChanges(): Flow<Map<String, Boolean?>?> {
  val targets = map { netmap -> netmap?.Peers?.associate { it.StableID to it.Online } }
  return targets.distinctUntilChanged()
}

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

  override val peerChanges = Notifier.netmap.fileTargetChanges()
  override val state = Notifier.state
  override val vpnActive = App.get().getAppScopedViewModel().vpnActive
  override val outgoingFiles = Notifier.outgoingFiles

  override fun loadPeers(
      scope: CoroutineScope,
      completionHandler: (Result<TaildropPeers>) -> Unit,
  ) {
    Client(scope).fileTargets { result ->
      result
          .onSuccess { targets ->
            val userID = Notifier.netmap.value?.SelfNode?.User ?: 0L
            val (recent, other) =
                TaildropUsageTracker.partitionByRecency(
                    appContext,
                    userID,
                    targets.map { it.Node },
                )
            val onlineFirst =
                other.sortedWith(
                    compareByDescending<Tailcfg.Node> { it.Online ?: false }
                        .thenBy { (it.ComputedName ?: it.Name).lowercase() },
                )
            completionHandler(Result.success(TaildropPeers(recent, onlineFirst)))
          }
          .onFailure { completionHandler(Result.failure(it)) }
    }
  }

  override fun sendFiles(
      peer: Tailcfg.Node,
      files: List<Ipn.OutgoingFile>,
      completionHandler: (String, Result<String>) -> Unit,
  ) {
    val uris = files.filter { it.inlineShare == null }.map { it.uri }
    val sender = Notifier.netmap.value?.SelfNode?.StableID
    val releaseAccess = TaildropSendService.holdAccess(appContext, uris)
    applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
      try {
        // The multipart endpoint keys its manifest by name and can report successful
        // progress even when the receiver returns an HTTP error. Serialize independent
        // requests so each file gets an authoritative response, including duplicate names.
        val client = Client(applicationScope)
        var recorded = false
        for (file in files) {
          val result =
              failedSends.track(sender, file) {
                com.tailscale.ipn.awaitSingleCallback { done ->
                  client.putTaildropFiles(appContext, peer.StableID, listOf(file), done)
                }
              }
          completionHandler(file.ID, result)
          if (result.isSuccess && !recorded) {
            recorded = true
            val userID = Notifier.netmap.value?.SelfNode?.User ?: 0L
            TaildropUsageTracker.updateLastUsed(appContext, userID, peer.StableID)
          }
        }
      } finally {
        releaseAccess()
      }
    }
  }

  override fun startVPN() {
    val app = UninitializedApp.get()
    if (app.isAbleToStartVPN() && VpnService.prepare(appContext) == null) app.startVPN()
    else // The main screen handles login and VPN consent.
        appContext.startActivity(
            Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
  }
}

/** [sender] is this device's node ID, which differs per account. */
internal data class FailedSend(val sender: String?, val file: Ipn.OutgoingFile)

/**
 * The backend reports a send the receiver refused as successful, and does not know about files that
 * could not be opened.
 */
internal class FailedSends {
  private val _sends = MutableStateFlow<List<FailedSend>>(emptyList())
  val sends: StateFlow<List<FailedSend>> = _sends

  suspend fun track(
      sender: String?,
      file: Ipn.OutgoingFile,
      send: suspend () -> Result<String>,
  ): Result<String> {
    val result = send()
    if (result.isFailure) {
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
    sender: String?,
): List<Ipn.OutgoingFile> {
  if (failed.isEmpty()) return reported
  val failedIds = failed.mapTo(mutableSetOf()) { it.file.ID }
  val reportedIds = reported.mapTo(mutableSetOf()) { it.ID }
  val rows = reported.map {
    if (it.ID in failedIds) it.copy(Finished = true, Succeeded = false) else it
  }
  val unreported =
      failed.filter { it.sender == sender && it.file.ID !in reportedIds }.map { it.file }
  return (rows + unreported).sortedBy {
    runCatching { java.time.OffsetDateTime.parse(it.Started).toInstant() }
        .getOrDefault(java.time.Instant.MIN)
  }
}
