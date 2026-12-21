// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.theme.exitNodeToggleButton
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.friendlyDirName
import com.tailscale.ipn.ui.viewModel.PermissionsViewModel
import com.tailscale.ipn.util.ShareFileHelper

// Some TV builds have no folder picker.
internal fun ActivityResultLauncher<Uri?>.pickTaildropDir(onUnavailable: () -> Unit) {
  try {
    launch(null)
  } catch (_: ActivityNotFoundException) {
    ShareFileHelper.cancelDirectoryPicker()
    onUnavailable()
  }
}

@Composable
fun TaildropDirView(
    onBack: () -> Unit,
    openDirectoryLauncher: ActivityResultLauncher<Uri?>,
    permissionsViewModel: PermissionsViewModel,
) {
  val launchFailed = rememberLaunchFailure()
  Scaffold(
      topBar = {
        Header(
            titleRes = R.string.taildrop_dir_access,
            onBack = onBack,
            isTv = AndroidTVUtil.isAndroidTV(),
        )
      },
  ) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item {
        SettingsGroup(spaced = true) {
          ListItem(
              headlineContent = {
                Text(
                    stringResource(R.string.taildrop_dir_access),
                    style = MaterialTheme.typography.titleMedium,
                )
              },
              supportingContent = {
                Text(
                    text = stringResource(R.string.permission_taildrop_dir),
                    style = MaterialTheme.typography.bodyMedium,
                )
              },
          )
        }
      }

      item("divider0") { Lists.SectionDivider() }

      item {
        val currentDir by permissionsViewModel.currentDir.collectAsStateWithLifecycle()
        val displayPath =
            currentDir?.let { friendlyDirName(it) } ?: stringResource(R.string.wm_no_dir)

        SettingsGroup(spaced = true) {
          ListItem(
              headlineContent = {
                Text(
                    text = stringResource(R.string.dir_access),
                    style = MaterialTheme.typography.titleMedium,
                )
              },
              supportingContent = {
                Column(modifier = Modifier.fillMaxWidth()) {
                  Text(text = displayPath, style = MaterialTheme.typography.bodyMedium)
                  Button(
                      colors = MaterialTheme.colorScheme.exitNodeToggleButton,
                      onClick = { openDirectoryLauncher.pickTaildropDir(launchFailed) },
                      modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                  ) {
                    Text(
                        stringResource(
                            if (currentDir == null) R.string.wm_pick_dir else R.string.pick_dir,
                        ),
                    )
                  }
                }
              },
          )
        }
      }
    }
  }
}
