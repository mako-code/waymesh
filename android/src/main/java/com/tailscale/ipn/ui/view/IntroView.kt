// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.liftIn
import com.tailscale.ipn.ui.components.sceneClock
import com.tailscale.ipn.ui.theme.AppTheme

@Composable
fun IntroView(onContinue: () -> Unit) {
  val scene = sceneClock(980)
  Surface(color = MaterialTheme.colorScheme.background) {
    Column(
        Modifier.fillMaxHeight()
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 52.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
      Box(Modifier.fillMaxWidth().liftIn(scene, 0f, -14)) {
        com.tailscale.ipn.ui.components.WaymeshWordmark()
      }
      Spacer(Modifier.height(32.dp))
      com.tailscale.ipn.ui.components.DeviceGlobe(Modifier.width(360.dp))
      Spacer(Modifier.height(22.dp))
      Text(
          stringResource(R.string.setup_welcome),
          modifier = Modifier.liftIn(scene, .14f),
          style = MaterialTheme.typography.headlineLarge,
          textAlign = TextAlign.Center,
      )
      Spacer(Modifier.height(12.dp))
      Text(
          stringResource(R.string.wm_intro),
          modifier = Modifier.liftIn(scene, .21f),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
      )
      Spacer(Modifier.height(36.dp))
      Box(Modifier.liftIn(scene, .28f)) {
        PrimaryActionButton(onClick = onContinue) { Text(stringResource(R.string.getStarted)) }
      }
      Spacer(Modifier.height(16.dp))
      Text(
          stringResource(R.string.wm_onboarding),
          modifier = Modifier.liftIn(scene, .34f),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
@Preview
fun IntroViewPreview() {
  AppTheme { Surface { IntroView({}) } }
}
