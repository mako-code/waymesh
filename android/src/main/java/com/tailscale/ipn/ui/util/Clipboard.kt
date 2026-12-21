// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import com.tailscale.ipn.R

internal fun Context.copyText(text: String, label: String = "Waymesh") {
  val clipboard = getSystemService(ClipboardManager::class.java) ?: return
  clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
  // Android 13 and later show their own clipboard confirmation.
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
      Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
}
