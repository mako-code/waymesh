// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions

class KeyExpiryNotificationTest {
  private val expiry = Instant.now().plusSeconds(3600).toString()
  private val other = Instant.now().plusSeconds(7200).toString()
  private val prefs = MemoryPreferences()
  private val context =
      mock<Context> {
        on { getSharedPreferences("key-expiry-notification", Context.MODE_PRIVATE) } doReturn prefs
      }
  private val work = mock<WorkManager>()
  private val notifications = mock<NotificationManagerCompat>()

  private fun withNotifications(block: () -> Unit) {
    mockStatic(NotificationManagerCompat::class.java).use { managers ->
      managers
          .`when`<NotificationManagerCompat> { NotificationManagerCompat.from(context) }
          .thenReturn(notifications)
      block()
    }
  }

  private fun verifyReplacements(count: Int = 1): List<OneTimeWorkRequest> {
    val requests = argumentCaptor<OneTimeWorkRequest>()
    verify(work, times(count))
        .enqueueUniqueWork(
            eq("key-expiry-notification"),
            eq(ExistingWorkPolicy.REPLACE),
            requests.capture(),
        )
    assertEquals(expiry, prefs.getString("current-expiry", null))
    assertEquals(requests.lastValue.id.toString(), prefs.getString("work-id", null))
    return requests.allValues
  }

  @Test
  fun aDismissedExpiryWarningIsNotScheduledAgain() = withNotifications {
    prefs.edit {
      putString("current-expiry", expiry)
      putString("warned-expiry", expiry)
    }
    KeyExpiryNotificationScheduler.schedule(context, expiry, null) { work }
    verifyNoInteractions(work, notifications)
  }

  @Test
  fun currentExpiryStillNeedsAWarningWhenOnlyAnOlderKeyWasWarned() = withNotifications {
    prefs.edit {
      putString("current-expiry", expiry)
      putString("warned-expiry", other)
    }
    KeyExpiryNotificationScheduler.schedule(context, expiry, null) { work }
    verifyReplacements()
    assertNull(prefs.getString("warned-expiry", null))
  }

  @Test
  fun changedExpiryReplacesWorkEvenIfItMatchesAPreviousWarning() = withNotifications {
    prefs.edit {
      putString("current-expiry", other)
      putString("warned-expiry", expiry)
    }
    KeyExpiryNotificationScheduler.schedule(context, expiry, null) { work }
    val id = verifyReplacements().single().id
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, other, id) {
      error("posted old warning")
    }
    assertNull(prefs.getString("warned-expiry", null))
    var posts = 0
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, id) { posts++ }
    assertEquals(1, posts)
    assertEquals(expiry, prefs.getString("warned-expiry", null))
  }

  @Test
  fun changingNoticeForTheSameKeyOnlyLetsTheReplacementPostOnce() = withNotifications {
    KeyExpiryNotificationScheduler.schedule(context, expiry, "24h") { work }
    KeyExpiryNotificationScheduler.schedule(context, expiry, "15m") { work }
    val (old, replacement) = verifyReplacements(2)
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, old.id) {
      error("posted early")
    }
    assertNull(prefs.getString("warned-expiry", null))

    var posts = 0
    repeat(2) {
      KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, replacement.id) { posts++ }
    }
    assertEquals(1, posts)
    assertEquals(expiry, prefs.getString("warned-expiry", null))
  }

  @Test
  fun aFailedPostDoesNotConsumeTheWarning() = withNotifications {
    KeyExpiryNotificationScheduler.schedule(context, expiry, null) { work }
    val id = verifyReplacements().single().id
    assertThrows(SecurityException::class.java) {
      KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, id) {
        throw SecurityException()
      }
    }
    assertNull(prefs.getString("warned-expiry", null))
    var posts = 0
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, id) { posts++ }
    assertEquals(1, posts)
  }

  @Test
  fun aWorkerThatMissedTheDeadlineCannotPost() {
    val expired = Instant.now().minusSeconds(1).toString()
    prefs.edit { putString("current-expiry", expired) }
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, expired, UUID.randomUUID()) {
      error("posted expired warning")
    }
    assertNull(prefs.getString("warned-expiry", null))
  }

  @Test
  fun workFromBeforeUpgradeCanStillPostOnce() {
    prefs.edit { putString("current-expiry", expiry) }
    val id = UUID.randomUUID()
    var posts = 0
    repeat(2) { KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, id) { posts++ } }
    assertEquals(1, posts)
    assertEquals(expiry, prefs.getString("warned-expiry", null))
  }

  @Test
  fun aLateWorkerCannotRestoreACancelledWarning() = withNotifications {
    val id = UUID.randomUUID()
    prefs.edit {
      putString("current-expiry", expiry)
      putString("work-id", id.toString())
      putString("warned-expiry", expiry)
    }

    KeyExpiryNotificationScheduler.cancel(context) { work }
    verify(notifications).cancel(App.KEY_EXPIRY_NOTIFICATION_ID)
    verify(work).cancelUniqueWork("key-expiry-notification")
    assertNull(prefs.getString("current-expiry", null))
    assertNull(prefs.getString("work-id", null))
    KeyExpiryNotificationScheduler.notifyIfCurrent(context, expiry, id) {
      error("posted after cancel")
    }
    assertNull(prefs.getString("warned-expiry", null))
  }
}
