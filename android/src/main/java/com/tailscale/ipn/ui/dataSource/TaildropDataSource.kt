// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import android.content.Context
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TaildropUsageTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
  private val appContext = context.applicationContext

  override val peerChanges = Notifier.netmap.fileTargetChanges()
  override val state = Notifier.state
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
    applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
      // The multipart endpoint keys its manifest by name and can report successful
      // progress even when the receiver returns an HTTP error. Serialize independent
      // requests so each file gets an authoritative response, including duplicate names.
      val client = Client(applicationScope)
      var recorded = false
      for (file in files) {
        val result =
            com.tailscale.ipn.awaitSingleCallback<String> { done ->
              client.putTaildropFiles(appContext, peer.StableID, listOf(file), done)
            }
        completionHandler(file.ID, result)
        if (result.isSuccess && !recorded) {
          recorded = true
          val userID = Notifier.netmap.value?.SelfNode?.User ?: 0L
          TaildropUsageTracker.updateLastUsed(appContext, userID, peer.StableID)
        }
      }
    }
  }

  override fun startVPN() {
    UninitializedApp.get().startVPN()
  }
}
