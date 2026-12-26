// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.Manifest
import android.content.Intent
import android.net.TrafficStats
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.*
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.places.hasPlacePermissions
import com.tailscale.ipn.places.hasPreciseLocation
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.*
import java.util.Date
import kotlinx.coroutines.launch

@Composable
internal fun toolConfig(key: String): ToolsConfig? {
  val revision by Everyday.revision.collectAsStateWithLifecycle()
  return remember(key, revision) { Everyday.config(key) }
}

@Composable
internal fun Hint(text: String) {
  Text(
      text,
      Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun Option(label: Int, on: Boolean, change: (Boolean) -> Unit) {
  Row(
      Modifier.fillMaxWidth()
          .toggleable(value = on, role = Role.Switch, onValueChange = change)
          .padding(horizontal = 16.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    Switch(on, null)
  }
}

@Composable
internal fun PauseNotice() {
  val revision by Everyday.revision.collectAsStateWithLifecycle()
  val until = remember(revision) { Everyday.deadline() }
  if (until == 0L) return
  val reportFailure = rememberWriteFailure()
  var overdue by remember(until) { mutableStateOf(System.currentTimeMillis() >= until) }
  LaunchedEffect(until) {
    kotlinx.coroutines.delay((until - System.currentTimeMillis()).coerceAtLeast(0))
    overdue = true
  }
  Hint(
      if (overdue) stringResource(R.string.tools_overdue)
      else
          stringResource(
              R.string.tools_until,
              android.text.format.DateFormat.getTimeFormat(LocalContext.current)
                  .format(Date(until)),
          ),
  )
  TextButton(
      onClick = { if (!Everyday.stayDisconnected(App.get(), until)) reportFailure() },
      modifier = Modifier.padding(horizontal = 8.dp),
  ) {
    Text(stringResource(R.string.tools_cancel_resume))
  }
}

@Composable
internal fun Controls(vm: MainViewModel, back: () -> Unit, health: () -> Unit, exits: () -> Unit) {
  val profile by vm.loggedInUser.collectAsStateWithLifecycle()
  val key = accountKey(profile)
  val active by vm.isVpnActive.collectAsStateWithLifecycle()
  val state by Notifier.state.collectAsStateWithLifecycle()
  val app = App.get()
  val scope = rememberCoroutineScope()
  val force by MDMSettings.forceEnabled.flow.collectAsStateWithLifecycle()
  val managed by MDMSettings.isMDMConfiguredFlow.collectAsStateWithLifecycle()
  val reportFailure = rememberWriteFailure()
  val running = state == Ipn.State.Running && active
  SettingsPage(R.string.tools_title, back) {
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp)) {
      item("connection") {
        SectionLabel(R.string.wm_connection)
        val revision by Everyday.revision.collectAsStateWithLifecycle()
        val held = remember(revision) { Everyday.held() }
        Panel {
          WaymeshLink(R.drawable.wm_pulse, R.string.wm_health, health)
          PauseNotice()
          if (held && state == Ipn.State.Stopped) {
            Hint(stringResource(R.string.tools_held))
            TextButton(
                onClick = { Everyday.holdAutomation(false) },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) {
              Text(stringResource(R.string.tools_rearm))
            }
          }
          if (running && key != null && !force.value && Build.VERSION.SDK_INT >= 29) {
            Hint(stringResource(R.string.tools_pause_hint))
            Row(Modifier.padding(horizontal = 10.dp)) {
              listOf(15, 60).forEach { minutes ->
                TextButton(
                    onClick = {
                      scope.launch {
                        if (activeAccount() != key || !vm.isVpnActive.value || Everyday.paused())
                            return@launch
                        val result = runCatching {
                          app.startService(
                              Intent(app, IPNService::class.java)
                                  .setAction(IPNService.ACTION_PAUSE)
                                  .putExtra("minutes", minutes)
                                  .putExtra("owner", key),
                          )
                        }
                        if (result.getOrNull() == null) reportFailure()
                      }
                    },
                ) {
                  Text(stringResource(R.string.tools_minutes, minutes))
                }
              }
            }
          } else if (
              (state == Ipn.State.Stopped || (state == Ipn.State.Running && !active)) && key != null
          ) {
            TextButton(
                onClick = { vm.toggleVpn(true) },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) {
              Text(stringResource(R.string.connect))
            }
          }
        }
      }
      if (key != null) {
        item("rules:$key") { NetworkRules(key) }
        if (running && !managed) item("routes:$key") { ProfilePanel(key, exits) }
        else
            item("unavailable") {
              Panel {
                Hint(
                    stringResource(
                        if (managed) R.string.tools_managed else R.string.tools_connect_profiles,
                    ),
                )
              }
            }
      }
      if (!managed) item("external") { ExternalControlPanel() }
      item("activity") { ActivityPanel() }
      item("history") { HistoryPanel() }
    }
  }
}

@Composable
private fun ExternalControlPanel() {
  val context = LocalContext.current
  var enabled by remember { mutableStateOf(ExternalAutomation.allowed(context)) }
  var confirm by remember { mutableStateOf(false) }
  fun change(value: Boolean) {
    ExternalAutomation.setAllowed(context, value)
    enabled = ExternalAutomation.allowed(context)
    confirm = false
  }
  SectionLabel(R.string.wm_external_label)
  Panel {
    Option(R.string.wm_external_allow, enabled) { if (it) confirm = true else change(false) }
    Hint(stringResource(R.string.wm_external_detail))
  }
  if (confirm) {
    AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.wm_external_confirm)) },
        text = { Text(stringResource(R.string.wm_external_warning)) },
        confirmButton = {
          TextButton(onClick = { change(true) }) {
            Text(stringResource(R.string.wm_external_enable))
          }
        },
        dismissButton = {
          TextButton(onClick = { confirm = false }) {
            Text(stringResource(android.R.string.cancel))
          }
        },
    )
  }
}

