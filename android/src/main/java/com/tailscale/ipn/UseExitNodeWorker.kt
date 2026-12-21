// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.notifier.Notifier
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private const val EDIT_PREFS_TIMEOUT_MILLIS = 35_000L
private const val NETMAP_TIMEOUT_MILLIS = 10_000L

internal suspend fun <T> awaitSingleCallback(
    register: ((kotlin.Result<T>) -> Unit) -> Unit,
): kotlin.Result<T> = suspendCancellableCoroutine { continuation ->
  val completed = AtomicBoolean(false)
  continuation.invokeOnCancellation { completed.set(true) }
  register { result ->
    if (completed.compareAndSet(false, true)) {
      continuation.resume(result)
    }
  }
}

internal fun buildExitNodePrefs(exitNodeId: String?, allowLanAccess: Boolean): Ipn.MaskedPrefs =
    Ipn.MaskedPrefs().apply {
      ExitNodeID = exitNodeId
      ExitNodeAllowLANAccess = allowLanAccess
    }

internal fun exitNodePrefsMatch(
    prefs: Ipn.Prefs,
    exitNodeId: String?,
    allowLanAccess: Boolean,
): Boolean = prefs.activeExitNodeID == exitNodeId && prefs.ExitNodeAllowLANAccess == allowLanAccess

// After a cold start the first map can arrive without peers, so wait for the peer itself. Callers
// read the map again for the specific error.
internal suspend fun Flow<Netmap.NetworkMap?>.awaitPeer(name: String) {
  withTimeoutOrNull(NETMAP_TIMEOUT_MILLIS) {
    first { map -> map?.Peers?.any { it.displayName == name } == true }
  }
}

class UseExitNodeWorker(appContext: Context, workerParams: WorkerParameters) :
    CoroutineWorker(appContext, workerParams) {
  override suspend fun getForegroundInfo(): ForegroundInfo = workerForegroundInfo()

  override suspend fun doWork(): Result {
    if (!ExternalAutomation.allowed(applicationContext)) return Result.failure()
    val app = App.get()
    suspend fun runAndGetResult(): String? {
      val exitNodeName = inputData.getString(EXIT_NODE_NAME)

      val exitNodeId =
          if (exitNodeName.isNullOrEmpty()) {
            null
          } else {
            if (!app.isAbleToStartVPN()) {
              return app.getString(R.string.vpn_is_not_ready_to_start)
            }

            Notifier.netmap.awaitPeer(exitNodeName)
            val peers =
                (Notifier.netmap.value
                        ?: run {
                          return@runAndGetResult app.getString(R.string.not_connected)
                        })
                    .Peers
                    ?: run {
                      return@runAndGetResult app.getString(R.string.no_peers_found)
                    }

            val filteredPeers = peers.filter { it.displayName == exitNodeName }.toList()

            // Never show the caller's text: any opted-in app can send it.
            if (filteredPeers.isEmpty()) {
              return app.getString(R.string.no_peers_with_name_found)
            } else if (filteredPeers.size > 1) {
              return app.getString(R.string.multiple_peers_with_name_found, exitNodeName)
            } else if (!filteredPeers[0].isExitNode) {
              return app.getString(R.string.peer_with_name_is_not_an_exit_node, exitNodeName)
            }

            filteredPeers[0].StableID
          }

      val allowLanAccess = inputData.getBoolean(ALLOW_LAN_ACCESS, false)
      val prefsOut = buildExitNodePrefs(exitNodeId, allowLanAccess)
      val editResult =
          withTimeoutOrNull(EDIT_PREFS_TIMEOUT_MILLIS) {
            coroutineScope {
              awaitSingleCallback<Ipn.Prefs> { done -> Client(this).editPrefs(prefsOut, done) }
            }
          } ?: return app.getString(R.string.use_exit_node_intent_timed_out)

      val appliedPrefs = editResult.getOrElse {
        return it.message ?: app.getString(R.string.use_exit_node_intent_unknown_error)
      }
      if (!exitNodePrefsMatch(appliedPrefs, exitNodeId, allowLanAccess)) {
        return app.getString(R.string.use_exit_node_intent_not_applied)
      }
      return null
    }

    val result = runAndGetResult()

    return if (result != null) {
      val intent =
          Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
          }
      val pendingIntent: PendingIntent =
          PendingIntent.getActivity(
              app,
              UninitializedApp.STATUS_EXIT_NODE_FAILURE_NOTIFICATION_ID,
              intent,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )

      val notification =
          NotificationCompat.Builder(app, app.failureChannel())
              .setSmallIcon(R.drawable.ic_notification)
              .setContentTitle(app.getString(R.string.use_exit_node_intent_failed))
              .setContentText(result)
              .setContentIntent(pendingIntent)
              .setAutoCancel(true)
              .build()

      app.notifyStatus(notification, UninitializedApp.STATUS_EXIT_NODE_FAILURE_NOTIFICATION_ID)

      Result.failure(Data.Builder().putString(ERROR_KEY, result).build())
    } else {
      NotificationManagerCompat.from(app)
          .cancel(UninitializedApp.STATUS_EXIT_NODE_FAILURE_NOTIFICATION_ID)
      Result.success()
    }
  }

  companion object {
    const val EXIT_NODE_NAME = "EXIT_NODE_NAME"
    const val ALLOW_LAN_ACCESS = "ALLOW_LAN_ACCESS"
    const val ERROR_KEY = "error"
  }
}
