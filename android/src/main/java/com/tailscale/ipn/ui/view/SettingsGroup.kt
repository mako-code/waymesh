// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.itemsWithDividers

// Keep the full-width TV focus treatment. Phone lists inset once, either here
// or on their scrolling container, and clip every child ripple to the panel.
@Composable
internal fun SettingsGroup(
    inset: Boolean = true,
    spaced: Boolean = false,
    content: @Composable () -> Unit,
) {
  if (AndroidTVUtil.isAndroidTV()) content()
  else
      Panel(
          Modifier.padding(
              horizontal = if (inset) 16.dp else 0.dp,
              vertical = if (spaced) 4.dp else 0.dp,
          ),
      ) {
        content()
      }
}

internal fun <T> LazyListScope.settingsItems(
    rows: List<T>,
    key: ((T) -> Any)? = null,
    inset: Boolean = true,
    content: @Composable LazyItemScope.(T) -> Unit,
) {
  if (AndroidTVUtil.isAndroidTV()) itemsWithDividers(rows, key, itemContent = content)
  else items(rows, key) { row -> SettingsGroup(inset = inset, spaced = true) { content(row) } }
}
