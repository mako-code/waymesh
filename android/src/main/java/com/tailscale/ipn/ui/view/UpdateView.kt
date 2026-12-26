// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.components.ListItemSwitch
import com.tailscale.ipn.ui.components.NetworkHero
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.util.AndroidTVUtil.isAndroidTV
import com.tailscale.ipn.update.Release
import com.tailscale.ipn.update.UpdateState
import com.tailscale.ipn.update.Updater
import com.tailscale.ipn.update.release

@Composable
internal fun UpdateView(back: () -> Unit) {
  val managed by MDMSettings.isMDMConfiguredFlow.collectAsStateWithLifecycle()
  if (managed) {
    SettingsPage(R.string.update_title, back, isTv = isAndroidTV()) {
      StatusRow(R.drawable.info, stringResource(R.string.managed_by_explainer))
    }
    return
  }
  val state by Updater.state.collectAsStateWithLifecycle()
  val automatic by Updater.automatic.collectAsStateWithLifecycle()
  val ready by Updater.ready.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val failure = rememberLaunchFailure()
  var allowed by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
  LifecycleResumeEffect(context) {
    allowed = context.packageManager.canRequestPackageInstalls()
    onPauseOrDispose {}
  }
  UpdateScreen(
      state = state,
      automatic = automatic,
      ready = ready,
      allowed = allowed,
      isTv = isAndroidTV(),
      back = back,
      check = { Updater.check() },
      install = Updater::install,
      cancel = Updater::cancel,
      allow = {
        if (Updater.ready.value && Updater.isSupported(context))
            runCatching {
              context.startActivity(
                  Intent(
                      Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                      "package:${context.packageName}".toUri(),
                  ),
              )
            }
                .onFailure { failure() }
      },
      setAutomatic = Updater::setAutomatic,
  )
}

@Composable
private fun UpdateScreen(
    state: UpdateState,
    automatic: Boolean,
    ready: Boolean,
    allowed: Boolean,
    isTv: Boolean,
    back: () -> Unit,
    check: () -> Unit,
    install: () -> Unit,
    cancel: () -> Unit,
    allow: () -> Unit,
    setAutomatic: (Boolean) -> Unit,
) {
  SettingsPage(R.string.update_title, back, isTv = isTv) {
    Column(
        Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp, vertical = 10.dp),
    ) {
      if (!isTv) NetworkHero(R.drawable.waymesh_mark)
      Panel {
        when (state) {
          UpdateState.Idle ->
              StatusRow(
                  R.drawable.info,
                  stringResource(R.string.update_installed, BuildConfig.VERSION_NAME),
              )
          UpdateState.Checking -> Progress(stringResource(R.string.update_checking), null)
          UpdateState.UpToDate ->
              StatusRow(
                  R.drawable.check_circle,
                  stringResource(R.string.update_latest, BuildConfig.VERSION_NAME),
                  MaterialTheme.colorScheme.primary,
              )
          is UpdateState.Available -> Offer(state.release, allowed)
          is UpdateState.Downloading ->
              Progress(
                  stringResource(R.string.update_downloading, state.release.version),
                  state.bytes.toFloat() / state.release.size,
              )
          is UpdateState.Installing ->
              StatusRow(R.drawable.info, stringResource(R.string.update_confirm))
          is UpdateState.Failed ->
              StatusRow(
                  R.drawable.warning_rounded,
                  stringResource(state.reason),
                  MaterialTheme.colorScheme.error,
              )
        }
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          val release = state.release
          when (state) {
            // Leaving Android's prompt sends no answer, so offer a way back from it as well.
            is UpdateState.Downloading,
            is UpdateState.Installing ->
                TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
            UpdateState.Checking -> Unit
            else ->
                if (release == null)
                    PrimaryActionButton(check, enabled = ready) {
                      Text(stringResource(R.string.update_check))
                    }
                else if (allowed)
                    PrimaryActionButton(install, enabled = ready) {
                      Text(
                          stringResource(
                              if (state is UpdateState.Failed) R.string.try_again
                              else R.string.update_install,
                          ),
                      )
                    }
                else
                    PrimaryActionButton(allow, enabled = ready) {
                      Text(stringResource(R.string.update_allow))
                    }
          }
          release?.let { OpenURLButton(stringResource(R.string.update_notes), it.notes) }
          // The offered release may have been replaced since.
          if (state is UpdateState.Available || state is UpdateState.Failed && release != null)
              TextButton(onClick = check, enabled = ready) {
                Text(stringResource(R.string.update_check))
              }
        }
      }
      Spacer(Modifier.height(12.dp))
      Panel {
        ListItemSwitch(
            R.string.update_automatic,
            subtitle = stringResource(R.string.update_automatic_detail),
            isOn = automatic,
            enabled = ready,
            onToggle = setAutomatic,
        )
      }
    }
  }
}

@Composable
private fun Offer(release: Release, allowed: Boolean) {
  val size = Formatter.formatShortFileSize(LocalContext.current, release.size)
  StatusRow(
      R.drawable.info,
      stringResource(R.string.update_available, release.version),
      MaterialTheme.colorScheme.primary,
  )
  Text(
      if (allowed) stringResource(R.string.update_detail, size)
      else stringResource(R.string.update_allow_detail),
      Modifier.padding(start = 52.dp, end = 16.dp),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun Progress(message: String, fraction: Float?) {
  StatusRow(R.drawable.info, message)
  val bar = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
  if (fraction == null) LinearProgressIndicator(bar)
  else LinearProgressIndicator({ fraction.coerceIn(0f, 1f) }, bar)
}
