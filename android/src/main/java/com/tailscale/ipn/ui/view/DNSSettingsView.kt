// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.ListItemSwitch
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.model.DnsType
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.ClipboardValueView
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.viewModel.DNSEnablementState
import com.tailscale.ipn.ui.viewModel.DNSSettingsUiState
import com.tailscale.ipn.ui.viewModel.DNSSettingsViewModel
import kotlinx.coroutines.launch

@Composable
fun DNSSettingsView(
    backToSettings: () -> Unit,
    dnsSettingsViewModel: DNSSettingsViewModel,
    searchDevices: () -> Unit,
) {
  val reportFailure = rememberWriteFailure()
  val actionScope = rememberCoroutineScope()
  LaunchedEffect(dnsSettingsViewModel) { dnsSettingsViewModel.retryFailedFetch() }
  val screenState by dnsSettingsViewModel.uiState.collectAsStateWithLifecycle()

  DNSSettingsScreen(
      state = screenState,
      searchDevices = searchDevices,
      onToggle = { enabled ->
        actionScope.launch {
          if (!LoadingIndicator.tryStart()) return@launch
          try {
            if (dnsSettingsViewModel.setCorpDNS(enabled).isFailure) reportFailure()
          } finally {
            LoadingIndicator.stop()
          }
        }
      },
      backToSettings = backToSettings,
      isTv = AndroidTVUtil.isAndroidTV(),
  )
}

@Composable
private fun DNSSettingsScreen(
    state: DNSSettingsUiState,
    onToggle: (Boolean) -> Unit,
    backToSettings: () -> Unit,
    isTv: Boolean,
    searchDevices: () -> Unit = {},
) {
  val enablement = state.enablementState
  val dnsConfig =
      state.dnsConfig.takeUnless { enablement == DNSEnablementState.PRIVATE || !state.useCorpDNS }
  // Keep the dialog outside the lazy item's saved state so that enrollment also closes it.
  var editingNextDns by rememberSaveable(state.showNextDns) { mutableStateOf(false) }
  SettingsPage(R.string.dns_settings, backToSettings, isTv = isTv) {
    LoadingIndicator.Wrap {
      LazyColumn {
        item("state") {
          if (!isTv) com.tailscale.ipn.ui.components.NetworkHero(R.drawable.globe)
          SettingsGroup() {
            ListItem(
                leadingContent = {
                  Icon(
                      painter = painterResource(enablement.symbolDrawable),
                      contentDescription = null,
                      tint = enablement.tint(),
                      modifier = Modifier.size(36.dp),
                  )
                },
                headlineContent = {
                  Text(
                      stringResource(enablement.title),
                      style = MaterialTheme.typography.titleMedium,
                  )
                },
                supportingContent = { Text(stringResource(enablement.caption)) },
            )

            if (!state.mdmHiddenFromUser) {
              Lists.ItemDivider()
              ListItemSwitch(
                  if (enablement == DNSEnablementState.PRIVATE) R.string.dns_when_private_off
                  else R.string.use_ts_dns,
                  isOn = state.useCorpDNS,
                  onToggle = onToggle,
              )
            }
          }
        }

        if (!isTv)
            item("smart-dns") {
              Lists.SectionDivider()
              SettingsGroup {
                val running = enablement != DNSEnablementState.NOT_RUNNING
                ListItem(
                    headlineContent = {
                      Text(
                          stringResource(R.string.smart_dns),
                          style = MaterialTheme.typography.titleMedium,
                      )
                    },
                    supportingContent = {
                      Text(
                          stringResource(
                              if (running) R.string.smart_detail else R.string.smart_disconnected,
                          ),
                      )
                    },
                )
                if (running) {
                  Lists.ItemDivider()
                  WaymeshLink(R.drawable.wm_server, R.string.smart_lookup, searchDevices)
                }
              }
            }
        if (!isTv && state.showNextDns)
            item("nextdns") {
              Lists.SectionDivider()
              NextDnsPanel(
                  state = state,
                  editing = editingNextDns,
                  onEditingChange = { editingNextDns = it },
              )
            }
        dnsGroup(R.string.resolvers, dnsConfig?.Resolvers.orEmpty().mapNotNull { it.Addr })
        dnsGroup(R.string.search_domains, dnsConfig?.Domains.orEmpty())
        dnsConfig?.Routes.orEmpty().forEach { (name, resolvers) ->
          if (resolvers != null)
              dnsGroup(R.string.wm_dns_route, resolvers.mapNotNull { it.Addr }, name)
        }
      }
    }
  }
}

private fun LazyListScope.dnsGroup(title: Int, addresses: List<String>, route: String? = null) {
  val values = addresses.filter { it.isNotBlank() }
  if (route == null && values.isEmpty()) return
  item {
    Lists.SectionDivider()
    SettingsGroup {
      Lists.MutedHeader(stringResource(title))
      route?.let { ClipboardValueView(it) }
      if (values.isNotEmpty()) {
        if (route != null) Lists.ItemDivider()
        ClipboardValueView(values.first())
      }
    }
  }
  settingsItems(values.drop(1)) { ClipboardValueView(it) }
}

@Preview(showSystemUi = true)
@Composable
fun DNSSettingsPreview() {
  AppTheme {
    DNSSettingsScreen(
        state =
            DNSSettingsUiState(
                enablementState = DNSEnablementState.ENABLED,
                dnsConfig =
                    Tailcfg.DNSConfig(
                        Resolvers = listOf(DnsType.Resolver("1.1.1.1")),
                        Domains = listOf("tailscale.com"),
                        Routes = mapOf("Route" to emptyList()),
                    ),
                mdmHiddenFromUser = false,
                showNextDns = true,
                useCorpDNS = true,
            ),
        onToggle = {},
        backToSettings = {},
        isTv = false,
    )
  }
}
