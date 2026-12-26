// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.AlwaysNeverUserDecides
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.ShowHide
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.ListItemSwitch
import com.tailscale.ipn.ui.components.ListItemText
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.components.liftIn
import com.tailscale.ipn.ui.components.sceneClock
import com.tailscale.ipn.ui.dataSource.SettingsDataSource
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.util.AndroidTVUtil.isAndroidTV
import com.tailscale.ipn.ui.util.AppVersion
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.viewModel.AppViewModel
import com.tailscale.ipn.ui.viewModel.DNSSettingsViewModel
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.SettingsNav
import com.tailscale.ipn.ui.viewModel.SettingsViewModel
import com.tailscale.ipn.ui.viewModel.SettingsViewModelFactory
import com.tailscale.ipn.update.Updater
import com.tailscale.ipn.update.release
import kotlin.Boolean

@Composable
fun SettingsView(
    settingsNav: SettingsNav,
    dataSource: SettingsDataSource,
    dnsModel: DNSSettingsViewModel,
    mainViewModel: MainViewModel = viewModel(),
    appViewModel: AppViewModel = viewModel(),
) {
  val handler = LocalUriHandler.current
  val context = androidx.compose.ui.platform.LocalContext.current
  val failure = rememberLaunchFailure()
  val toolbar = MaterialTheme.colorScheme.surface
  val colors =
      androidx.browser.customtabs.CustomTabColorSchemeParams.Builder()
          .setToolbarColor(toolbar.toArgb())
          .build()

  val factory = remember(dataSource) { SettingsViewModelFactory(dataSource) }
  val settingsViewModel: SettingsViewModel = viewModel(factory = factory)

  val user by mainViewModel.loggedInUser.collectAsStateWithLifecycle()
  val managedByOrganization by mainViewModel.managedByOrganization.collectAsStateWithLifecycle()
  val isAdmin by settingsViewModel.isAdmin.collectAsStateWithLifecycle()
  val prefs by mainViewModel.prefs.collectAsStateWithLifecycle()
  val tailnetLockState by
      settingsViewModel.tailnetLockState.collectAsStateWithLifecycle(
          initialValue = null,
          minActiveState = Lifecycle.State.RESUMED,
      )
  val dns by dnsModel.uiState.collectAsStateWithLifecycle()
  val isMDMConfigured by settingsViewModel.isMDMConfiguredFlow.collectAsStateWithLifecycle()
  val isClientRemoteLoggingEnabled by
      settingsViewModel.isClientRemoteLoggingEnabled.collectAsStateWithLifecycle()
  val exit by mainViewModel.exitStatus.collectAsStateWithLifecycle()
  val exitPolicy by MDMSettings.exitNodesPicker.flow.collectAsStateWithLifecycle()
  val isVPNPrepared by appViewModel.vpnPrepared.collectAsStateWithLifecycle()
  val showTailnetLock by MDMSettings.manageTailnetLock.flow.collectAsStateWithLifecycle()
  val useTailscaleSubnets by MDMSettings.useTailscaleSubnets.flow.collectAsStateWithLifecycle()

  val update by Updater.state.collectAsStateWithLifecycle()

  var showDisableLoggingDialog by
      remember(isMDMConfigured, isClientRemoteLoggingEnabled) { mutableStateOf(false) }

  SettingsScreen(
      state =
          SettingsUIState(
              user = user,
              isAdmin = isAdmin,
              showAdminConsole = isAdmin && canOpenAdminConsole(prefs),
              managedByOrganization = managedByOrganization.value,
              tailnetLockSubtitle = tailnetLockState?.let { stringResource(it.title) },
              dnsTitle = dns.enablementState.title,
              isVPNPrepared = isVPNPrepared,
              showExit =
                  exitPolicy.value == ShowHide.Show &&
                      mainViewModel.ipnState.collectAsStateWithLifecycle().value ==
                          com.tailscale.ipn.ui.model.Ipn.State.Running,
              exitDetail =
                  when (exit?.state) {
                    null -> null
                    NodeState.OFFLINE_ENABLED,
                    NodeState.OFFLINE_MDM -> stringResource(R.string.wm_exit_unavailable)
                    NodeState.WAITING -> stringResource(R.string.wm_exit_waiting)
                    NodeState.RUNNING_AS_EXIT_NODE -> stringResource(R.string.running_exit_node)
                    else -> exit?.name ?: stringResource(R.string.none)
                  },
              showTailnetLock = showTailnetLock.value == ShowHide.Show,
              showSubnetRouting = useTailscaleSubnets.value == AlwaysNeverUserDecides.UserDecides,
              isClientRemoteLoggingEnabled = isMDMConfigured || isClientRemoteLoggingEnabled,
              isMDMConfigured = isMDMConfigured,
              isDebugBuild = BuildConfig.DEBUG,
              appVersion = AppVersion.Short(),
              showUpdates = remember(context, isMDMConfigured) { Updater.isSupported(context) },
              update =
                  update.release?.let {
                    stringResource(R.string.update_available_short, it.version)
                  },
          ),
      nav = settingsNav,
      isTv = isAndroidTV(),
      onLoggingToggle = { enabled ->
        if (enabled) settingsViewModel.setClientRemoteLoggingEnabled(true)
        else showDisableLoggingDialog = true
      },
      openAdmin = open@{
            if (!settingsViewModel.isAdmin.value || !canOpenAdminConsole(mainViewModel.prefs.value))
                return@open
            try {
              androidx.browser.customtabs.CustomTabsIntent.Builder()
                  .setShowTitle(true)
                  .setDefaultColorSchemeParams(colors)
                  .build()
                  .launchUrl(context, Links.ADMIN_URL.toUri())
            } catch (_: android.content.ActivityNotFoundException) {
              runCatching { handler.openUri(Links.ADMIN_URL) }.onFailure { failure() }
            }
          },
  )

  if (showDisableLoggingDialog && !isMDMConfigured && isClientRemoteLoggingEnabled) {
    AlertDialog(
        onDismissRequest = { showDisableLoggingDialog = false },
        title = { Text(stringResource(R.string.client_remote_logging_disable_confirm_title)) },
        text = { Text(stringResource(R.string.client_remote_logging_disable_confirm_message)) },
        confirmButton = {
          TextButton(
              onClick = {
                showDisableLoggingDialog = false
                settingsViewModel.setClientRemoteLoggingEnabled(false)
              },
          ) {
            Text(
                stringResource(R.string.client_remote_logging_disable_confirm_button),
                color = MaterialTheme.colorScheme.error,
            )
          }
        },
        dismissButton = {
          TextButton(onClick = { showDisableLoggingDialog = false }) {
            Text(stringResource(R.string.cancel))
          }
        },
    )
  }
}

