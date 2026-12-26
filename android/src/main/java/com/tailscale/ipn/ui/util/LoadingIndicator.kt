// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.ui.components.WaymeshProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

object LoadingIndicator {
  private val pending = MutableStateFlow(0)

  fun tryStart(): Boolean = pending.compareAndSet(0, 1)

  fun start() {
    pending.update { it + 1 }
  }

  fun stop() {
    pending.update { (it - 1).coerceAtLeast(0) }
  }

  internal val isBusy
    get() = pending.value > 0

  @Composable
  fun Wrap(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
      content()
      val count by pending.collectAsStateWithLifecycle()
      if (count > 0) {
        Box(Modifier.clickable {}.matchParentSize())

        val showSpinner: State<Boolean> =
            produceState(initialValue = false) {
              delay(300)
              value = true
            }

        if (showSpinner.value) {
          WaymeshProgress(Modifier.size(72.dp))
        }
      }
    }
  }
}
