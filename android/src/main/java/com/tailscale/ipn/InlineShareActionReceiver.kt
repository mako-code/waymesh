// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.notifier.TaildropNotifier
import com.tailscale.ipn.util.InlineShareConsumer
import com.tailscale.ipn.util.ReceivedFiles

// A notification tap must target an activity directly. Android can block
// attempts to launch a browser from a notification broadcast receiver.
class InlineShareActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    try {
      intent.getStringExtra(InlineShareActionReceiver.EXTRA_FILE)?.let { uri ->
        if (ReceivedFiles.open(this, ReceivedFiles.parse(uri))) ReceivedFiles.opened.tryEmit(uri)
        return
      }
      val id = intent.getStringExtra(InlineShareActionReceiver.EXTRA_ID) ?: return
      val share = Notifier.inlineShareInbox.value.find { it.id == id } ?: return
      if (InlineShareConsumer.consume(this, share)) {
        Notifier.removeInlineShare(id)
        TaildropNotifier.cancel(this, share)
      }
    } finally {
      // Theme.NoDisplay requires finishing before resume.
      finish()
    }
  }
}

class InlineShareActionReceiver : BroadcastReceiver() {
  companion object {
    const val ACTION_DISMISS = "app.waymesh.android.INLINE_SHARE_DISMISS"
    const val EXTRA_ID = "id"
    const val EXTRA_FILE = "file"
  }

  // Looking the share up by id makes this idempotent: whichever of tap or swipe lands
  // second finds no entry and does nothing.
  override fun onReceive(context: Context, intent: Intent) {
    val id = intent.getStringExtra(EXTRA_ID) ?: return
    val share = Notifier.inlineShareInbox.value.find { it.id == id } ?: return
    if (intent.action != ACTION_DISMISS) return
    InlineShareConsumer.dismiss(context, share)
    Notifier.removeInlineShare(id)
  }
}
