// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.StatusOption
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.util.AndroidTVUtil

private val supportsChip
  get() = Build.VERSION.SDK_INT >= 36 && !AndroidTVUtil.isAndroidTV()

internal fun Context.openNotificationSettings(
    action: String = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
): Boolean {
  for (target in setOf(action, Settings.ACTION_APP_NOTIFICATION_SETTINGS)) {
    val intent = Intent(target).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    if (target == Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        intent.putExtra(Settings.EXTRA_CHANNEL_ID, UninitializedApp.LIVE_CHANNEL_ID)
    try {
      startActivity(intent)
      return true
    } catch (_: ActivityNotFoundException) {
      // Some devices only expose the per-app page.
    } catch (_: SecurityException) {
      // An OEM or device policy can restrict the more specific page.
    }
  }
  return false
}

@Composable
internal fun SetupStatusSwitch() {
  LiveStatusSwitch(if (supportsChip) StatusOption.Chip else StatusOption.Timer, setup = true)
}

@Composable
private fun LiveStatusSwitch(option: StatusOption, setup: Boolean = false) {
  val app = UninitializedApp.get()
  val context = LocalContext.current
  val notifications =
      remember(context) { context.getSystemService(NotificationManager::class.java) }
  val display by app.liveStatus.collectAsStateWithLifecycle()
  val chip = option == StatusOption.Chip
  val enabled = if (chip) display.chip else display.timer
  var promotionBlocked by remember { mutableStateOf(false) }
  var blocked by remember { mutableStateOf(false) }
  var channelBlocked by remember { mutableStateOf(false) }
  fun refresh() {
    channelBlocked =
        notifications.getNotificationChannel(UninitializedApp.LIVE_CHANNEL_ID)?.importance ==
            NotificationManager.IMPORTANCE_NONE
    blocked = channelBlocked || !notifications.areNotificationsEnabled()
    promotionBlocked =
        chip && Build.VERSION.SDK_INT >= 36 && !notifications.canPostPromotedNotifications()
  }
  var pendingEnable by rememberSaveable { mutableStateOf(false) }
  LifecycleResumeEffect(context) {
    refresh()
    if (pendingEnable && !blocked) app.setLiveStatus(option, true)
    pendingEnable = false
    onPauseOrDispose {}
  }
  var denied by rememberSaveable { mutableStateOf(false) }
  val permission =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        denied = !allowed
        if (allowed) app.setLiveStatus(option, true)
        refresh()
      }
  ListItemSwitch(
      titleRes =
          when {
            setup -> R.string.wm_live_title
            chip -> R.string.wm_chip_title
            else -> R.string.wm_timer_title
          },
      subtitle =
          stringResource(
              if (blocked && (enabled || denied || channelBlocked)) R.string.wm_live_disabled
              else if (chip) R.string.wm_chip_detail else R.string.wm_live_detail,
          ),
      isOn = enabled && !blocked,
      onToggle = { want ->
        refresh()
        when {
          !want || !blocked -> app.setLiveStatus(option, want)
          Build.VERSION.SDK_INT >= 33 && !channelBlocked && !denied && !enabled ->
              permission.launch(Manifest.permission.POST_NOTIFICATIONS)
          else -> {
            pendingEnable =
                context.openNotificationSettings(
                    if (channelBlocked) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                    else Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                )
            if (!pendingEnable) denied = true
          }
        }
      },
  )
  if (Build.VERSION.SDK_INT >= 36 && promotionBlocked && enabled && !blocked) {
    val launchFailed = rememberLaunchFailure()
    WaymeshLink(
        R.drawable.baseline_notifications_none_24,
        R.string.wm_chip_settings,
        {
          if (
              !context.openNotificationSettings(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
          )
              launchFailed()
        },
    )
  }
}

@Composable
fun NotificationsView(backToPermissionsView: () -> Unit) {
  val tv = AndroidTVUtil.isAndroidTV()
  val context = LocalContext.current
  val launchFailed = rememberLaunchFailure()
  SettingsPage(R.string.permission_post_notifications, backToPermissionsView, isTv = tv) {
    val scene = sceneClock(760)
    Column(
        Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp, vertical = 10.dp),
    ) {
      if (!tv) NetworkHero(R.drawable.baseline_notifications_none_24)
      Panel(Modifier.liftIn(scene, .05f)) {
        if (supportsChip) LiveStatusSwitch(StatusOption.Chip)
        LiveStatusSwitch(StatusOption.Timer)
        Hint(
            stringResource(
                if (supportsChip) R.string.wm_chip_explain else R.string.wm_live_explain,
            ),
        )
      }
      Spacer(Modifier.height(12.dp))
      Panel(Modifier.liftIn(scene, .18f)) {
        Text(
            stringResource(R.string.permission_post_notifications_needed),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WaymeshLink(
            R.drawable.wm_filter,
            R.string.open_notification_settings,
            { if (!context.openNotificationSettings()) launchFailed() },
        )
      }
    }
  }
}
