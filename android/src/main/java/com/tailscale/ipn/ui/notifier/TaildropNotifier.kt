// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tailscale.ipn.App
import com.tailscale.ipn.InlineShareActionReceiver
import com.tailscale.ipn.InlineShareActivity
import com.tailscale.ipn.R
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.PendingInlineShare
import com.tailscale.ipn.util.TSLog

object TaildropNotifier {
  private const val TAG = "TaildropNotifier"
  // The full file URI or inbox ID is the notification tag and the PendingIntent data.
  private const val NOTIFICATION_ID = 0
  // Notification extras cross a binder transaction; keep the preview well clear of its limit.
  private const val PREVIEW_CHARS = 120
  // Files sent together arrive one by one. Only the first of them makes a sound.
  private const val QUIET_MS = 10_000L
  private val fileBatch = FileBatch()
  internal val inlineReceipts = InlineReceipts()

  internal class FileBatch {
    private var lastFile = -QUIET_MS

    @Synchronized
    fun joinsPrevious(now: Long): Boolean {
      val joins = now - lastFile < QUIET_MS
      lastFile = now
      return joins
    }
  }

  fun cancel(context: Context, id: String) {
    NotificationManagerCompat.from(context).cancel(id, NOTIFICATION_ID)
  }

  fun cancel(context: Context, share: PendingInlineShare) {
    // Only the inline inbox survives an upgrade. Never guess a legacy ID for a new receipt
    // when the user has already swiped away its tagged notification.
    if (share.taggedNotification) return cancel(context, share.id)
    val manager = NotificationManagerCompat.from(context)
    val id = share.id
    val active = manager.activeNotifications
    val legacyId = id.hashCode()
    if (
        active.none { it.tag == id && it.id == NOTIFICATION_ID } &&
            active.any {
              it.tag == null &&
                  it.id == legacyId &&
                  it.notification.channelId == App.FILE_CHANNEL_ID &&
                  it.notification.deleteIntent != null
            }
    ) {
      manager.cancel(legacyId)
    } else {
      manager.cancel(id, NOTIFICATION_ID)
    }
  }

  fun notifyFile(context: Context, uri: String, name: String) {
    inlineReceipts.receivedFile(uri)
    val tapIntent =
        Intent(context, InlineShareActivity::class.java)
            .putExtra(InlineShareActionReceiver.EXTRA_FILE, uri)
    val quiet = fileBatch.joinsPrevious(SystemClock.elapsedRealtime())
    post(
        context,
        uri,
        context.getString(R.string.taildrop_file_received),
        name.take(PREVIEW_CHARS),
        context.getString(R.string.taildrop_tap_to_open),
        tapIntent,
    ) {
      setAutoCancel(true).setSilent(quiet)
    }
  }

  fun notify(context: Context, pending: PendingInlineShare) {
    val title: String
    val body: String
    val subtitle: String
    when (pending.kind) {
      InlineShare.Kind.URL -> {
        title = context.getString(R.string.taildrop_link_received)
        body = pending.content.take(PREVIEW_CHARS)
        subtitle = context.getString(R.string.taildrop_tap_to_open)
      }
      InlineShare.Kind.TEXT -> {
        title = context.getString(R.string.taildrop_text_received)
        body = pending.content.take(PREVIEW_CHARS).replace("\n", " ")
        subtitle = context.getString(R.string.taildrop_tap_to_copy)
      }
    }

    val tapIntent =
        Intent(context, InlineShareActivity::class.java)
            .putExtra(InlineShareActionReceiver.EXTRA_ID, pending.id)

    // Without a delete intent a swipe-away is invisible to us, leaving the inbox entry
    // (and, for URLs, the file) behind.
    val dismissIntent =
        Intent(context, InlineShareActionReceiver::class.java).apply {
          action = InlineShareActionReceiver.ACTION_DISMISS
          data = Uri.fromParts("waymesh-taildrop", pending.id, "dismiss")
          putExtra(InlineShareActionReceiver.EXTRA_ID, pending.id)
        }

    val dismissPendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    post(context, pending.id, title, body, subtitle, tapIntent) {
      setAutoCancel(false).setDeleteIntent(dismissPendingIntent)
    }
  }

  private fun post(
      context: Context,
      id: String,
      title: String,
      body: String,
      subtitle: String,
      tapIntent: Intent,
      customize: NotificationCompat.Builder.() -> NotificationCompat.Builder,
  ) {
    if (
        ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
    ) {
      TSLog.d(TAG, "POST_NOTIFICATIONS not granted; skipping Taildrop notification")
      return
    }

    val pendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            tapIntent.apply {
              data = Uri.fromParts("waymesh-taildrop", id, "tap")
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    // Shared text is often a secret, and so can a file name be. The lock screen leaves both out.
    val redacted =
        NotificationCompat.Builder(context, App.FILE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setSubText(subtitle)
            .build()

    val notification =
        NotificationCompat.Builder(context, App.FILE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(redacted)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .customize()
            .build()

    NotificationManagerCompat.from(context).notify(id, NOTIFICATION_ID, notification)
  }
}
