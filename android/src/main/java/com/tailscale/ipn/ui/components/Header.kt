// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.ui.theme.topAppBar
import com.tailscale.ipn.util.TSLog

val TAG = "SharedViews"

// Header view for all secondary screens
// @see TopAppBar actions for additional actions (usually a row of icons)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Header(
    @StringRes titleRes: Int = 0,
    title: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    onBack: (() -> Unit)? = null,
    isTv: Boolean,
) {
  val focusRequester = remember { FocusRequester() }

  if (!isTv) {
    PhoneHeader(titleRes, title, actions, onBack, focusRequester)
    return
  }

  LaunchedEffect(focusRequester) {
    try {
      focusRequester.requestFocus()
    } catch (e: Exception) {
      TSLog.d(TAG, "Focus request failed")
    }
  }

  TopAppBar(
      title = {
        title?.let { title() }
            ?: Text(
                stringResource(titleRes),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
      },
      colors = MaterialTheme.colorScheme.topAppBar,
      actions = actions,
      navigationIcon = {
        onBack?.let {
          BackArrow(
              action = it,
              focusRequester = focusRequester,
              isTv = true,
          )
        }
      },
  )
}

// Every phone page uses this row, so the title keeps its place between pages.
@Composable
private fun PhoneHeader(
    @StringRes titleRes: Int,
    title: (@Composable () -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    onBack: (() -> Unit)?,
    focusRequester: FocusRequester,
) {
  val colors = MaterialTheme.colorScheme
  val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
    Row(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainer)
            .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .heightIn(min = 64.dp)
            .padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      onBack?.let { BackArrow(it, focusRequester, isTv = false) }
      Box(
          Modifier.weight(1f).padding(start = 12.dp).semantics(mergeDescendants = true) {
            heading()
          },
      ) {
        ProvideTextStyle(MaterialTheme.typography.titleLarge) {
          if (title != null) title()
          else Text(stringResource(titleRes), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
      }
      actions()
    }
  }
}
