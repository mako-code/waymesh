// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.dataSource.HealthDataSource
import com.tailscale.ipn.ui.model.Health
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.success
import com.tailscale.ipn.ui.util.AndroidTVUtil.isAndroidTV
import com.tailscale.ipn.ui.util.AppVersion
import com.tailscale.ipn.ui.util.copyText
import com.tailscale.ipn.ui.viewModel.HealthViewModel
import com.tailscale.ipn.ui.viewModel.HealthViewModelFactory

@Composable
fun HealthView(
    vm: com.tailscale.ipn.ui.viewModel.MainViewModel,
    home: () -> Unit,
    exits: () -> Unit,
    backToSettings: () -> Unit,
    dataSource: HealthDataSource,
) {
  val factory = remember(dataSource) { HealthViewModelFactory(dataSource) }
  val healthViewModel: HealthViewModel = viewModel(factory = factory)
  val warnings by healthViewModel.warnings.collectAsStateWithLifecycle()

  val vpn by
      com.tailscale.ipn.App.get().getAppScopedViewModel().vpnActive.collectAsStateWithLifecycle()
  HealthScreen(
      connected = vpn,
      recovery = { ConnectionCheck(vm, warnings.isNotEmpty(), home, exits) },
      warnings = warnings,
      backToSettings = backToSettings,
      isTv = isAndroidTV(),
  )
}

@Composable
private fun HealthScreen(
    recovery: (@Composable () -> Unit)? = null,
    warnings: List<Health.UnhealthyState>,
    connected: Boolean = true,
    backToSettings: () -> Unit,
    isTv: Boolean,
) {
  SettingsPage(R.string.wm_health, backToSettings, isTv = isTv) {
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
      if (!isTv) item { com.tailscale.ipn.ui.components.NetworkHero(R.drawable.wm_pulse) }
      if (!isTv && recovery != null) item("recovery") { recovery() }
      if (warnings.isEmpty() && (isTv || recovery == null)) {
        item("allGood") {
          Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(16.dp, alignment = Alignment.Top),
              modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
          ) {
            Icon(
                painter =
                    painterResource(
                        id = if (connected) R.drawable.check_circle else R.drawable.xmark_circle,
                    ),
                modifier = Modifier.size(48.dp),
                contentDescription = null,
                tint =
                    if (connected) MaterialTheme.colorScheme.success
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement =
                    Arrangement.spacedBy(2.dp, alignment = Alignment.CenterVertically),
                modifier = Modifier.fillMaxWidth(),
            ) {
              Text(
                  text =
                      stringResource(
                          if (connected) R.string.no_issues_found else R.string.not_connected,
                      ),
                  fontSize = MaterialTheme.typography.titleMedium.fontSize,
                  fontWeight = MaterialTheme.typography.titleMedium.fontWeight,
              )
              Text(
                  text =
                      stringResource(
                          if (connected) R.string.tailscale_is_operating_normally
                          else R.string.connect_to_vpn,
                      ),
                  color = MaterialTheme.colorScheme.secondary,
              )
            }
          }
        }
      } else {
        items(warnings) { warning ->
          SettingsGroup(spaced = true) {
            HealthWarningView(
                warning = warning,
                isTv = isTv,
            )
          }
        }
      }
      if (!isTv) item("summary") { SummaryButton(connected, warnings.size) }
    }
  }
}

