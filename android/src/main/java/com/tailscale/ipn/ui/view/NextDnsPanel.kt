// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.NetworkChangeCallback
import com.tailscale.ipn.NextDns
import com.tailscale.ipn.NextDnsStatus
import com.tailscale.ipn.R
import com.tailscale.ipn.nextDnsProfileId
import com.tailscale.ipn.nextDnsStatus
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.util.Lists

@Composable
internal fun NextDnsPanel(
    running: Boolean,
    tailscaleDns: Boolean,
    tailnetServers: Boolean,
    editing: Boolean,
    onEditingChange: (Boolean) -> Unit,
) {
  val context = LocalContext.current
  val profile by NextDns.profile.collectAsStateWithLifecycle()
  val privateDns by NetworkChangeCallback.namedPrivateDns.collectAsStateWithLifecycle()
  val prefs by Notifier.prefs.collectAsStateWithLifecycle()
  val status =
      nextDnsStatus(
          profile = profile,
          running = running,
          privateDns = privateDns,
          tailscaleDns = tailscaleDns,
          exitNode = prefs?.activeExitNodeID != null,
          tailnetServers = tailnetServers,
      )
  SettingsGroup {
    ListItem(
        headlineContent = {
          Text(
              stringResource(R.string.nextdns_title),
              style = MaterialTheme.typography.titleMedium,
          )
        },
        supportingContent = { Text(stringResource(status.detail)) },
    )
    if (status == NextDnsStatus.PRIVATE_DNS) {
      val launchFailed = rememberLaunchFailure()
      Lists.ItemDivider()
      WaymeshLink(
          R.drawable.globe,
          R.string.nextdns_network_settings,
          {
            runCatching { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                .onFailure { launchFailed() }
          },
      )
    }
    Lists.ItemDivider()
    WaymeshLink(
        R.drawable.wm_shield,
        if (profile == null) R.string.nextdns_add else R.string.nextdns_change,
        { onEditingChange(true) },
        profile,
    )
  }
  if (editing) {
    var text by rememberSaveable { mutableStateOf(profile.orEmpty()) }
    val id = nextDnsProfileId(text)
    AlertDialog(
        onDismissRequest = { onEditingChange(false) },
        title = { Text(stringResource(R.string.nextdns_title)) },
        text = {
          Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(128) },
                singleLine = true,
                isError = text.isNotBlank() && id == null,
                label = { Text(stringResource(R.string.nextdns_id)) },
                supportingText = {
                  Text(
                      stringResource(
                          if (text.isNotBlank() && id == null) R.string.nextdns_id_error
                          else R.string.nextdns_id_hint,
                      ),
                  )
                },
            )
            if (profile != null)
                TextButton(
                    onClick = {
                      NextDns.set(context, null)
                      onEditingChange(false)
                    },
                ) {
                  Text(stringResource(R.string.nextdns_remove))
                }
          }
        },
        confirmButton = {
          TextButton(
              enabled = id != null,
              onClick = {
                NextDns.set(context, id)
                onEditingChange(false)
              },
          ) {
            Text(stringResource(R.string.save))
          }
        },
        dismissButton = {
          TextButton(onClick = { onEditingChange(false) }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}
