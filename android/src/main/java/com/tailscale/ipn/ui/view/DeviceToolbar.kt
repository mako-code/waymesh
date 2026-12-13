// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.viewModel.DeviceOrder

private val DeviceOrder.label: Int
  get() =
      when (this) {
        DeviceOrder.Default -> R.string.wm_order_default
        DeviceOrder.Name -> R.string.wm_order_name
        DeviceOrder.ReverseName -> R.string.wm_order_reverse
        DeviceOrder.OnlineFirst -> R.string.wm_order_online
      }

@Composable
internal fun DeviceToolbar(
    onlineCount: Int,
    query: String?,
    onQuery: (String?) -> Unit,
    order: DeviceOrder,
    onOrder: (DeviceOrder) -> Unit,
    onlineOnly: Boolean,
    onOnlineOnly: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
  val colors = MaterialTheme.colorScheme
  var expanded by remember { mutableStateOf(false) }
  val focus = LocalFocusManager.current
  val requester = remember { FocusRequester() }
  // Focus only on an explicit tap. A return from details, including a
  // cancelled Back gesture, must not open the keyboard.
  var requestFocus by remember { mutableStateOf(false) }
  Row(
      modifier.fillMaxWidth().heightIn(min = 72.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    if (query == null) {
      Text(
          stringResource(R.string.wm_devices),
          Modifier.padding(start = 5.dp),
          style = MaterialTheme.typography.titleMedium,
      )
      val detail =
          when {
            onlineOnly -> stringResource(R.string.wm_online_only)
            order != DeviceOrder.Default -> stringResource(order.label)
            else -> pluralStringResource(R.plurals.wm_online, onlineCount, onlineCount)
          }
      Text(
          detail,
          Modifier.padding(start = 8.dp).weight(1f),
          style = MaterialTheme.typography.bodySmall,
          color =
              if (onlineOnly || order != DeviceOrder.Default) colors.primary
              else colors.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      IconButton(
          onClick = {
            requestFocus = true
            onQuery("")
          },
      ) {
        Icon(Icons.Outlined.Search, stringResource(R.string.search))
      }
    } else {
      val lifecycle = LocalLifecycleOwner.current.lifecycle
      LaunchedEffect(requestFocus) {
        if (requestFocus)
            lifecycle.withResumed {
              requester.requestFocus()
              requestFocus = false
            }
      }
      OutlinedTextField(
          value = query,
          onValueChange = { onQuery(it) },
          modifier = Modifier.weight(1f).focusRequester(requester),
          shape = CircleShape,
          singleLine = true,
          placeholder = {
            Text(
                stringResource(R.string.smart_search),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
          },
          keyboardOptions =
              KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
          keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
          leadingIcon = {
            IconButton(
                onClick = {
                  focus.clearFocus()
                  onQuery(null)
                },
            ) {
              Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.wm_close_search))
            }
          },
          trailingIcon =
              if (query.isEmpty()) null
              else
                  ({
                    IconButton(
                        onClick = {
                          onQuery("")
                          requester.requestFocus()
                        },
                    ) {
                      Icon(Icons.Default.Clear, stringResource(R.string.clear_search))
                    }
                  }),
      )
    }
    Box {
      val customized = order != DeviceOrder.Default || onlineOnly
      IconButton(
          onClick = {
            if (query != null) focus.clearFocus()
            expanded = true
          },
          colors =
              IconButtonDefaults.iconButtonColors(
                  containerColor =
                      if (customized) colors.primaryContainer
                      else androidx.compose.ui.graphics.Color.Transparent,
                  contentColor =
                      if (customized) colors.onPrimaryContainer else colors.onSurfaceVariant,
              ),
      ) {
        Icon(
            painterResource(R.drawable.wm_filter),
            stringResource(R.string.wm_sort_filter),
            Modifier.size(21.dp),
        )
      }
      DropdownMenu(
          expanded = expanded,
          onDismissRequest = { expanded = false },
          shape = RoundedCornerShape(20.dp),
          containerColor = colors.surface,
          modifier = Modifier.widthIn(min = 222.dp),
      ) {
        Text(
            stringResource(R.string.wm_sort_by),
            Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
        for (choice in DeviceOrder.entries) {
          DropdownMenuItem(
              modifier = Modifier.semantics { selected = choice == order },
              text = { Text(stringResource(choice.label)) },
              trailingIcon = {
                if (order == choice) Icon(Icons.Default.Check, null, tint = colors.primary)
              },
              onClick = {
                expanded = false
                onOrder(choice)
              },
          )
        }
        HorizontalDivider(
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            color = colors.outlineVariant,
        )
        DropdownMenuItem(
            modifier =
                Modifier.semantics {
                  toggleableState = androidx.compose.ui.state.ToggleableState(onlineOnly)
                },
            text = { Text(stringResource(R.string.wm_online_only)) },
            trailingIcon = { Checkbox(checked = onlineOnly, onCheckedChange = null) },
            onClick = {
              expanded = false
              onOnlineOnly(!onlineOnly)
            },
        )
      }
    }
  }
}
