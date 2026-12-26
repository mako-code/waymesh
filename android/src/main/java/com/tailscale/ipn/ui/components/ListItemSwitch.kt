// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.tailscale.ipn.ui.theme.listItem

@Composable
fun ListItemSwitch(
    @StringRes titleRes: Int,
    subtitle: String? = null,
    isOn: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
) {
  ListItem(
      modifier =
          Modifier.toggleable(
              value = isOn,
              enabled = enabled,
              role = Role.Switch,
              onValueChange = onToggle,
          ),
      colors = MaterialTheme.colorScheme.listItem,
      headlineContent = {
        Text(stringResource(titleRes), style = MaterialTheme.typography.bodyMedium)
      },
      supportingContent = listItemSupportingContent(subtitle),
      trailingContent = { Switch(checked = isOn, onCheckedChange = null, enabled = enabled) },
  )
}
