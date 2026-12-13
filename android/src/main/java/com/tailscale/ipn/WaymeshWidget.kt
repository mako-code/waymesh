// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.tailscale.ipn.mdm.MDMSettings

class WaymeshWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    update(context, manager, ids)
  }

  companion object {
    fun refresh(context: Context) {
      // A launcher or binder failure must never interrupt a VPN command.
      try {
        refreshWidgets(context)
      } catch (_: RuntimeException) {
        return
      }
    }

    private fun refreshWidgets(context: Context) {
      val manager = AppWidgetManager.getInstance(context) ?: return
      update(
          context,
          manager,
          manager.getAppWidgetIds(ComponentName(context, WaymeshWidget::class.java)),
      )
    }

    private fun update(context: Context, manager: AppWidgetManager, ids: IntArray) {
      if (ids.isEmpty()) return
      val on = UninitializedApp.get().hasActiveVpn()
      val remote = RemoteViews(context.packageName, R.layout.waymesh_widget)
      val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      val locked = on && MDMSettings.forceEnabled.flow.value.value
      val toggle =
          if (locked) open
          else
              Intent(context, LocalAutomationActivity::class.java)
                  .setAction(
                      if (on) IPNReceiver.INTENT_DISCONNECT_VPN else IPNReceiver.INTENT_CONNECT_VPN,
                  )
      fun action(intent: Intent) =
          PendingIntent.getActivity(
              context,
              12,
              intent,
              PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
          )
      remote.setTextViewText(
          R.id.widget_status,
          context.getString(
              when {
                on -> R.string.connected
                Everyday.paused() -> R.string.tools_paused
                else -> R.string.not_connected
              },
          ),
      )
      remote.setTextViewText(
          R.id.widget_toggle,
          context.getString(
              when {
                locked -> R.string.tools_open
                on -> R.string.tools_disconnect
                else -> R.string.connect
              },
          ),
      )
      remote.setOnClickPendingIntent(R.id.widget_root, action(open))
      remote.setOnClickPendingIntent(R.id.widget_toggle, action(toggle))
      manager.updateAppWidget(ids, remote)
    }
  }
}
