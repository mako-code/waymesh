// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.App
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.theme.defaultTextColor
import com.tailscale.ipn.ui.theme.link
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.AppVersion
import com.tailscale.ipn.ui.util.ClipboardValueView
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.ui.viewModel.BugReportViewModel

@Composable
fun BugReportView(backToSettings: () -> Unit, model: BugReportViewModel = viewModel()) {
  val bugReportID by model.bugReportID.collectAsStateWithLifecycle()
  val logsUploaded by model.logsUploaded.collectAsStateWithLifecycle(initialValue = false)

  Scaffold(
      topBar = {
        Header(
            R.string.bug_report_title,
            onBack = backToSettings,
            isTv = AndroidTVUtil.isAndroidTV(),
        )
      },
  ) { innerPadding ->
    Column(
        modifier =
            Modifier.padding(innerPadding)
                .fillMaxWidth()
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
    ) {
      val connected by App.get().getAppScopedViewModel().vpnActive.collectAsStateWithLifecycle()
      val prefs by Notifier.prefs.collectAsStateWithLifecycle()
      val loading by model.loading.collectAsStateWithLifecycle()
      val failed by model.failed.collectAsStateWithLifecycle()
      val isTv = AndroidTVUtil.isAndroidTV()
      if (!isTv) com.tailscale.ipn.ui.components.NetworkHero(R.drawable.wm_pulse)
      Panel(Modifier.padding(16.dp)) {
        Text(
            "Waymesh " + AppVersion.Short() + "  ·  Android " + android.os.Build.VERSION.RELEASE,
            Modifier.padding(16.dp),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(if (connected) R.string.connected else R.string.not_connected),
            Modifier.padding(horizontal = 16.dp),
        )
        Text(
            stringResource(R.string.wm_exit) +
                " · " +
                stringResource(
                    if (prefs?.activeExitNodeID.isNullOrEmpty()) R.string.none
                    else R.string.enabled,
                ),
            Modifier.padding(16.dp),
        )
      }
      SettingsGroup {
        OpenURLButton(stringResource(R.string.wm_project_help), Links.WAYMESH_ISSUES)
        Lists.InfoItem(stringResource(R.string.wm_diagnostic_note))
        when {
          !logsUploaded -> Lists.InfoItem(stringResource(R.string.bug_report_logging_off))
          loading -> androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
          bugReportID.isBlank() ->
              androidx.compose.material3.Button(
                  modifier = Modifier.padding(16.dp).fillMaxWidth(),
                  onClick = model::retry,
              ) {
                Text(stringResource(if (failed) R.string.try_again else R.string.wm_generate))
              }
          else -> ClipboardValueView(bugReportID, title = stringResource(R.string.bug_report_id))
        }

        if (logsUploaded && bugReportID.isNotBlank()) {
          Lists.InfoItem(stringResource(id = R.string.bug_report_id_desc))
          Lists.MultilineDescription {
            Text(text = contactText(), style = MaterialTheme.typography.bodyMedium)
          }
        }
      }
    }
  }
}

@Composable
fun contactText(): AnnotatedString {
  val annotatedString = buildAnnotatedString {
    withStyle(SpanStyle(color = MaterialTheme.colorScheme.defaultTextColor)) {
      append(stringResource(id = R.string.bug_report_instructions_prefix))
    }

    pushLink(LinkAnnotation.Url(Links.SUPPORT_URL))
    withStyle(
        style =
            SpanStyle(
                color = MaterialTheme.colorScheme.link,
                textDecoration = TextDecoration.Underline,
            ),
    ) {
      append(stringResource(id = R.string.bug_report_instructions_linktext))
    }
    pop()

    withStyle(SpanStyle(color = MaterialTheme.colorScheme.defaultTextColor)) {
      append(stringResource(id = R.string.bug_report_instructions_suffix))
    }
  }
  return annotatedString
}