private data class SettingsUIState(
    val user: IpnLocal.LoginProfile?,
    val isAdmin: Boolean,
    val showAdminConsole: Boolean,
    val managedByOrganization: String?,
    val tailnetLockSubtitle: String?,
    val dnsTitle: Int,
    val isVPNPrepared: Boolean,
    val showExit: Boolean = false,
    val exitDetail: String? = null,
    val showTailnetLock: Boolean,
    val showSubnetRouting: Boolean,
    val isClientRemoteLoggingEnabled: Boolean,
    val isMDMConfigured: Boolean,
    val isDebugBuild: Boolean,
    val appVersion: String,
    val showUpdates: Boolean = false,
    val update: String? = null,
)

@Composable
private fun SettingsScreen(
    state: SettingsUIState,
    nav: SettingsNav,
    isTv: Boolean,
    onLoggingToggle: (Boolean) -> Unit,
    openAdmin: () -> Unit,
) {
  SettingsPage(R.string.settings_title, nav.onNavigateBackHome, isTv = isTv) {
    if (!isTv) {
      val scene = sceneClock(840)
      // Each panel stays intact. Defer offscreen panels, including the
      // logging switch, without creating an independent clock per row.
      LazyColumn(contentPadding = PaddingValues(horizontal = 17.dp, vertical = 8.dp)) {
        if (state.isVPNPrepared || state.isAdmin)
            item("account") {
              Panel(Modifier.liftIn(scene, .04f)) {
                if (state.user == null) {
                  WaymeshLink(R.drawable.wm_phone, R.string.accounts, nav.onNavigateToUserSwitcher)
                } else
                    UserView(
                        profile = state.user,
                        isTv = false,
                        actionState = UserActionState.NAV,
                        onClick = nav.onNavigateToUserSwitcher,
                    )
                if (state.showAdminConsole) {
                  androidx.compose.material3.HorizontalDivider(
                      color = MaterialTheme.colorScheme.outlineVariant,
                  )
                  WaymeshLink(R.drawable.wm_server, R.string.open_admin_console, openAdmin)
                }
              }
            }
        item("connection") {
          SectionLabel(R.string.wm_connection)
          Panel(Modifier.liftIn(scene, .11f)) {
            WaymeshLink(R.drawable.wm_filter, R.string.tools_title, nav.controls)
            if (state.showExit)
                WaymeshLink(R.drawable.globe, R.string.wm_exit, nav.exits, state.exitDetail)
            WaymeshLink(
                R.drawable.wm_route,
                R.string.dns_settings,
                nav.onNavigateToDNSSettings,
                stringResource(state.dnsTitle),
            )
            WaymeshLink(
                R.drawable.wm_apps,
                R.string.split_tunneling,
                nav.onNavigateToSplitTunneling,
            )
            if (state.showSubnetRouting)
                WaymeshLink(
                    R.drawable.wm_server,
                    R.string.subnet_routing,
                    nav.onNavigateToSubnetRouting,
                )
            if (state.showTailnetLock)
                WaymeshLink(
                    R.drawable.wm_shield,
                    R.string.tailnet_lock,
                    nav.onNavigateToTailnetLock,
                    state.tailnetLockSubtitle,
                )
          }
        }
        item("app") {
          SectionLabel(R.string.wm_app)
          Panel(Modifier.liftIn(scene, .18f)) {
            WaymeshLink(R.drawable.wm_send, R.string.wm_taildrop, nav.transfer)
            WaymeshLink(R.drawable.wm_place, R.string.wm_places, nav.places)
            WaymeshLink(R.drawable.wm_moon, R.string.wm_appearance, nav.appearance)
            WaymeshLink(
                R.drawable.baseline_notifications_none_24,
                R.string.permission_post_notifications,
                nav.notifications,
            )
            WaymeshLink(R.drawable.wm_shield, R.string.permissions, nav.onNavigateToPermissions)
            state.managedByOrganization?.let {
              ListItemText(
                  title = stringResource(R.string.managed_by_orgName, it),
                  onClick = nav.onNavigateToManagedBy,
              )
            }
          }
        }
        item("support") {
          SectionLabel(R.string.wm_support)
          Panel(Modifier.liftIn(scene, .25f)) {
            WaymeshLink(R.drawable.wm_pulse, R.string.wm_health, nav.health)
            WaymeshLink(R.drawable.clipboard, R.string.bug_report, nav.onNavigateToBugReport)
            WaymeshLink(
                R.drawable.info,
                R.string.about_tailscale,
                nav.onNavigateToAbout,
                state.appVersion,
            )
            if (state.showUpdates)
                WaymeshLink(R.drawable.wm_update, R.string.update_title, nav.updates, state.update)
            ListItemSwitch(
                R.string.client_remote_logging_enabled,
                subtitle =
                    stringResource(
                        if (state.isMDMConfigured)
                            R.string.client_remote_logging_enabled_subtitle_mdm
                        else R.string.client_remote_logging_enabled_subtitle,
                    ),
                isOn = state.isClientRemoteLoggingEnabled,
                enabled = !state.isMDMConfigured,
                onToggle = onLoggingToggle,
            )
          }
        }
        if (state.isDebugBuild)
            item("debug") {
              SectionLabel(R.string.internal_debug_options)
              Panel { ListItemText(R.string.mdm_settings, onClick = nav.onNavigateToMDMSettings) }
            }
      }
    } else
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
          if (state.isVPNPrepared) {
            UserView(
                profile = state.user,
                isTv = isTv,
                actionState = UserActionState.NAV,
                onClick = nav.onNavigateToUserSwitcher,
            )
          }

          Lists.SectionDivider()
          ListItemText(
              R.string.dns_settings,
              subtitle = stringResource(state.dnsTitle),
              onClick = nav.onNavigateToDNSSettings,
          )

          Lists.ItemDivider()
          ListItemText(
              R.string.split_tunneling,
              subtitle = stringResource(R.string.filter_apps_allowed_to_access_tailscale),
              onClick = nav.onNavigateToSplitTunneling,
          )

          if (state.showTailnetLock) {
            Lists.ItemDivider()
            ListItemText(
                R.string.tailnet_lock,
                subtitle = state.tailnetLockSubtitle,
                onClick = nav.onNavigateToTailnetLock,
            )
          }
          if (state.showSubnetRouting) {
            Lists.ItemDivider()
            ListItemText(R.string.subnet_routing, onClick = nav.onNavigateToSubnetRouting)
          }

          Lists.ItemDivider()
          ListItemSwitch(
              R.string.client_remote_logging_enabled,
              subtitle =
                  stringResource(
                      if (state.isMDMConfigured) R.string.client_remote_logging_enabled_subtitle_mdm
                      else R.string.client_remote_logging_enabled_subtitle,
                  ),
              isOn = state.isClientRemoteLoggingEnabled,
              enabled = !state.isMDMConfigured,
              onToggle = onLoggingToggle,
          )

          state.managedByOrganization?.let {
            Lists.ItemDivider()
            ListItemText(
                title = stringResource(R.string.managed_by_orgName, it),
                onClick = nav.onNavigateToManagedBy,
            )
          }

          Lists.SectionDivider()
          ListItemText(R.string.wm_health, onClick = nav.health)

          Lists.ItemDivider()
          ListItemText(R.string.bug_report, onClick = nav.onNavigateToBugReport)

          Lists.ItemDivider()
          ListItemText(
              R.string.about_tailscale,
              subtitle = "${stringResource(id = R.string.version)} ${state.appVersion}",
              onClick = nav.onNavigateToAbout,
          )
          if (state.showUpdates) {
            Lists.ItemDivider()
            ListItemText(R.string.update_title, subtitle = state.update, onClick = nav.updates)
          }

          if (state.isDebugBuild) {
            Lists.SectionDivider()
            Lists.MutedHeader(text = stringResource(R.string.internal_debug_options))
            ListItemText(R.string.mdm_settings, onClick = nav.onNavigateToMDMSettings)
          }
        }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun SettingsPreview() {
  AppTheme {
    SettingsScreen(
        state =
            SettingsUIState(
                user = null,
                isAdmin = true,
                showAdminConsole = true,
                managedByOrganization = "Tails and Scales Inc.",
                tailnetLockSubtitle = stringResource(R.string.enabled),
                dnsTitle = R.string.using_tailscale_dns,
                isVPNPrepared = true,
                showTailnetLock = true,
                showSubnetRouting = true,
                isClientRemoteLoggingEnabled = true,
                isMDMConfigured = true,
                isDebugBuild = true,
                appVersion = "1.104.0",
            ),
        nav =
            SettingsNav(
                controls = {},
                places = {},
                appearance = {},
                notifications = {},
                health = {},
                transfer = {},
                exits = {},
                onNavigateToBugReport = {},
                onNavigateToAbout = {},
                updates = {},
                onNavigateToDNSSettings = {},
                onNavigateToSplitTunneling = {},
                onNavigateToTailnetLock = {},
                onNavigateToSubnetRouting = {},
                onNavigateToMDMSettings = {},
                onNavigateToManagedBy = {},
                onNavigateToUserSwitcher = {},
                onNavigateToPermissions = {},
                onNavigateBackHome = {},
            ),
        isTv = false,
        onLoggingToggle = {},
        openAdmin = {},
    )
  }
}
