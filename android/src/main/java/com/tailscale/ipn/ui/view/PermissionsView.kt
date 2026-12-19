// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.model.Permissions
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.friendlyDirName
import com.tailscale.ipn.ui.viewModel.PermissionsViewModel

@Composable
fun PermissionsView(
    backToSettings: () -> Unit,
    navToTaildropDirView: () -> Unit,
    navToNotificationsView: () -> Unit,
    permissionsViewModel: PermissionsViewModel = viewModel(),
) {
  val permissions = Permissions.withGrantedStatus
  val context = LocalContext.current
  val launchFailure = rememberLaunchFailure()
  // Storage is granted from the app's system settings page, not the notifications screen.
  val openAppSettings = {
    runCatching {
      context.startActivity(
          Intent(
              Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
              Uri.fromParts("package", context.packageName, null),
          ),
      )
    }
        .onFailure { launchFailure() }
    Unit
  }

  SettingsPage(R.string.permissions, backToSettings, isTv = AndroidTVUtil.isAndroidTV()) {
    // Only two or three rows. Avoid composing them during layout while
    // the navigation transition is starting.
    Column(Modifier.verticalScroll(rememberScrollState())) {
      SettingsGroup(spaced = true) {
        permissions.forEachIndexed { index, (permission, granted) ->
          if (index > 0) Lists.ItemDivider()
          val storage = permission.name == Manifest.permission.WRITE_EXTERNAL_STORAGE
          ListItem(
              modifier =
                  Modifier.clickable(
                      onClick = if (storage) openAppSettings else navToNotificationsView,
                  ),
              leadingContent = {
                Icon(
                    painterResource(
                        if (storage) R.drawable.baseline_folder_open_24
                        else R.drawable.baseline_notifications_none_24,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                    contentDescription =
                        stringResource(if (granted) R.string.ok else R.string.warning),
                )
              },
              headlineContent = {
                Text(stringResource(permission.title), style = MaterialTheme.typography.titleMedium)
              },
              supportingContent = {
                if (granted) Text(stringResource(R.string.on))
                else Text(stringResource(R.string.off))
              },
          )
        }

        if (permissions.isNotEmpty()) Lists.ItemDivider()
        ListItem(
            modifier = Modifier.clickable { navToTaildropDirView() },
            leadingContent = {
              Icon(
                  painterResource(R.drawable.baseline_drive_folder_upload_24),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(24.dp),
                  contentDescription = stringResource(R.string.taildrop_dir),
              )
            },
            headlineContent = {
              Text(
                  stringResource(R.string.taildrop_dir_access),
                  style = MaterialTheme.typography.titleMedium,
              )
            },
            supportingContent = {
              val displayPath =
                  permissionsViewModel.currentDir.collectAsStateWithLifecycle().value?.let {
                    friendlyDirName(it)
                  } ?: stringResource(R.string.wm_no_dir)

              Text(displayPath)
            },
        )
      }
    }
  }
}
