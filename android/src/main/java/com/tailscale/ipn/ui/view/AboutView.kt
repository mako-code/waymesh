// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.AppVersion
import com.tailscale.ipn.ui.util.copyText

@Composable
fun AboutView(backToSettings: () -> Unit) {
  val context = LocalContext.current

  Scaffold(
      topBar = {
        Header(
            R.string.about_view_header,
            onBack = backToSettings,
            isTv = AndroidTVUtil.isAndroidTV(),
        )
      },
  ) { innerPadding ->
    Column(
        verticalArrangement =
            Arrangement.spacedBy(space = 20.dp, alignment = Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            Modifier.fillMaxWidth()
                .fillMaxHeight()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
    ) {
      com.tailscale.ipn.ui.components.NetworkHero(R.drawable.waymesh_mark)
      Column(
          verticalArrangement =
              Arrangement.spacedBy(space = 2.dp, alignment = Alignment.CenterVertically),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(
            stringResource(R.string.about_view_title),
            fontWeight = FontWeight.Medium,
            fontSize = MaterialTheme.typography.titleLarge.fontSize,
        )
        Text(
            modifier =
                Modifier.clickable {
                  context.copyText(
                      "Waymesh ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Tailscale ${BuildConfig.ENGINE_VERSION}",
                  )
                },
            text = "${stringResource(R.string.version)} ${AppVersion.Short()}",
            fontWeight = MaterialTheme.typography.bodyMedium.fontWeight,
            fontSize = MaterialTheme.typography.bodyMedium.fontSize,
        )
        Text(
            stringResource(R.string.wm_engine_version, BuildConfig.ENGINE_VERSION),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Panel(Modifier.padding(horizontal = 20.dp)) {
        OpenURLButton(
            stringResource(R.string.wm_source),
            Links.WAYMESH_PROJECT,
        )
        LocalNotice(R.string.privacy_policy, R.raw.waymesh_privacy)
        LocalNotice(R.string.acknowledgements, R.raw.waymesh_license)
        OpenURLButton(stringResource(R.string.wm_engine_notices), Links.LICENSES_URL)
        OpenURLButton(stringResource(R.string.wm_service_privacy), Links.PRIVACY_POLICY_URL)
        OpenURLButton(stringResource(R.string.terms_of_service), Links.TERMS_URL)
      }

      Text(
          stringResource(R.string.about_view_footnotes),
          modifier = Modifier.padding(horizontal = 24.dp),
          fontWeight = FontWeight.Normal,
          fontSize = MaterialTheme.typography.labelMedium.fontSize,
          textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
private fun LocalNotice(label: Int, document: Int) {
  val title = stringResource(label)
  var visible by remember { mutableStateOf(false) }
  TextButton(onClick = { visible = true }) { Text(title) }
  if (visible) {
    val resources = LocalResources.current
    val isTv = AndroidTVUtil.isAndroidTV()
    val paragraphs =
        remember(document, resources) {
          resources.openRawResource(document).bufferedReader().use {
            it.readText().trim().split("\n\n")
          }
        }
    AlertDialog(
        onDismissRequest = { visible = false },
        title = { Text(title) },
        text = {
          // A remote scrolls by moving focus, so each paragraph takes it on TV.
          Column(
              Modifier.verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            for (paragraph in paragraphs) Text(paragraph, Modifier.focusable(isTv))
          }
        },
        confirmButton = {
          TextButton(onClick = { visible = false }) { Text(stringResource(android.R.string.ok)) }
        },
    )
  }
}

@Preview
@Composable
fun AboutPreview() {
  AboutView({})
}
