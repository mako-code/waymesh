// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

class KeyExpiryNotificationTest {
  @Test
  fun aDismissedExpiryWarningIsNotScheduledAgain() {
    val expiry = Instant.now().plusSeconds(3600).toString()
    val prefs = mock<SharedPreferences> { on { getString(any(), anyOrNull()) } doReturn expiry }
    val context = mock<Context> { on { getSharedPreferences(any(), any()) } doReturn prefs }
    KeyExpiryNotificationScheduler.schedule(context, expiry, null)
    verify(prefs, never()).edit()
  }
}
