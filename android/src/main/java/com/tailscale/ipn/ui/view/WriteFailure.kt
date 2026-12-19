// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.ui.view

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.tailscale.ipn.R

@Composable internal fun rememberWriteFailure(): () -> Unit = toast(R.string.wm_write_error)

/** For startActivity failures, where nothing was written and the network is not involved. */
@Composable internal fun rememberLaunchFailure(): () -> Unit = toast(R.string.wm_launch_error)

@Composable
private fun toast(@StringRes message: Int): () -> Unit {
  val context = LocalContext.current.applicationContext
  return { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
}
