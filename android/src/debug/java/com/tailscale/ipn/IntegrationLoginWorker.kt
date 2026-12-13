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
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CompletableDeferred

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

    return try {
      login(controlURL, authKey)
      Result.success()
    } catch (e: Exception) {
      TSLog.e(TAG, "integration login failed: $e")
      Result.failure()
    }
  }

  private suspend fun login(controlURL: String, authKey: String) {
    val app = App.get()
    app.startForegroundForLogin()

    val client = Client(app.applicationScope)
    val maskedPrefs =
        Ipn.MaskedPrefs().apply {
          ControlURL = controlURL
          LoggedOut = false
        }

    val prefs = await<Ipn.Prefs> { client.editPrefs(maskedPrefs, it) }.getOrThrow()
    prefs.WantRunning = true

    val opts = Ipn.Options(UpdatePrefs = prefs, AuthKey = authKey)
    await<Unit> { client.start(opts, it) }.getOrThrow()
    await<Unit> { client.startLoginInteractive(it) }.getOrThrow()
    app.startVPN()
  }

  private suspend fun <T> await(call: ((kotlin.Result<T>) -> Unit) -> Unit): kotlin.Result<T> {
    val result = CompletableDeferred<kotlin.Result<T>>()
    call { result.complete(it) }
    return result.await()
  }

  companion object {
    const val TAG = "IntegrationLoginWorker"
    const val WORK_NAME = "ipn-integration-login"
    const val EXTRA_CONTROL_URL = "control_url"
    const val EXTRA_AUTH_KEY = "auth_key"
  }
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
