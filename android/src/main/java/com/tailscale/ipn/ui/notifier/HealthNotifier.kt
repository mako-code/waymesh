// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tailscale.ipn.App
import com.tailscale.ipn.MainActivity
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.model.Health
import com.tailscale.ipn.ui.model.Health.UnhealthyState
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class HealthNotifier(
    healthStateFlow: StateFlow<Health.State?>,
    ipnStateFlow: StateFlow<Ipn.State>,
    scope: CoroutineScope,
    private val notificationManager: NotificationManagerCompat,
) {
  companion object {
    const val HEALTH_CHANNEL_ID = "tailscale-health"
    // PendingIntent identity ignores Intent flags. Other MainActivity intents use their own codes.
    private const val OPEN_REQUEST_CODE = 6
  }

  private val TAG = "health"
  private val ignoredWarnableCodes: Set<String> =
      setOf(
          // Ignored on Android because installing unstable takes quite some effort
          "is-using-unstable-version",

          // Ignored on Android because we already have a dedicated connected/not connected
          // notification
          "wantrunning-false",

          // Names an engine version that nobody can install into Waymesh. The updater offers
          // Waymesh releases. Security updates have their own code and stay visible.
          "update-available",
      )

  // An immediate dispatcher can read both flows inside the constructor.
  private val _currentWarnings = MutableStateFlow<Set<UnhealthyState>>(setOf())
  val currentWarnings = _currentWarnings.asStateFlow()
  private val _currentIcon = MutableStateFlow<Int?>(null)
  val currentIcon = _currentIcon.asStateFlow()

  init {
    scope.launch {
      ipnStateFlow
          .flatMapLatest { ipnState ->
            if (ipnState == Ipn.State.Running) {
              healthStateFlow
                  .distinctUntilChanged { old, new ->
                    old?.Warnings.orEmpty() == new?.Warnings.orEmpty()
                  }
                  .debounce(3000)
            } else {
              // Serialize clearing with any warning already queued by the running session.
              flowOf(null)
            }
          }
          .collect { health ->
            TSLog.d(TAG, "Health updated: ${health?.Warnings?.keys?.sorted()}")
            notifyHealthUpdated(health?.Warnings?.values.orEmpty().filterNotNull())
          }
    }
  }

  private fun notifyHealthUpdated(warnings: List<UnhealthyState>) {
    val codes = warnings.mapTo(hashSetOf()) { it.WarnableCode }
    val before = currentWarnings.value.associateBy { it.WarnableCode }
    val next =
        warnings
            .filter {
              it.WarnableCode !in ignoredWarnableCodes &&
                  !it.hiddenByDependencies(codes) &&
                  ("warming-up" !in codes || it == before[it.WarnableCode])
            }
            .associateBy { it.WarnableCode }

    // Android can retain a higher-severity notification from a previous process.
    // Cancel every removed code, but never cancel a replacement with the same ID.
    for ((code, old) in before) {
      val current = next[code]
      if (
          current == null ||
              (old.Severity == Health.Severity.high && current.Severity != Health.Severity.high)
      ) {
        notificationManager.cancel(code.hashCode())
      }
    }
    for ((code, warning) in next) {
      if (warning.Severity == Health.Severity.high && warning != before[code])
          sendNotification(warning.Title, warning.Text, code)
    }
    _currentWarnings.value = next.values.toSet()
    updateIcon()
  }

  private fun updateIcon() {
    if (currentWarnings.value.isEmpty()) {
      _currentIcon.value = null
      return
    }
    if (
        currentWarnings.value.any {
          (it.Severity == Health.Severity.high || it.ImpactsConnectivity == true)
        }
    ) {
      _currentIcon.value = R.drawable.warning_rounded
    } else {
      _currentIcon.value = R.drawable.info
    }
  }

  private fun sendNotification(title: String, text: String, code: String) {
    TSLog.d(TAG, "Sending notification for $code")
    val context = App.get().applicationContext
    val open =
        PendingIntent.getActivity(
            context,
            OPEN_REQUEST_CODE,
            Intent(context, MainActivity::class.java).apply {
              flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val notification =
        NotificationCompat.Builder(context, HEALTH_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setOnlyAlertOnce(true)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .build()
    if (
        ActivityCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED
    ) {
      TSLog.d(TAG, "Notification permission not granted")
      return
    }
    notificationManager.notify(code.hashCode(), notification)
  }
}
