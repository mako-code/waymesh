// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import com.tailscale.ipn.util.TSLog

/**
 * Keeps shared files readable until their transfers end. Files are opened one at a time, and
 * Android revokes the access a share grants once ShareActivity is gone. Passing the grant to a
 * service keeps it alive for any number of files, whereas opening them all early can run out of
 * descriptors and makes cloud providers fetch every file at once.
 *
 * Sending needs the tunnel, which keeps the app out of the background, so Android does not stop
 * this service: IPNService is in the foreground, or the system is bound to it for an always-on VPN.
 */
class TaildropSendService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    // Transfers do not survive the process, so a redelivered start has nothing left to do.
    if (holders == 0) stopSelf(startId)
    // Keeps this start, and the grant that belongs to it, until the service stops.
    return START_REDELIVER_INTENT
  }

  companion object {
    private const val TAG = "TaildropSendService"
    @Volatile private var holders = 0

    /** Call while the caller still has access. Invoke the result once when the files are done. */
    fun holdAccess(context: Context, uris: List<Uri>): () -> Unit {
      if (uris.isEmpty()) return {}
      val clip = ClipData.newRawUri("", uris.first())
      uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
      synchronized(this) {
        holders++
        try {
          val start = Intent(context, TaildropSendService::class.java)
          start.clipData = clip
          start.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          context.startService(start)
        } catch (e: Exception) {
          // The transfer still works for as long as the share screen stays open.
          TSLog.w(TAG, "Could not keep access to shared files: ${e.javaClass.simpleName}")
        }
      }
      return { release(context) }
    }

    @Synchronized
    private fun release(context: Context) {
      if (--holders == 0) context.stopService(Intent(context, TaildropSendService::class.java))
    }
  }
}