// Compose a fixed set of fields on demand. No raw Health.State, account,
// network identifiers or arbitrary warning strings enter the report.
@Composable
private fun SummaryButton(connected: Boolean, warningCount: Int) {
  val context = LocalContext.current
  val resources = LocalResources.current
  var snapshot by remember { mutableStateOf<String?>(null) }
  OutlinedButton(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
      onClick = {
        val prefs = Notifier.prefs.value
        fun flag(value: Boolean?) =
            resources.getString(
                when (value) {
                  true -> R.string.on
                  false -> R.string.off
                  null -> R.string.wm_summary_unknown
                },
            )
        snapshot = buildString {
          appendLine("Waymesh ${AppVersion.Short()} · Android API ${Build.VERSION.SDK_INT}")
          fun entry(id: Int, value: String) {
            append("\n").append(resources.getString(id)).append(" · ").append(value)
          }
          val engine =
              when (Notifier.state.value) {
                Ipn.State.NeedsLogin -> R.string.please_login
                Ipn.State.NeedsMachineAuth -> R.string.machine_auth_required
                Ipn.State.Running -> R.string.connected
                Ipn.State.Starting -> R.string.starting
                Ipn.State.Stopping -> R.string.wm_disconnecting
                Ipn.State.Stopped -> R.string.stopped
                Ipn.State.InUseOtherUser -> R.string.wm_in_use
                Ipn.State.NoState -> R.string.wm_summary_unknown
              }
          entry(R.string.wm_summary_engine, resources.getString(engine))
          entry(R.string.vpn_status, flag(connected))
          entry(R.string.wm_summary_dns, flag(prefs?.CorpDNS))
          entry(R.string.wm_summary_exit, flag(prefs?.let { !it.activeExitNodeID.isNullOrBlank() }))
          entry(
              R.string.wm_summary_battery,
              flag(context.getSystemService(PowerManager::class.java)?.isPowerSaveMode),
          )
          entry(R.string.wm_summary_warnings, warningCount.toString())
        }
      },
  ) {
    Text(stringResource(R.string.wm_review_summary))
  }
  snapshot?.let { report ->
    AlertDialog(
        onDismissRequest = { snapshot = null },
        title = { Text(stringResource(R.string.wm_summary_title)) },
        text = {
          Column(
              Modifier.verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            Text(report)
            Text(
                stringResource(R.string.wm_summary_private),
                style = MaterialTheme.typography.bodySmall,
            )
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                context.copyText(report)
                snapshot = null
              },
          ) {
            Text(stringResource(R.string.copy))
          }
        },
        dismissButton = {
          TextButton(onClick = { snapshot = null }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

@Composable
private fun HealthWarningView(
    warning: Health.UnhealthyState,
    isTv: Boolean,
) {
  // The engine offers its own version here, but the fix can only arrive with a Waymesh release.
  val shown =
      if (warning.WarnableCode == "security-update-available")
          warning.copy(
              Title = stringResource(R.string.update_engine_security),
              Text = stringResource(R.string.update_engine_security_detail),
          )
      else warning
  val context = LocalContext.current
  var menuExpanded by remember { mutableStateOf(false) }

  // Android TV has no clipboard, but the list only scrolls to rows that take focus.
  val itemModifier =
      if (isTv) {
        Modifier.focusable()
      } else {
        Modifier.combinedClickable(
            onClick = { menuExpanded = true },
            onLongClick = { menuExpanded = true },
        )
      }

  Box(modifier = Modifier.fillMaxWidth()) {
    ListItem(
        modifier = itemModifier,
        colors = shown.Severity.listItemColors(),
        headlineContent = {
          if (shown.Title.isNotEmpty()) {
            Text(
                shown.Title,
                style = MaterialTheme.typography.titleMedium,
            )
          }
        },
        supportingContent = { Text(shown.Text, style = MaterialTheme.typography.bodyMedium) },
    )

    // Copy for now; KB-page links to follow.
    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
      DropdownMenuItem(
          leadingIcon = {
            Icon(painter = painterResource(R.drawable.clipboard), contentDescription = null)
          },
          text = { Text(text = stringResource(R.string.copy)) },
          onClick = {
            context.copyText(shown.clipboardText)
            menuExpanded = false
          },
      )
    }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun HealthPreviewEmpty() {
  AppTheme {
    HealthScreen(
        warnings = emptyList(),
        backToSettings = {},
        isTv = false,
    )
  }
}

@Preview(showSystemUi = true)
@Composable
private fun HealthPreview() {
  AppTheme {
    HealthScreen(
        warnings =
            listOf(
                Health.UnhealthyState(
                    WarnableCode = "123",
                    Severity = Health.Severity.high,
                    Title = "This is a warning",
                    Text = "This is the text of the warning",
                    BrokenSince = null,
                    Args = null,
                    ImpactsConnectivity = false,
                    DependsOn = null,
                ),
                Health.UnhealthyState(
                    WarnableCode = "123",
                    Severity = Health.Severity.medium,
                    Title = "This is a warning",
                    Text = "This is the text of the warning",
                    BrokenSince = null,
                    Args = null,
                    ImpactsConnectivity = false,
                    DependsOn = null,
                ),
                Health.UnhealthyState(
                    WarnableCode = "123",
                    Severity = Health.Severity.low,
                    Title = "This is a warning",
                    Text = "This is the text of the warning",
                    BrokenSince = null,
                    Args = null,
                    ImpactsConnectivity = false,
                    DependsOn = null,
                ),
            ),
        backToSettings = {},
        isTv = false,
    )
  }
}
