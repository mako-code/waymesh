// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.notifier

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tailscale.ipn.App
import com.tailscale.ipn.InlineShareActionReceiver
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.PendingInlineShare
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mock
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.withSettings
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(MockitoJUnitRunner::class)
class TaildropNotifierTest {
  @Mock private lateinit var managers: MockedStatic<NotificationManagerCompat>
  @Mock private lateinit var permissions: MockedStatic<ContextCompat>
  @Mock private lateinit var uris: MockedStatic<Uri>
  @Mock private lateinit var pendingIntents: MockedStatic<PendingIntent>
  @Mock(answer = Answers.RETURNS_SELF) private lateinit var intents: MockedConstruction<Intent>

  @Test
  fun onlyTheFirstFileOfABatchMakesASound() {
    val batch = TaildropNotifier.FileBatch()
    val quiet = listOf(0L, 4_000L, 13_000L, 23_000L, 60_000L).map(batch::joinsPrevious)
    assertEquals(listOf(false, true, true, false, false), quiet)
  }

  @Test
  fun collidingSharesGetSeparateNotificationsTapsAndDismissals() {
    val context = mock<Context> { on { getString(any()) } doReturn "label" }
    permissions
        .`when`<Int> {
          ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
        }
        .thenReturn(PackageManager.PERMISSION_GRANTED)
    val manager = mock<NotificationManagerCompat>()
    managers
        .`when`<NotificationManagerCompat> { NotificationManagerCompat.from(context) }
        .thenReturn(manager)
    val notification = mock<Notification>()
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    assertEquals("Aa".hashCode(), "BB".hashCode())
    mockConstruction(
            NotificationCompat.Builder::class.java,
            withSettings().defaultAnswer(Answers.RETURNS_SELF),
        ) { builder, _ ->
          whenever(builder.build()).thenReturn(notification)
        }
        .use {
          for (id in listOf("Aa", "BB")) {
            val tapUri = mock<Uri>()
            val dismissUri = mock<Uri>()
            uris.`when`<Uri> { Uri.fromParts("waymesh-taildrop", id, "tap") }.thenReturn(tapUri)
            uris
                .`when`<Uri> { Uri.fromParts("waymesh-taildrop", id, "dismiss") }
                .thenReturn(dismissUri)
            TaildropNotifier.notify(context, PendingInlineShare(id, InlineShare.Kind.TEXT, "hello"))
            val (tap, dismiss) = intents.constructed().takeLast(2)
            verify(tap).data = tapUri
            verify(tap).putExtra(InlineShareActionReceiver.EXTRA_ID, id)
            verify(dismiss).data = dismissUri
            verify(dismiss).action = InlineShareActionReceiver.ACTION_DISMISS
            verify(dismiss).putExtra(InlineShareActionReceiver.EXTRA_ID, id)
            pendingIntents.verify { PendingIntent.getActivity(context, 0, tap, flags) }
            pendingIntents.verify { PendingIntent.getBroadcast(context, 0, dismiss, flags) }
            verify(manager).notify(id, 0, notification)
          }
        }
  }

  @Test
  fun dismissAfterSwipeNeverCancelsAnUnrelatedLegacyFileWithTheSameHash() {
    val context = mock<Context>()
    val manager = mock<NotificationManagerCompat>()
    managers
        .`when`<NotificationManagerCompat> { NotificationManagerCompat.from(context) }
        .thenReturn(manager)
    val first = "content://files/Aa"
    val second = "content://files/BB"
    assertEquals(first.hashCode(), second.hashCode())
    val old = mock<Notification> { on { channelId } doReturn App.FILE_CHANNEL_ID }
    val legacy =
        mock<StatusBarNotification> {
          on { id } doReturn first.hashCode()
          on { notification } doReturn old
        }
    whenever(manager.activeNotifications).thenReturn(listOf(legacy))
    TaildropNotifier.cancel(context, second)
    verify(manager).cancel(second, 0)
    verify(manager, never()).cancel(first.hashCode())

    // A pre-upgrade inline ID colliding with an ordinary file is not a match either.
    TaildropNotifier.cancel(context, PendingInlineShare(first, InlineShare.Kind.TEXT, "old"))
    verify(manager, never()).cancel(first.hashCode())
  }

  @Test
  fun onlyPreUpgradeInboxEntriesCanCancelAnUntaggedInlineNotification() {
    val context = mock<Context>()
    val manager = mock<NotificationManagerCompat>()
    managers
        .`when`<NotificationManagerCompat> { NotificationManagerCompat.from(context) }
        .thenReturn(manager)
    val legacy =
        Json.decodeFromString<PendingInlineShare>(
            """{"id":"Aa","kind":"TEXT","content":"old","received":1}""",
        )
    val new = InlineReceipts().register(legacy.copy(id = "BB"))
    val restored = Json.decodeFromString<PendingInlineShare>(Json.encodeToString(new))
    assertEquals(legacy.id.hashCode(), restored.id.hashCode())
    val old = mock<Notification> { on { channelId } doReturn App.FILE_CHANNEL_ID }
    old.deleteIntent = mock()
    val untagged =
        mock<StatusBarNotification> {
          on { id } doReturn legacy.id.hashCode()
          on { notification } doReturn old
        }
    val tagged = mock<StatusBarNotification> { on { tag } doReturn legacy.id }
    whenever(manager.activeNotifications).thenReturn(listOf(tagged, untagged), listOf(untagged))
    TaildropNotifier.cancel(context, restored)
    verify(manager).cancel(restored.id, 0)
    verify(manager, never()).cancel(legacy.id.hashCode())

    TaildropNotifier.cancel(context, legacy)
    verify(manager).cancel(legacy.id, 0)
    verify(manager, never()).cancel(legacy.id.hashCode())
    whenever(old.channelId).thenReturn("another-channel")
    TaildropNotifier.cancel(context, legacy)
    verify(manager, never()).cancel(legacy.id.hashCode())
    whenever(old.channelId).thenReturn(App.FILE_CHANNEL_ID)
    TaildropNotifier.cancel(context, legacy)
    verify(manager).cancel(legacy.id.hashCode())
  }
}
