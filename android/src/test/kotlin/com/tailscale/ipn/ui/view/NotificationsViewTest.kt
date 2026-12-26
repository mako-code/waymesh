// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.tailscale.ipn.UninitializedApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.withSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NotificationsViewTest {
  @Test
  fun unavailableOrRestrictedAppPageReportsFailureWithoutRetryingTheSameIntent() {
    for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
      val context = mock<Context> { on { packageName } doReturn "app" }
      doThrow(failure).whenever(context).startActivity(any())
      mockConstruction(Intent::class.java, withSettings().defaultAnswer(RETURNS_SELF)).use { intents
        ->
        assertFalse(context.openNotificationSettings())
        val intent = intents.constructed().single()
        verify(intent).putExtra(Settings.EXTRA_APP_PACKAGE, "app")
        verify(context).startActivity(intent)
      }
    }
  }

  @Test
  fun restrictedChannelPageFallsBackToTheAppPage() {
    val context = mock<Context> { on { packageName } doReturn "app" }
    doThrow(SecurityException()).doNothing().whenever(context).startActivity(any())
    val targets = mutableListOf<Any?>()
    mockConstruction(Intent::class.java, withSettings().defaultAnswer(RETURNS_SELF)) { _, creation
          ->
          targets.add(creation.arguments().single())
        }
        .use { intents ->
          assertTrue(
              context.openNotificationSettings(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS),
          )
          assertEquals(
              listOf(
                  Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                  Settings.ACTION_APP_NOTIFICATION_SETTINGS,
              ),
              targets,
          )
          val launched = argumentCaptor<Intent>()
          verify(context, times(2)).startActivity(launched.capture())
          assertEquals(
              "Launch the channel intent first and the app intent on retry",
              intents.constructed(),
              launched.allValues,
          )
          verify(launched.firstValue)
              .putExtra(Settings.EXTRA_CHANNEL_ID, UninitializedApp.LIVE_CHANNEL_ID)
          verify(launched.secondValue).putExtra(Settings.EXTRA_APP_PACKAGE, "app")
        }
  }
}