internal enum class WifiLocationStep {
  PRECISE,
  BACKGROUND,
  SETTINGS,
  READY,
}

internal fun wifiLocationStep(
    sdk: Int,
    precise: Boolean,
    canRead: Boolean,
    preciseDenied: Boolean = false,
    backgroundDenied: Boolean = false,
): WifiLocationStep =
    when {
      canRead -> WifiLocationStep.READY
      !precise && !preciseDenied -> WifiLocationStep.PRECISE
      precise && sdk == 29 && !backgroundDenied -> WifiLocationStep.BACKGROUND
      else -> WifiLocationStep.SETTINGS
    }

@Composable
private fun NetworkRules(key: String) {
  val config = toolConfig(key) ?: return Hint(stringResource(R.string.tools_read_error))
  val context = LocalContext.current
  val launchFailed = rememberLaunchFailure()
  val last by Everyday.lastRule.collectAsStateWithLifecycle()
  var setting by remember { mutableStateOf(false) }
  // Network rules run in the background, where Android hides Wi-Fi names
  // unless location is allowed all the time.
  var precise by remember { mutableStateOf(context.hasPreciseLocation()) }
  var canRead by remember { mutableStateOf(context.hasPlacePermissions()) }
  var preciseDenied by rememberSaveable { mutableStateOf(false) }
  var backgroundDenied by rememberSaveable { mutableStateOf(false) }
  var name by remember { mutableStateOf<String?>(null) }
  fun refreshAccess() {
    precise = context.hasPreciseLocation()
    canRead = context.hasPlacePermissions()
    if (precise) preciseDenied = false
    if (canRead) backgroundDenied = false
    if (setting) name = Everyday.currentWifi(context)
  }
  LifecycleResumeEffect(context, setting) {
    refreshAccess()
    onPauseOrDispose {}
  }
  val permission =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.ACCESS_FINE_LOCATION] == false) preciseDenied = true
        if (
            Build.VERSION.SDK_INT == 29 &&
                it[Manifest.permission.ACCESS_BACKGROUND_LOCATION] == false
        )
            backgroundDenied = true
        refreshAccess()
      }
  SectionLabel(R.string.tools_network)
  Panel {
    Hint(stringResource(R.string.tools_network_hint))
    Option(R.string.tools_cell, config.cellular) { value ->
      Everyday.edit(key) { it.copy(cellular = value) }
    }
    Option(R.string.tools_wifi, config.wifi) { value ->
      Everyday.edit(key) { it.copy(wifi = value) }
    }
    if (config.wifi) {
      TextButton(onClick = { setting = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text(
            if (config.exceptWifi.isBlank()) stringResource(R.string.tools_except)
            else stringResource(R.string.tools_except_name, config.exceptWifi),
        )
      }
      Hint(stringResource(R.string.tools_wifi_hint))
      if (config.exceptWifi.isNotBlank() && !canRead)
          Hint(stringResource(R.string.tools_except_inactive))
    }
    last?.let { Hint(stringResource(R.string.tools_last, stringResource(eventText(it)))) }
  }
  if (setting) {
    var value by remember { mutableStateOf(config.exceptWifi) }
    val step =
        wifiLocationStep(Build.VERSION.SDK_INT, precise, canRead, preciseDenied, backgroundDenied)
    AlertDialog(
        onDismissRequest = { setting = false },
        title = { Text(stringResource(R.string.tools_except)) },
        text = {
          Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(
                value,
                { value = it.take(64) },
                singleLine = true,
                label = { Text(stringResource(R.string.tools_ssid)) },
            )
            Hint(stringResource(R.string.tools_wifi_hint))
            name?.let { TextButton(onClick = { value = it }) { Text(it) } }
            when (step) {
              WifiLocationStep.PRECISE ->
                  TextButton(
                      onClick = {
                        permission.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                Manifest.permission.ACCESS_FINE_LOCATION,
                            ),
                        )
                      },
                  ) {
                    Text(stringResource(R.string.places_precise))
                  }
              WifiLocationStep.BACKGROUND ->
                  TextButton(
                      onClick = {
                        if (Build.VERSION.SDK_INT >= 29)
                            permission.launch(
                                arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                            )
                      },
                  ) {
                    Text(stringResource(R.string.places_background))
                  }
              WifiLocationStep.SETTINGS -> {
                if (Build.VERSION.SDK_INT >= 29)
                    Hint(stringResource(R.string.places_background_help))
                TextButton(onClick = { context.openAppSettings(launchFailed) }) {
                  Text(stringResource(R.string.places_settings))
                }
              }
              WifiLocationStep.READY -> Unit
            }
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                Everyday.edit(key) { it.copy(exceptWifi = value) }
                setting = false
              },
          ) {
            Text(stringResource(R.string.save))
          }
        },
        dismissButton = {
          TextButton(onClick = { setting = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

@Composable
private fun ActivityPanel() {
  val context = LocalContext.current
  val connects by Everyday.connections.collectAsStateWithLifecycle()
  val direct by Everyday.direct.collectAsStateWithLifecycle()
  val relays by Everyday.relayed.collectAsStateWithLifecycle()
  var refresh by remember { mutableIntStateOf(0) }
  val unknown = stringResource(R.string.wm_summary_unknown)
  val usage =
      remember(refresh, unknown) {
        val uid = android.os.Process.myUid()
        listOf(TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid)).map {
          if (it < 0) unknown else Formatter.formatShortFileSize(context, it)
        }
      }
  SectionLabel(R.string.tools_activity)
  Panel {
    Hint(stringResource(R.string.tools_counts, connects, direct, relays))
    Hint(stringResource(R.string.tools_traffic, usage[0], usage[1]))
    TextButton(onClick = { refresh++ }, modifier = Modifier.padding(horizontal = 8.dp)) {
      Text(stringResource(R.string.tools_refresh))
    }
  }
}

@Composable
private fun HistoryPanel() {
  val revision by Everyday.revision.collectAsStateWithLifecycle()
  val enabled = remember(revision) { Everyday.logging() }
  val history = remember(revision) { Everyday.history() }
  val context = LocalContext.current
  val date = remember(context) { android.text.format.DateFormat.getDateFormat(context) }
  val time = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
  SectionLabel(R.string.tools_log)
  Panel {
    Option(R.string.tools_record, enabled, Everyday::historyEnabled)
    Hint(stringResource(R.string.tools_log_hint))
    if (enabled) {
      if (history == null) Hint(stringResource(R.string.tools_read_error))
      history.orEmpty().forEach {
        val whenOccurred = Date(it.time)
        Hint(
            date.format(whenOccurred) +
                " " +
                time.format(whenOccurred) +
                "  ·  " +
                stringResource(eventText(it.event)),
        )
      }
      if (history == null || history.isNotEmpty())
          TextButton(
              onClick = { Everyday.historyEnabled(true) },
              modifier = Modifier.padding(horizontal = 8.dp),
          ) {
            Text(stringResource(R.string.tools_clear))
          }
    }
  }
}

private fun eventText(e: Event) =
    when (e) {
      Event.CONNECTED -> R.string.connected
      Event.DISCONNECTED -> R.string.not_connected
      Event.PAUSED -> R.string.tools_paused
      Event.MANUAL_STOP -> R.string.tools_stopped
      Event.RESUME -> R.string.tools_resuming
      Event.APPROVAL -> R.string.machine_auth_required
      Event.WIFI -> R.string.tools_wifi_event
      Event.CELLULAR -> R.string.tools_cell_event
      Event.BLOCKED -> R.string.tools_blocked
      Event.ROUTE -> R.string.tools_applied
      Event.PLACE_CONNECT -> R.string.tools_place_on
      Event.PLACE_STOP -> R.string.tools_place_off
    }
