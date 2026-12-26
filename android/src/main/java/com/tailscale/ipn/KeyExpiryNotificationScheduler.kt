// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.tailscale.ipn.ui.util.TimeUtil
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

object KeyExpiryNotificationScheduler {
  private const val WORK_NAME = "key-expiry-notification"

  private const val PREFS_NAME = "key-expiry-notification"
  private const val PREF_CURRENT_EXPIRY = "current-expiry"
  private const val PREF_WORK_ID = "work-id"
  private const val PREF_WARNED_EXPIRY = "warned-expiry"

  const val INPUT_EXPECTED_EXPIRY = "expected-expiry"

  @Synchronized
  fun schedule(
      context: Context,
      expiryString: String,
      notice: String?,
      workManager: () -> WorkManager = { WorkManager.getInstance(context) },
  ) {
    val expiry = runCatching { Instant.parse(expiryString) }.getOrNull()

    if (expiry == null || !Instant.now().isBefore(expiry)) {
      cancel(context, workManager)
      return
    }

    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    // Every process start schedules again. Do not repeat a warning the user may have dismissed.
    if (
        prefs.getString(PREF_WARNED_EXPIRY, null) == expiryString &&
            prefs.getString(PREF_CURRENT_EXPIRY, null) == expiryString
    )
        return

    NotificationManagerCompat.from(context).cancel(App.KEY_EXPIRY_NOTIFICATION_ID)

    val window = notice?.let { TimeUtil.duration(it) } ?: Duration.ofHours(24)

    val warningAt = expiry.minus(window)
    val delayMillis = Duration.between(Instant.now(), warningAt).toMillis().coerceAtLeast(0)

    val input = Data.Builder().putString(INPUT_EXPECTED_EXPIRY, expiryString).build()

    val request =
        OneTimeWorkRequestBuilder<KeyExpiryNotificationWorker>()
            .setInputData(input)
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .build()

    // A changed notice period replaces work even when the key expiry stays the same.
    prefs.edit {
      putString(PREF_CURRENT_EXPIRY, expiryString)
      putString(PREF_WORK_ID, request.id.toString())
      remove(PREF_WARNED_EXPIRY)
    }
    workManager()
        .enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
  }

  @Synchronized
  fun cancel(
      context: Context,
      workManager: () -> WorkManager = { WorkManager.getInstance(context) },
  ) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (!prefs.contains(PREF_CURRENT_EXPIRY)) return
    prefs.edit {
      remove(PREF_CURRENT_EXPIRY)
      remove(PREF_WORK_ID)
      remove(PREF_WARNED_EXPIRY)
    }

    workManager().cancelUniqueWork(WORK_NAME)

    NotificationManagerCompat.from(context).cancel(App.KEY_EXPIRY_NOTIFICATION_ID)
  }

  // WorkManager cancellation cannot stop a worker already preparing its notification.
  // Check and post under the same lock used to replace or cancel the warning.
  @Synchronized
  internal fun notifyIfCurrent(context: Context, expiry: String, workId: UUID, post: () -> Unit) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getString(PREF_CURRENT_EXPIRY, null) != expiry) return
    // Work scheduled before the upgrade has no stored ID until its first replacement.
    val currentId = prefs.getString(PREF_WORK_ID, null)
    if (currentId != null && currentId != workId.toString()) return
    if (prefs.getString(PREF_WARNED_EXPIRY, null) == expiry) return
    val expiresAt = runCatching { Instant.parse(expiry) }.getOrNull() ?: return
    if (!Instant.now().isBefore(expiresAt)) return
    post()
    prefs.edit { putString(PREF_WARNED_EXPIRY, expiry) }
  }
}
