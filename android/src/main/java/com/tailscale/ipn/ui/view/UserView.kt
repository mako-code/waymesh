// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.CheckedIndicator
import com.tailscale.ipn.ui.components.SimpleActivityIndicator
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.theme.minTextSize
import com.tailscale.ipn.ui.theme.short
import com.tailscale.ipn.ui.util.AutoResizingText

// Used to decorate UserViews.
// NONE indicates no decoration
// CURRENT indicates the user is the current user and will be "checked"
// SWITCHING indicates the user is being switched to and will be "loading"
// NAV will show a chevron
enum class UserActionState {
  CURRENT,
  SWITCHING,
  NAV,
  NONE,
}

// One login can belong to several tailnets or servers, so name everything its row shows.
internal fun accountName(profile: IpnLocal.LoginProfile): String =
    listOfNotNull(
            profile.UserProfile.LoginName,
            profile.NetworkProfile?.tailnetNameForDisplay(),
            profile.customControlServerHostname(),
        )
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
        .joinToString(" · ")
        .ifEmpty { profile.Name }

@Composable
fun UserView(
    profile: IpnLocal.LoginProfile?,
    isTv: Boolean,
    onClick: (() -> Unit)? = null,
    colors: ListItemColors = ListItemDefaults.colors(),
    actionState: UserActionState = UserActionState.NONE,
    onRemove: (() -> Unit)? = null,
) {
  // The remove button sits beside the clickable row. Inside it, a TV remote could not focus it.
  Row(
      modifier = Modifier.background(colors.containerColor),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    var modifier: Modifier = Modifier.weight(1f)
    onClick?.let { modifier = modifier.clickable { it() } }
    if (actionState == UserActionState.CURRENT) {
      modifier = modifier.semantics { selected = true }
    }
    profile?.let {
      ListItem(
          modifier = modifier,
          colors = colors,
          leadingContent = { Avatar(profile = profile, isTv = isTv, size = 36) },
          headlineContent = {
            AutoResizingText(
                text = profile.UserProfile.LoginName,
                style = MaterialTheme.typography.titleMedium.short,
                minFontSize = MaterialTheme.typography.minTextSize,
                overflow = TextOverflow.Ellipsis,
            )
          },
          supportingContent = {
            Column {
              val tailnet = profile.NetworkProfile?.tailnetNameForDisplay()
              if (
                  !tailnet.isNullOrBlank() &&
                      !tailnet.equals(profile.UserProfile.LoginName, ignoreCase = true)
              )
                  AutoResizingText(
                      text = tailnet,
                      style = MaterialTheme.typography.bodyMedium.short,
                      minFontSize = MaterialTheme.typography.minTextSize,
                      overflow = TextOverflow.Ellipsis,
                  )

              profile.customControlServerHostname()?.let {
                AutoResizingText(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium.short,
                    minFontSize = MaterialTheme.typography.minTextSize,
                    overflow = TextOverflow.Ellipsis,
                )
              }
            }
          },
          trailingContent = {
            when (actionState) {
              UserActionState.CURRENT -> CheckedIndicator()
              UserActionState.SWITCHING -> SimpleActivityIndicator(size = 26)
              UserActionState.NAV ->
                  Icon(
                      Icons.AutoMirrored.Filled.KeyboardArrowRight,
                      null,
                      Modifier.offset(x = 6.dp),
                  )
              UserActionState.NONE -> {}
            }
          },
      )
      if (onRemove != null && actionState == UserActionState.NONE)
          IconButton(
              onClick = onRemove,
              modifier = Modifier.padding(end = 4.dp),
              colors =
                  IconButtonDefaults.iconButtonColors(
                      contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                  ),
          ) {
            Icon(
                Icons.Outlined.Delete,
                contentDescription =
                    stringResource(R.string.remove_account_named, accountName(profile)),
                modifier = Modifier.size(24.dp),
            )
          }
    }
        ?: run {
          ListItem(
              modifier = modifier,
              colors = colors,
              headlineContent = {
                Text(
                    text = stringResource(id = R.string.accounts),
                    style = MaterialTheme.typography.titleMedium,
                )
              },
          )
        }
  }
}
