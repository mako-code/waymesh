// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Favorites
import com.tailscale.ipn.ui.model.FavoritesRequest
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.ProfileID
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.util.TSLog
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

class FavoritesManager(
    private val ipnStateFlow: StateFlow<Ipn.State>,
    netmapFlow: StateFlow<Netmap.NetworkMap?>,
    private val scope: CoroutineScope,
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val writeDebounce: Duration = 350.milliseconds,
    private val retryDelay: Duration = 2.seconds,
) {
  private val TAG = "FavoritesManager"

  private val _favorites = MutableStateFlow<Favorites?>(null)
  val favorites: StateFlow<Favorites?> = _favorites

  private val _writing = MutableStateFlow(false)
  val writing: StateFlow<Boolean> = _writing

  private val nodeFlow = netmapFlow.map { it?.SelfNode?.StableID }

  private data class QueuedWrite(
      val request: FavoritesRequest,
      val revision: Long,
      val generation: Long,
  )

  private val client = Client(scope)
  // newer request replaces undelivered one
  private val writes = Channel<QueuedWrite>(Channel.CONFLATED)

  // All below guarded by dispatcher
  private var currentProfile: ProfileID? = null
  private var loadedForProfile: ProfileID? = null
  private var loadedForNode: StableNodeID? = null
  private var profileSeq = 0L
  private var pendingWrite: Job? = null
  private var lastConfirmed: Favorites? = null
  private var editRevision = 0L
  private var generation = 0L

  init {
    scope.launch(dispatcher) {
      combine(ipnStateFlow, nodeFlow) { state, node -> state to node }
          .distinctUntilChanged()
          .collect { (state, node) ->
            val seq = ++profileSeq
            if (node != loadedForNode) {
              loadedForNode = node
              reset()
            }
            if (state == Ipn.State.Running) resolveProfile(seq)
          }
    }

    scope.launch(dispatcher) { for (request in writes) write(request) }
  }

  private fun retryBackoff(attempt: Int) = retryDelay * (1 shl attempt.coerceAtMost(5))

  private fun resolveProfile(seq: Long, attempt: Int = 0) {
    client.currentProfile { result ->
      scope.launch(dispatcher) {
        if (seq != profileSeq || ipnStateFlow.value != Ipn.State.Running) return@launch
        val profile =
            result
                .getOrElse {
                  TSLog.e(TAG, "Error loading current profile: ${it.message}")
                  delay(retryBackoff(attempt))
                  if (seq == profileSeq && ipnStateFlow.value == Ipn.State.Running)
                      resolveProfile(seq, attempt + 1)
                  return@launch
                }
                .ID
        if (profile.isEmpty()) return@launch
        if (profile != currentProfile) {
          reset()
          currentProfile = profile
        }
        if (loadedForProfile != profile) {
          loadedForProfile = profile
          load(profile)
        }
      }
    }
  }

  private fun reset() {
    generation++
    currentProfile = null
    loadedForProfile = null
    pendingWrite?.cancel()
    writes.tryReceive() // drop write queued for previous profile
    lastConfirmed = null
    _writing.value = false
    _favorites.value = null
  }

  private fun load(profile: ProfileID, attempt: Int = 0) {
    val loadGeneration = generation
    client.getFavorites { result ->
      scope.launch(dispatcher) {
        if (loadGeneration != generation || currentProfile != profile) return@launch
        result
            .onSuccess {
              lastConfirmed = it
              _favorites.value = it
            }
            .onFailure {
              TSLog.e(TAG, "Error loading favorites: ${it.message}")
              loadedForProfile = null
              // Without loaded favorites the star does nothing, so keep trying while
              // connected. Reconnecting starts a fresh load.
              scope.launch(dispatcher) {
                delay(retryBackoff(attempt))
                if (
                    loadGeneration == generation &&
                        currentProfile == profile &&
                        loadedForProfile == null &&
                        ipnStateFlow.value == Ipn.State.Running
                ) {
                  loadedForProfile = profile
                  load(profile, attempt + 1)
                }
              }
            }
      }
    }
  }

  private suspend fun write(queued: QueuedWrite) {
    if (queued.generation != generation) return
    _writing.value = true

    try {
      val result = suspendCancellableCoroutine { cont ->
        client.setFavorites(queued.request) { cont.resume(it) }
      }

      if (queued.generation != generation) return
      result
          .onSuccess { lastConfirmed = it }
          .onFailure {
            TSLog.e(TAG, "Error writing favorites: ${it.message}")
            if (queued.revision == editRevision) {
              _favorites.value = lastConfirmed
            }
          }
    } finally {
      _writing.value = false
    }
  }

  fun toggleDevice(id: StableNodeID) {
    scope.launch(dispatcher) {
      val current = _favorites.value ?: return@launch
      pendingWrite?.cancel()

      val request = current.withToggledDevice(id)
      val queued = QueuedWrite(request, ++editRevision, generation)
      _favorites.value = request.pins

      pendingWrite =
          scope.launch(dispatcher) {
            delay(writeDebounce)
            writes.trySend(queued)
          }
    }
  }
}
