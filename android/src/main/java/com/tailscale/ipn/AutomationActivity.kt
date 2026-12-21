// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.app.Activity
import android.os.Bundle
import com.tailscale.ipn.util.TSLog

/**
 * AutomationActivity is a transparent, no-UI trampoline that connects or disconnects the VPN and
 * finishes immediately. This exported class is the entry point for other apps, such as Samsung
 * Modes and Routines or Tasker, and acts only after the user opts in to external automation. The
 * launcher shortcuts and the widget use the non-exported [LocalAutomationActivity], which skips
 * that gate.
 *
 * It is an activity rather than an extension of [IPNReceiver]'s broadcasts because starting an
 * activity reliably wakes an app that the OS has force-stopped or put into deep sleep, e.g. under
 * Samsung battery management. The brief foreground also lets connect start the VPN service without
 * hitting the Android 12+ restriction on starting a foreground service from the background, which
 * the broadcast path can trip when the app has been idle.
 */
open class AutomationActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    if (this !is LocalAutomationActivity && !ExternalAutomation.admit(this)) {
      finish()
      return
    }

    when (intent?.action) {
      IPNReceiver.INTENT_CONNECT_VPN -> connectOrOpenApp()
      IPNReceiver.INTENT_DISCONNECT_VPN ->
          if (!com.tailscale.ipn.mdm.MDMSettings.forceEnabled.flow.value.value)
              UninitializedApp.get().stopVPN()
      else -> TSLog.w(TAG, "unknown action: ${intent?.action}")
    }

    // Never show any UI: finish before this activity becomes visible.
    finish()
  }

  companion object {
    private const val TAG = "AutomationActivity"
  }
}
