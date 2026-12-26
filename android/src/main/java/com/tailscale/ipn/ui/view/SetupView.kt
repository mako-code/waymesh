// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Context
import android.net.VpnService
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.VpnPermissionContract
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.isTailscaleControl
import com.tailscale.ipn.ui.theme.motionAllowed
import com.tailscale.ipn.ui.viewModel.LoginStatus
import com.tailscale.ipn.ui.viewModel.MainViewModel
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupView(
    viewModel: MainViewModel,
    openAdmin: (String) -> Unit,
    useServer: () -> Unit,
    useKey: () -> Unit,
    finish: () -> Unit,
) {
  val context = LocalContext.current
  val store =
      remember(context) { context.getSharedPreferences("introScreen", Context.MODE_PRIVATE) }
  var started by remember { mutableStateOf(store.getBoolean("started", false)) }
  fun begin(value: Boolean) {
    started = value
    store.edit { putBoolean("started", value) }
  }
  val state by viewModel.ipnState.collectAsStateWithLifecycle()
  val current =
      viewModel.currentProfile.collectAsStateWithLifecycle().value?.takeIf { it.state == state }
  val active by viewModel.isVpnActive.collectAsStateWithLifecycle()
  val prepared by viewModel.isVpnPrepared.collectAsStateWithLifecycle()
  val login by viewModel.browserLogin.state.collectAsStateWithLifecycle()
  val prefs by viewModel.prefs.collectAsStateWithLifecycle()
  var autoBlocked by remember(state, prepared) { mutableStateOf(false) }
  val step = setupStep(started, prepared, state, active, current?.needsLogin == true, autoBlocked)
  val publicServer = isTailscaleControl(prefs?.ControlURL)
  val offerAdmin = canOpenAdminConsole(prefs)
  val managedServer by MDMSettings.loginURL.flow.collectAsStateWithLifecycle()
  val waiting = step == SetupStep.SignIn && login == LoginStatus.Waiting
  var more by rememberSaveable { mutableStateOf(false) }
  var denied by rememberSaveable { mutableStateOf(false) }
  val consent =
      rememberLauncherForActivityResult(VpnPermissionContract()) { granted ->
        denied = !granted
        viewModel.refreshVpnConsent()
      }

  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(state, prepared, lifecycle) {
    if (state == Ipn.State.Running && prepared) autoBlocked = !lifecycle.attachRunningVpn(viewModel)
  }
  var stalled by remember(step) { mutableStateOf(false) }
  LaunchedEffect(step) {
    if (step != SetupStep.SignIn) more = false
    if (step == SetupStep.Connecting) {
      delay(12000)
      stalled = true
    }
  }
  val canGoBack = step == SetupStep.Permission || step == SetupStep.SignIn
  BackHandler(canGoBack && !waiting && !more) { begin(false) }
  val intro = sceneClock(800)
  val motion = motionAllowed()
  val title =
      when (step) {
        SetupStep.Welcome -> R.string.setup_welcome
        SetupStep.Permission -> R.string.setup_vpn
        SetupStep.SignIn -> R.string.setup_account
        SetupStep.Approval -> R.string.machine_auth_required
        SetupStep.Connecting -> R.string.setup_starting
        SetupStep.Paused -> R.string.setup_paused
        SetupStep.Ready -> R.string.setup_ready
      }
  val problem =
      when (step) {
        SetupStep.Permission -> if (denied) stringResource(R.string.setup_denied) else null
        SetupStep.SignIn -> loginMessage(login)
        SetupStep.Connecting -> if (stalled) stringResource(R.string.setup_stalled) else null
        else -> null
      }
  val customHost = if (!publicServer) prefs?.ControlURL?.let { it.toUri().host } else null
  val detail =
      problem
          ?: if (step == SetupStep.SignIn && customHost != null)
              stringResource(R.string.setup_custom, customHost)
          else
              stringResource(
                  when (step) {
                    SetupStep.Welcome -> R.string.setup_intro
                    SetupStep.Permission -> R.string.setup_consent
                    SetupStep.SignIn -> R.string.setup_auth
                    SetupStep.Approval -> R.string.wm_pending_approval
                    SetupStep.Connecting -> R.string.setup_connecting
                    SetupStep.Paused ->
                        if (current?.user == null) R.string.wm_intro
                        else R.string.setup_paused_detail
                    SetupStep.Ready -> R.string.setup_detail
                  },
              )
  val action =
      when (step) {
        SetupStep.Welcome -> R.string.getStarted
        SetupStep.Permission -> if (denied) R.string.try_again else R.string.setup_permission
        SetupStep.SignIn ->
            when {
              waiting -> R.string.login_waiting
              problem != null -> R.string.try_again
              !publicServer || !managedServer.value.isNullOrEmpty() -> R.string.log_in
              else -> R.string.setup_signin
            }
        SetupStep.Approval ->
            if (offerAdmin) R.string.open_admin_console else R.string.setup_view_status
        SetupStep.Connecting -> if (stalled) R.string.try_again else R.string.starting
        SetupStep.Paused -> R.string.connect
        SetupStep.Ready -> R.string.setup_done
      }
  val busy =
      when (step) {
        SetupStep.Connecting -> current == null || !stalled
        SetupStep.Paused -> current == null
        else -> waiting
      }
  // The primary button stays at the same position. Let its new label settle
  // before accepting a second tap (especially before opening a system dialog).
  var accepting by remember(step) { mutableStateOf(false) }
  LaunchedEffect(step, motion) {
    if (motion) delay(240)
    accepting = true
  }
  val content = MaterialTheme.colorScheme
  Column(
      Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 22.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Row(
        Modifier.widthIn(max = 480.dp).fillMaxWidth().heightIn(min = 60.dp).liftIn(intro, 0f, -8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      WaymeshWordmark(Modifier.weight(1f))
      if (step != SetupStep.Ready && (step != SetupStep.Approval || offerAdmin))
          TextButton(onClick = finish) {
            Text(
                stringResource(
                    if (canGoBack || step == SetupStep.Welcome) R.string.setup_later
                    else R.string.setup_view_status,
                ),
                color = content.onSurfaceVariant,
            )
          }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(step) { scroll.scrollTo(0) }
    Column(
        Modifier.weight(1f)
            .widthIn(max = 440.dp)
            .fillMaxWidth()
            .verticalScroll(scroll)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
      SetupGlobe(step, busy)
      Spacer(Modifier.height(24.dp))
      SetupProgress(step.progress)
      Spacer(Modifier.height(20.dp))
      // Animate just the copy. The globe and controls keep their position and focus.
      val copy = title to detail
      AnimatedContent(
          copy,
          transitionSpec = {
            if (motion)
                (fadeIn(tween(225, 75)) +
                        slideInVertically(tween(325, 45, WaymeshEase)) { it / 10 })
                    .togetherWith(fadeOut(tween(100)))
                    .using(SizeTransform(clip = false) { _, _ -> tween(300, easing = WaymeshEase) })
            else EnterTransition.None togetherWith ExitTransition.None
          },
          modifier = Modifier.liftIn(intro, .14f),
          label = "Setup details",
      ) { (heading, body) ->
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier =
                Modifier.fillMaxWidth().heightIn(min = 164.dp).semantics {
                  liveRegion = LiveRegionMode.Polite
                },
        ) {
          Text(
              stringResource(heading),
              style =
                  MaterialTheme.typography.headlineLarge.copy(
                      letterSpacing = (-1).sp,
                      lineHeight = 38.sp,
                  ),
              textAlign = TextAlign.Center,
              modifier = Modifier.semantics { this.heading() },
          )
          Spacer(Modifier.height(12.dp))
          Text(
              body,
              Modifier.widthIn(max = 330.dp),
              textAlign = TextAlign.Center,
              color = content.onSurfaceVariant,
              style = MaterialTheme.typography.bodyLarge,
          )
        }
      }
      AnimatedVisibility(
          visible = step == SetupStep.Ready,
          enter =
              if (motion)
                  expandVertically(tween(420, easing = WaymeshEase)) + fadeIn(tween(250, 110))
              else EnterTransition.None,
          exit =
              if (motion) shrinkVertically(tween(240, easing = WaymeshEase)) + fadeOut(tween(150))
              else ExitTransition.None,
      ) {
        Panel { SetupStatusSwitch() }
      }
    }
    Column(
        Modifier.widthIn(max = 440.dp).fillMaxWidth().liftIn(intro, .26f).padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Button(
          enabled = !busy,
          modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
          colors =
              ButtonDefaults.buttonColors(
                  disabledContainerColor = content.surfaceVariant,
                  disabledContentColor = content.onSurface,
              ),
          onClick = {
            if (!accepting) return@Button
            when (step) {
              SetupStep.Welcome -> begin(true)
              SetupStep.Permission -> {
                val intent = VpnService.prepare(context)
                if (intent == null) viewModel.refreshVpnConsent() else consent.launch(intent)
              }
              SetupStep.SignIn ->
                  if (current != null && viewModel.isCurrent(current)) viewModel.startBrowserLogin()
              SetupStep.Approval ->
                  if (offerAdmin)
                      openAdmin(
                          viewModel.selfNode.value?.nodeAdminUrl ?: Links.ADMIN_URL + "/machines",
                      )
                  else finish()
              SetupStep.Connecting,
              SetupStep.Paused -> {
                if (current == null || !viewModel.isCurrent(current)) return@Button
                autoBlocked = false
                viewModel.toggleVpn(true)
              }
              SetupStep.Ready -> finish()
            }
          },
      ) {
        if (busy && motion) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
          Spacer(Modifier.width(10.dp))
        }
        Crossfade(action, animationSpec = tween(if (motion) 160 else 0), label = "Setup action") {
            label ->
          Text(
              stringResource(label),
              style = MaterialTheme.typography.titleMedium,
              textAlign = TextAlign.Center,
          )
        }
      }
      Box(Modifier.heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
        if (step == SetupStep.SignIn && managedServer.value.isNullOrBlank() && !busy)
            TextButton(onClick = { more = true }) { Text(stringResource(R.string.setup_other)) }
      }
    }
  }
  if (more && step == SetupStep.SignIn && current != null && managedServer.value.isNullOrBlank()) {
    ModalBottomSheet(onDismissRequest = { more = false }) {
      Column(
          Modifier.fillMaxWidth()
              .verticalScroll(rememberScrollState())
              .padding(start = 18.dp, end = 18.dp, bottom = 32.dp),
      ) {
        Text(stringResource(R.string.setup_other), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        Panel {
          if (!publicServer)
              WaymeshLink(
                  R.drawable.globe,
                  R.string.setup_signin,
                  {
                    more = false
                    if (viewModel.isCurrent(current)) viewModel.signInWithTailscale()
                  },
              )
          WaymeshLink(
              R.drawable.wm_server,
              R.string.custom_control_menu,
              {
                more = false
                if (viewModel.isCurrent(current)) useServer()
              },
          )
          WaymeshLink(
              R.drawable.wm_shield,
              R.string.auth_key_menu,
              {
                more = false
                if (viewModel.isCurrent(current)) useKey()
              },
          )
        }
      }
    }
  }
}

@Composable
private fun SetupProgress(step: Int) {
  val target =
      animateFloatAsState(
          step.toFloat(),
          tween(if (motionAllowed()) 430 else 0, easing = WaymeshEase),
          label = "Setup progress",
      )
  val label = if (step > 0) stringResource(R.string.setup_progress, step) else null
  val colors = MaterialTheme.colorScheme
  androidx.compose.foundation.Canvas(
      Modifier.size(62.dp, 4.dp).semantics { if (label != null) contentDescription = label },
  ) {
    val width = (size.width - 12.dp.toPx()) / 3
    for (i in 0..2) {
      val start = androidx.compose.ui.geometry.Offset(i * (width + 6.dp.toPx()), 0f)
      val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
      drawRoundRect(
          colors.outlineVariant,
          start,
          androidx.compose.ui.geometry.Size(width, size.height),
          radius,
      )
      val fraction = (target.value - i).coerceIn(0f, 1f)
      if (fraction > 0)
          drawRoundRect(
              colors.primary,
              start,
              androidx.compose.ui.geometry.Size(width * fraction, size.height),
              radius,
          )
    }
  }
}
