// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import androidx.core.content.edit
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.util.TSLog

/** Exported controls are an explicit, device-wide integration. Local controls never opt in. */
internal object ExternalAutomation {
  private const val TAG = "ExternalAutomation"
  private const val KEY = "allowExternalApps"

  private fun prefs(context: Context) =
      context.getSharedPreferences("waymesh.automation", Context.MODE_PRIVATE)

  fun setAllowed(context: Context, enabled: Boolean) {
    prefs(context).edit { putBoolean(KEY, enabled) }
  }

  @JvmStatic
  fun allowed(context: Context): Boolean =
      prefs(context).getBoolean(KEY, false) && !MDMSettings.isMDMConfigured

  /** Gates a request from another app and logs a rejection, which the caller never sees. */
  @JvmStatic
  fun admit(context: Context): Boolean {
    if (allowed(context)) return true
    TSLog.w(TAG, "Ignored a request from another app: external automation is off or managed")
    return false
  }
}

// Separate non-exported entry points. Never trust a caller-supplied "internal" Intent extra.
class LocalAutomationActivity : AutomationActivity()

class NotificationActionReceiver : IPNReceiver()
