// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.util

import android.content.SharedPreferences
import androidx.core.content.edit
import com.tailscale.ipn.App
import com.tailscale.ipn.UninitializedApp
import kotlinx.serialization.json.Json

// Persists the inline-share inbox so pending shares survive process death.
//
// UninitializedApp.get() rather than App.get(): loaded from Notifier's field initializer,
// which runs inside App's initOnce() before isInitialized is set. App.get() would re-enter
// initOnce() and start Libtailscale a second time.
object InlineShareInboxStore {
  private const val PREF_KEY_INBOX = "inline_share_inbox"
  private val json = Json { ignoreUnknownKeys = true }

  private fun encryptedPrefs() = (UninitializedApp.get() as App).getEncryptedPrefs()

  // apply(), not commit(): the saved file is the durable record, this is just UI state.
  fun save(inbox: List<PendingInlineShare>) {
    val encoded = json.encodeToString(inbox)
    runCatching {
      val prefs = encryptedPrefs()
      synchronized(prefs) { prefs.edit { putString(PREF_KEY_INBOX, encoded) } }
    }
        .onFailure { TSLog.w("InlineShareInboxStore", "save failed: $it") }
  }

  fun load(prefs: SharedPreferences = encryptedPrefs()): List<PendingInlineShare> {
    val raw = prefs.getString(PREF_KEY_INBOX, null) ?: return emptyList()
    return try {
      json.decodeFromString(raw)
    } catch (e: Exception) {
      TSLog.w("InlineShareInboxStore", "load: invalid inbox in prefs; clearing")
      synchronized(prefs) { prefs.edit { remove(PREF_KEY_INBOX) } }
      emptyList()
    }
  }
}
