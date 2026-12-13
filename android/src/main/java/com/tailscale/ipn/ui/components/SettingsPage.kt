// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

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
  val colors = MaterialTheme.colorScheme
  val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  Column(modifier.fillMaxSize().background(colors.background)) {
    if (isTv) Header(title, title = tvTitle, onBack = onBack, actions = actions, isTv = true)
    else {
      Row(
          Modifier.fillMaxWidth()
              .background(colors.surfaceContainer)
              .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
              .heightIn(min = 64.dp)
              .padding(start = 4.dp, end = 16.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        BackArrow(onBack, remember { FocusRequester() }, isTv = false)
        Text(
            text = stringResource(title),
            modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { heading() },
            color = colors.onSurface,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
      }
    }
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
