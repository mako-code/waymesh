// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds

// A fixed header and one scrolling body need no subcomposition at measure time.
// Keep the body slot at its final size during both navigation and predictive Back.
@Composable
internal fun SettingsPage(
    @StringRes title: Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
    tvTitle: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
  val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    Header(
        title,
        title = tvTitle.takeIf { isTv },
        actions = actions,
        onBack = onBack,
        isTv = isTv,
    )
    Box(
        Modifier.weight(1f)
            .fillMaxWidth()
            .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .clipToBounds(),
    ) {
      content()
    }
  }
}
