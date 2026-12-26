// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.model.CONTROL_HOST
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.LOGIN_HOST
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.*
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import kotlinx.coroutines.launch

// The result is the point of the page, so it reads as a status and not as a footnote.
@Composable
private fun StepStatus(step: RecoveryStep, message: String) {
  val colors = MaterialTheme.colorScheme
  val (icon, tint) =
      when (step) {
        RecoveryStep.CLEAR -> R.drawable.check_circle to colors.primary
        RecoveryStep.NETWORK,
        RecoveryStep.DNS,
        RecoveryStep.EXIT,
        RecoveryStep.REVIEW -> R.drawable.warning_rounded to colors.error
        else -> R.drawable.info to colors.onSurfaceVariant
      }
  StatusRow(icon, message, tint)
}

@Composable
internal fun StatusRow(
    icon: Int,
    message: String,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
  Row(
      Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 6.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Icon(painterResource(icon), null, Modifier.size(24.dp), tint = tint)
    Text(
        message,
        Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyLarge,
    )
  }
}

internal enum class RecoveryStep {
  APPROVE,
  NETWORK,
  DNS,
  EXIT,
  WAIT_FOR_EXIT,
  LOGIN,
  CONNECT,
  WAIT,
  REVIEW,
  CLEAR,
}

internal fun recoveryStep(
    state: Ipn.State,
    active: Boolean,
    issue: LoginStatus?,
    warnings: Boolean,
    prefs: Ipn.Prefs? = null,
    exitState: NodeState = NodeState.NONE,
): RecoveryStep =
    when {
      state == Ipn.State.NeedsMachineAuth -> RecoveryStep.APPROVE
      issue == LoginStatus.Offline -> RecoveryStep.NETWORK
      issue == LoginStatus.ControlDns || issue == LoginStatus.LoginDns -> RecoveryStep.DNS
      state == Ipn.State.NeedsLogin -> RecoveryStep.LOGIN
      state == Ipn.State.Stopped -> RecoveryStep.CONNECT
      // Another VPN keeps the tunnel down until the user connects.
      state == Ipn.State.Running && !active -> RecoveryStep.CONNECT
      state != Ipn.State.Running -> RecoveryStep.WAIT
      // Preferences can arrive before the first map or a refreshed exit status.
      prefs?.waitingForExitNode == true -> RecoveryStep.WAIT_FOR_EXIT
      prefs?.activeExitNodeID != null &&
          (exitState == NodeState.OFFLINE_ENABLED || exitState == NodeState.OFFLINE_MDM) ->
          RecoveryStep.EXIT
      warnings -> RecoveryStep.REVIEW
      else -> RecoveryStep.CLEAR
    }

@Composable
internal fun ConnectionCheck(
    vm: MainViewModel,
    warnings: Boolean,
    back: () -> Unit,
    exits: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val state by Notifier.state.collectAsStateWithLifecycle()
  val vpn by vm.isVpnActive.collectAsStateWithLifecycle()
  val exitState by vm.nodeState.collectAsStateWithLifecycle()
  val prefs by Notifier.prefs.collectAsStateWithLifecycle()
  var issue by remember(prefs?.ControlURL, state) { mutableStateOf<LoginStatus?>(null) }
  var busy by remember { mutableStateOf(false) }
  var tested by remember(state, prefs?.ControlURL) { mutableStateOf(false) }
  val step = recoveryStep(state, vpn, issue, warnings, prefs, exitState)
  val failure = rememberLaunchFailure()
  Panel(Modifier.padding(horizontal = 16.dp)) {
    if (step == RecoveryStep.CONNECT) PauseNotice()
    StepStatus(
        step,
        when (step) {
          RecoveryStep.APPROVE -> stringResource(R.string.wm_pending_approval)
          RecoveryStep.NETWORK -> stringResource(R.string.login_offline)
          RecoveryStep.DNS ->
              if (issue == LoginStatus.ControlDns)
                  stringResource(R.string.login_dns_issue, CONTROL_HOST)
              else stringResource(R.string.login_dns_issue, LOGIN_HOST)
          RecoveryStep.EXIT -> stringResource(R.string.tools_exit_problem)
          RecoveryStep.WAIT_FOR_EXIT -> stringResource(R.string.wm_exit_waiting)
          RecoveryStep.LOGIN -> stringResource(R.string.please_login)
          RecoveryStep.CONNECT -> stringResource(R.string.connect_to_vpn)
          RecoveryStep.WAIT -> stringResource(R.string.tools_wait)
          RecoveryStep.REVIEW -> stringResource(R.string.tools_warnings)
          RecoveryStep.CLEAR ->
              stringResource(if (tested) R.string.tools_checked else R.string.tools_no_issues)
        },
    )
    Row(Modifier.padding(horizontal = 8.dp)) {
      when (step) {
        RecoveryStep.NETWORK,
        RecoveryStep.DNS ->
            TextButton(
                onClick = {
                  runCatching { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                      .onFailure { failure() }
                },
            ) {
              Text(stringResource(R.string.tools_wireless))
            }
        RecoveryStep.EXIT ->
            if (!com.tailscale.ipn.mdm.MDMSettings.isMDMConfigured)
                TextButton(onClick = exits) { Text(stringResource(R.string.wm_exit)) }
        RecoveryStep.CONNECT ->
            TextButton(onClick = { vm.toggleVpn(true) }) { Text(stringResource(R.string.connect)) }
        RecoveryStep.LOGIN,
        RecoveryStep.APPROVE ->
            TextButton(onClick = back) { Text(stringResource(R.string.tools_home)) }
        else -> Unit
      }
      TextButton(
          enabled = !busy,
          onClick = {
            busy = true
            scope.launch {
              try {
                issue = diagnoseLogin()
                tested = true
              } finally {
                busy = false
              }
            }
          },
      ) {
        Text(stringResource(if (busy) R.string.tools_checking else R.string.tools_check))
      }
    }
  }
}
