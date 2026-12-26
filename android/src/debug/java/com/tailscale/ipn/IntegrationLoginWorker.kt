// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * Test-only worker used by emulator integration tests to log a debug APK into a local testcontrol
 * server with an auth key.
 *
 * Only the debug manifest registers IntegrationLoginReceiver. Neither class ships in release
 * builds.
 */
class IntegrationLoginWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
  override suspend fun getForegroundInfo(): ForegroundInfo = workerForegroundInfo()

  override suspend fun doWork(): Result {
    if (!BuildConfig.DEBUG) {
      return Result.failure()
    }

    val controlURL = inputData.getString(EXTRA_CONTROL_URL)
    val authKey = inputData.getString(EXTRA_AUTH_KEY)
    if (controlURL.isNullOrBlank() || authKey.isNullOrBlank()) {
      TSLog.e(TAG, "missing $EXTRA_CONTROL_URL or $EXTRA_AUTH_KEY")
      return Result.failure()
    }

    val app = App.get()
    return try {
      app.startForegroundForLogin()
      login(Client(app.applicationScope), controlURL, authKey)
      if (
          startIntegrationVpn(Notifier.state, app.getAppScopedViewModel().vpnActive, app::startVPN)
      ) {
        Result.success()
      } else {
        TSLog.e(TAG, "VPN start rejected")
        Result.failure()
      }
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      TSLog.e(TAG, "Login failed: ${e.javaClass.simpleName}, backend=${Notifier.state.value}")
      Result.failure()
    } finally {
      app.awaitingBrowser.value = false
    }
  }

  private suspend fun login(client: Client, controlURL: String, authKey: String) {
    val maskedPrefs =
        Ipn.MaskedPrefs().apply {
          ControlURL = controlURL
          LoggedOut = false
        }

    awaitSingleCallback<Unit> { client.editPrefsAndStart(maskedPrefs, authKey, it) }.getOrThrow()
    awaitSingleCallback(client::startLoginInteractive).getOrThrow()
  }

  companion object {
    const val TAG = "IntegrationLoginWorker"
    const val WORK_NAME = "ipn-integration-login"
    const val EXTRA_CONTROL_URL = "control_url"
    const val EXTRA_AUTH_KEY = "auth_key"
  }
}

// The host allows two minutes each for registration and VPN establishment.
internal suspend fun startIntegrationVpn(
    state: StateFlow<Ipn.State>,
    active: StateFlow<Boolean>,
    start: () -> Boolean,
): Boolean =
    withTimeout(4 * 60_000L) {
      // The callback queues authentication. Some networks need the tunnel to reach Running.
      state.first { it == Ipn.State.Starting || it == Ipn.State.Running }
      start() &&
          combine(state, active) { engine, up -> engine == Ipn.State.Running && up }.first { it }
    }

/** Only the shell and other DUMP permission holders can send the integration fixture. */
class IntegrationLoginReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != "app.waymesh.android.integration.LOGIN") return
    val controlURL = intent.getStringExtra(IntegrationLoginWorker.EXTRA_CONTROL_URL) ?: return
    val authKey = intent.getStringExtra(IntegrationLoginWorker.EXTRA_AUTH_KEY) ?: return
    val request =
        OneTimeWorkRequestBuilder<IntegrationLoginWorker>()
            .setInputData(
                workDataOf(
                    IntegrationLoginWorker.EXTRA_CONTROL_URL to controlURL,
                    IntegrationLoginWorker.EXTRA_AUTH_KEY to authKey,
                ),
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(IntegrationLoginWorker.WORK_NAME)
            .build()
    // Keep the receiver alive until the enqueue transaction commits. The shell
    // can then distinguish a dropped broadcast from a login that failed later.
    val ordered = isOrderedBroadcast
    val pending = goAsync()
    try {
      val queued =
          WorkManager.getInstance(context)
              .enqueueUniqueWork(
                  IntegrationLoginWorker.WORK_NAME,
                  ExistingWorkPolicy.REPLACE,
                  request,
              )
              .result
      queued.addListener(
          {
            try {
              queued.get()
              if (ordered) pending.resultCode = Activity.RESULT_OK
            } catch (e: Exception) {
              TSLog.e(
                  IntegrationLoginWorker.TAG,
                  "Could not enqueue integration login: ${e.javaClass.simpleName}",
              )
            } finally {
              pending.finish()
            }
          },
          { it.run() },
      )
    } catch (e: Exception) {
      pending.finish()
      throw e
    }
  }
}
