// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.ui.view

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import com.tailscale.ipn.App
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.EverydayTools
import com.tailscale.ipn.R
import com.tailscale.ipn.allowAutomaticStart
import com.tailscale.ipn.isAnotherVpnActive
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.ShowHide
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.WaymeshLogo
import com.tailscale.ipn.ui.components.WaymeshProgress
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Permissions
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.theme.customErrorContainer
import com.tailscale.ipn.ui.theme.disabled
import com.tailscale.ipn.ui.theme.errorButton
import com.tailscale.ipn.ui.theme.errorListItem
import com.tailscale.ipn.ui.theme.exitNodeToggleButton
import com.tailscale.ipn.ui.theme.listItem
import com.tailscale.ipn.ui.theme.minTextSize
import com.tailscale.ipn.ui.theme.primaryListItem
import com.tailscale.ipn.ui.theme.secondaryButton
import com.tailscale.ipn.ui.theme.short
import com.tailscale.ipn.ui.theme.surfaceContainerListItem
import com.tailscale.ipn.ui.theme.warningButton
import com.tailscale.ipn.ui.theme.warningListItem
import com.tailscale.ipn.ui.util.AndroidTVUtil.isAndroidTV
import com.tailscale.ipn.ui.util.AutoResizingText
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.util.PeerSet
import com.tailscale.ipn.ui.util.PeerSet.Companion.FAVORITES_ID
import com.tailscale.ipn.ui.util.copyText
import com.tailscale.ipn.ui.util.itemsWithDividers
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import com.tailscale.ipn.ui.viewModel.LoginStatus
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.isConnecting
import com.tailscale.ipn.ui.viewModel.peerForAction
import com.tailscale.ipn.util.FeatureFlags

// Navigation actions for the MainView
data class MainViewNavigation(
    val onControls: () -> Unit = {},
    val onSetup: (() -> Unit)? = null,
    val onAccounts: (() -> Unit)? = null,
    val onNavigateToSettings: () -> Unit,
    val onNavigateToPeerDetails: (Tailcfg.Node) -> Unit,
    val onNavigateToExitNodes: () -> Unit,
    val onNavigateToHealth: () -> Unit,
    val onNavigateToSearch: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainView(
    loginAtUrl: (String) -> Unit,
    navigation: MainViewNavigation,
    viewModel: MainViewModel,
) {
  val currentPingDevice by viewModel.pingViewModel.peer.collectAsStateWithLifecycle()
  val healthIcon by viewModel.healthIcon.collectAsStateWithLifecycle()
  val context = LocalContext.current

  LoadingIndicator.Wrap {
    // No dynamic app bars or snackbar here. Measure the list directly
    // instead of subcomposing an entire page during the first Back frame.
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
      Column(
          modifier = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars),
          verticalArrangement = Arrangement.Center,
      ) {
        val state by viewModel.ipnState.collectAsStateWithLifecycle()
        val user by viewModel.loggedInUser.collectAsStateWithLifecycle()
        val stateVal by viewModel.stateRes.collectAsStateWithLifecycle()
        val stateStr = stringResource(id = stateVal)
        val showExitNodePicker by MDMSettings.exitNodesPicker.flow.collectAsStateWithLifecycle()
        val disableToggle by MDMSettings.forceEnabled.flow.collectAsStateWithLifecycle()
        val isToggleInProgress by viewModel.isToggleInProgress.collectAsStateWithLifecycle()
        val showKeyExpiry by viewModel.showExpiry.collectAsStateWithLifecycle()

        val hideHeader = (isAndroidTV() && state == Ipn.State.NeedsLogin)
        if (!isAndroidTV()) {
          WaymeshHeader(user, navigation, healthIcon)
        } else
            ListItem(
                colors = MaterialTheme.colorScheme.surfaceContainerListItem,
                leadingContent = {
                  if (!hideHeader) {
                    val isOn by viewModel.vpnToggleState.collectAsStateWithLifecycle()
                    TintedSwitch(
                        checked = isOn,
                        enabled =
                            !disableToggle.value &&
                                !isToggleInProgress, // Disable switch if toggle is in progress
                        onCheckedChange = { desiredState -> viewModel.toggleVpn(desiredState) },
                    )
                  }
                },
                headlineContent = {
                  user?.NetworkProfile?.tailnetNameForDisplay()?.let { domain ->
                    AutoResizingText(
                        text = domain,
                        style = MaterialTheme.typography.titleMedium.short,
                        minFontSize = MaterialTheme.typography.minTextSize,
                        overflow = TextOverflow.Ellipsis,
                    )
                  }
                },
                supportingContent = {
                  if (!hideHeader) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                      Text(text = stateStr, style = MaterialTheme.typography.bodyMedium.short)
                      healthIcon?.let {
                        Spacer(modifier = Modifier.size(4.dp))
                        IconButton(
                            onClick = { navigation.onNavigateToHealth() },
                            modifier = Modifier.size(16.dp),
                        ) {
                          Icon(
                              painterResource(id = it),
                              contentDescription = stringResource(R.string.wm_health),
                              modifier = Modifier.size(16.dp),
                              tint = MaterialTheme.colorScheme.error,
                          )
                        }
                      }
                    }
                  }
                },
                trailingContent = {
                  Box(modifier = Modifier.padding(8.dp), contentAlignment = Alignment.CenterEnd) {
                    when (user) {
                      null -> SettingsButton { navigation.onNavigateToSettings() }
                      else -> {
                        Avatar(
                            profile = user,
                            size = 36,
                            isTv = isAndroidTV(),
                            { navigation.onNavigateToSettings() },
                            isFocusable = true,
                        )
                      }
                    }
                  }
                },
            )
        when (state) {
          Ipn.State.Running -> {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(lifecycle, viewModel) { lifecycle.attachRunningVpn(viewModel) }
            // Phone notification consent is requested in context via Live connection status.
            if (isAndroidTV() || android.os.Build.VERSION.SDK_INT < 30)
                PromptForMissingPermissions(viewModel)

            if (showKeyExpiry) {
              val netmap by viewModel.netmap.collectAsStateWithLifecycle()
              netmap?.let { ExpiryNotification(netmap = it, action = viewModel::startBrowserLogin) }
            }
            if (isAndroidTV() && showExitNodePicker.value == ShowHide.Show) {
              ExitNodeStatus(
                  navAction = navigation.onNavigateToExitNodes,
                  viewModel = viewModel,
              )
            }
            val pending by viewModel.pendingTaildrop.pendingItems.collectAsStateWithLifecycle()
            if (pending.isNotEmpty()) {
              TaildropBannerView(viewModel = viewModel.pendingTaildrop)
            }
            if (!isAndroidTV())
                WaymeshHome(
                    viewModel,
                    navigation,
                    showExitNodePicker.value == ShowHide.Show,
                    !disableToggle.value && !isToggleInProgress,
                    stateStr,
                )
            else
                PeerList(
                    viewModel = viewModel,
                    onNavigateToPeerDetails = navigation.onNavigateToPeerDetails,
                    onSearchBarClick = navigation.onNavigateToSearch,
                )
          }
          Ipn.State.NoState,
          Ipn.State.Starting -> {
            val stalled by viewModel.startStalled.collectAsStateWithLifecycle()
            val prefs by viewModel.prefs.collectAsStateWithLifecycle()
            StartingView(
                connecting = state.isConnecting(prefs?.WantRunning == true),
                stalled = stalled,
                onHealth = navigation.onNavigateToHealth,
                onDisconnect =
                    if (disableToggle.value) null
                    else {
                      { viewModel.toggleVpn(false) }
                    },
            )
          }
          else -> {
            val isPrepared by viewModel.isVpnPrepared.collectAsStateWithLifecycle()
            val self by viewModel.selfNode.collectAsStateWithLifecycle()
            val current = viewModel.currentProfile.collectAsStateWithLifecycle().value
            if (current == null || current.state != state) {
              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                WaymeshProgress(Modifier.size(58.dp))
              }
              return@Column
            }
            ConnectView(
                state,
                isPrepared,
                // If Tailscale is stopping, don't automatically restart; wait for user to take
                // action (eg, if the user connected to another VPN).
                isAndroidTV() && state != Ipn.State.Stopping,
                current.user,
                current.needsLogin,
                { if (viewModel.isCurrent(current)) viewModel.toggleVpn(desiredState = true) },
                { if (viewModel.isCurrent(current)) viewModel.startBrowserLogin() },
                loginAtUrl,
                self,
                {
                  if (
                      current.matches(viewModel.ipnState.value, viewModel.selfNode.value) &&
                          !context.isAnotherVpnActive()
                  )
                      viewModel.showVPNPermissionLauncherIfUnauthorized()
                },
                loginStatus = viewModel.browserLogin.state.collectAsStateWithLifecycle().value,
                onSetup = navigation.onSetup,
            )
          }
        }
      }
      currentPingDevice?.let { _ ->
        ModalBottomSheet(
            onDismissRequest = { viewModel.onPingDismissal() },
            sheetState =
                rememberModalBottomSheetState(
                    skipPartiallyExpanded = true,
                ),
        ) {
          PingView(model = viewModel.pingViewModel)
        }
      }
      val showPendingSheet by
          viewModel.pendingTaildrop.isPresentingPendingItemsList.collectAsStateWithLifecycle()
      if (showPendingSheet) {
        ModalBottomSheet(
            onDismissRequest = {
              viewModel.pendingTaildrop.isPresentingPendingItemsList.value = false
            },
        ) {
          InlineShareListSheet(viewModel = viewModel.pendingTaildrop)
        }
      }
    }
  }
}

@Composable
fun TaildropDirectoryPickerPrompt() {
  val openUrl = rememberUrlOpener()
  Column(
      verticalArrangement = Arrangement.spacedBy(8.dp),
      horizontalAlignment = Alignment.Start,
  ) {
    Text(text = stringResource(id = R.string.taildrop_directory_picker_body))
    Text(
        text = stringResource(id = R.string.taildrop_directory_picker_info),
        modifier = Modifier.clickable { openUrl(Links.TAILDROP_KB_URL) },
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
    )
  }
}

@Preview(showBackground = true)
@Composable
private fun TaildropDirectoryPickerPromptPreview() {
  TaildropDirectoryPickerPrompt()
}

// Check once on resume. A stop can detach the tunnel before the engine leaves Running.
// Return false when setup should offer an explicit Connect instead.
internal suspend fun Lifecycle.attachRunningVpn(
    viewModel: MainViewModel,
    app: App = App.get(),
    tools: EverydayTools = Everyday,
): Boolean = withResumed {
  if (viewModel.ipnState.value != Ipn.State.Running) return@withResumed false
  if (
      viewModel.isVpnActive.value || viewModel.isToggleInProgress.value || app.tunnelRequested.value
  )
      return@withResumed true
  if (
      viewModel.isVpnPrepared.value &&
          allowAutomaticStart(tools.held(), tools.deadline(), 0) &&
          !app.isAnotherVpnActive()
  ) {
    // The service rechecks the hold and pause on delivery.
    if (app.startAutomaticVPN()) return@withResumed true
    app.notifyVpnFailure(R.string.title_connection_failed)
  }
  // Sign-in is done but no tunnel start will replace its foreground service.
  app.awaitingBrowser.value = false
  false
}

internal fun showExitNodeAction(state: NodeState, forcedExitNodeId: String?): Boolean =
    when (state) {
      NodeState.NONE,
      NodeState.OFFLINE_MDM -> false
      // Stopping this device from advertising is independent of the forced remote exit.
      NodeState.RUNNING_AS_EXIT_NODE -> true
      else -> forcedExitNodeId == null
    }

@Composable
private fun ExitNodeStatus(navAction: () -> Unit, viewModel: MainViewModel) {
  val nodeState by viewModel.nodeState.collectAsStateWithLifecycle()
  val forcedExitNodeId by MDMSettings.exitNodeID.flow.collectAsStateWithLifecycle()
  val maybePrefs by viewModel.prefs.collectAsStateWithLifecycle()
  val netmap by viewModel.netmap.collectAsStateWithLifecycle()
  val managedByOrganization by viewModel.managedByOrganization.collectAsStateWithLifecycle()
  // There's nothing to render if we haven't loaded the prefs yet
  val prefs = maybePrefs ?: return
  // The activeExitNode is the source of truth.  The selectedExitNode is only relevant if we
  // don't have an active node.
  val chosenExitNodeId = prefs.activeExitNodeID ?: prefs.selectedExitNodeID
  val exitNodePeer = chosenExitNodeId?.let { id -> netmap?.Peers?.find { it.StableID == id } }
  val name = exitNodePeer?.exitNodeName

  Box(
      modifier =
          Modifier.fillMaxWidth().background(color = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    if (nodeState == NodeState.OFFLINE_MDM) {
      Box(
          modifier =
              Modifier.padding(start = 16.dp, end = 16.dp, top = 56.dp, bottom = 16.dp)
                  .clip(shape = RoundedCornerShape(10.dp, 10.dp, 10.dp, 10.dp))
                  .background(MaterialTheme.colorScheme.customErrorContainer)
                  .fillMaxWidth()
                  .align(Alignment.TopCenter),
      ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 36.dp, bottom = 16.dp),
        ) {
          Text(
              text =
                  managedByOrganization.value?.let {
                    stringResource(R.string.exit_node_offline_mdm_orgname, it)
                  } ?: stringResource(R.string.exit_node_offline_mdm),
              style = MaterialTheme.typography.bodyMedium,
              color = Color.White,
          )
        }
      }
    }
    Box(
        modifier =
            Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp)
                .clip(shape = RoundedCornerShape(10.dp, 10.dp, 10.dp, 10.dp))
                .fillMaxWidth(),
    ) {
      ListItem(
          modifier = Modifier.clickable { navAction() },
          colors =
              when (nodeState) {
                NodeState.ACTIVE_AND_RUNNING -> MaterialTheme.colorScheme.primaryListItem
                NodeState.ACTIVE_NOT_RUNNING -> MaterialTheme.colorScheme.listItem
                NodeState.RUNNING_AS_EXIT_NODE -> MaterialTheme.colorScheme.warningListItem
                NodeState.OFFLINE_ENABLED -> MaterialTheme.colorScheme.errorListItem
                NodeState.OFFLINE_DISABLED -> MaterialTheme.colorScheme.errorListItem
                NodeState.OFFLINE_MDM -> MaterialTheme.colorScheme.errorListItem
                else -> ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
              },
          overlineContent = {
            Text(
                text =
                    if (
                        nodeState == NodeState.OFFLINE_ENABLED ||
                            nodeState == NodeState.OFFLINE_DISABLED ||
                            nodeState == NodeState.OFFLINE_MDM
                    )
                        stringResource(R.string.exit_node_offline)
                    else stringResource(R.string.exit_node),
                style = MaterialTheme.typography.bodySmall,
            )
          },
          headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                  text =
                      when (nodeState) {
                        NodeState.NONE -> stringResource(id = R.string.none)
                        NodeState.WAITING -> stringResource(R.string.wm_exit_waiting)
                        NodeState.RUNNING_AS_EXIT_NODE ->
                            stringResource(id = R.string.running_exit_node)
                        else -> name ?: stringResource(R.string.wm_exit_unavailable)
                      },
                  style = MaterialTheme.typography.bodyMedium,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
              )
              Icon(
                  imageVector = Icons.Outlined.ArrowDropDown,
                  contentDescription = null,
                  tint =
                      if (nodeState == NodeState.NONE || nodeState == NodeState.WAITING)
                          MaterialTheme.colorScheme.onSurfaceVariant
                      else LocalContentColor.current,
              )
            }
          },
          trailingContent = {
            if (showExitNodeAction(nodeState, forcedExitNodeId.value)) {
              Button(
                  colors =
                      when (nodeState) {
                        NodeState.OFFLINE_ENABLED -> MaterialTheme.colorScheme.errorButton
                        NodeState.OFFLINE_DISABLED -> MaterialTheme.colorScheme.errorButton
                        NodeState.RUNNING_AS_EXIT_NODE -> MaterialTheme.colorScheme.warningButton
                        NodeState.ACTIVE_NOT_RUNNING ->
                            MaterialTheme.colorScheme.exitNodeToggleButton
                        else -> MaterialTheme.colorScheme.secondaryButton
                      },
                  onClick = {
                    if (nodeState == NodeState.RUNNING_AS_EXIT_NODE)
                        viewModel.setRunningExitNode(false)
                    else viewModel.toggleExitNode()
                  },
              ) {
                Text(
                    when (nodeState) {
                      NodeState.OFFLINE_DISABLED -> stringResource(id = R.string.enable)
                      NodeState.ACTIVE_NOT_RUNNING -> stringResource(id = R.string.enable)
                      NodeState.RUNNING_AS_EXIT_NODE -> stringResource(id = R.string.stop)
                      else -> stringResource(id = R.string.disable)
                    },
                )
              }
            }
          },
      )
    }
  }
}

@Composable
private fun SettingsButton(action: () -> Unit) {
  IconButton(modifier = Modifier.size(24.dp), onClick = { action() }) {
    Icon(
        Icons.Outlined.Settings,
        contentDescription = stringResource(R.string.settings_title),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun StartingView(
    connecting: Boolean,
    stalled: Boolean,
    onHealth: () -> Unit,
    onDisconnect: (() -> Unit)?,
) {
  Column(
      modifier =
          Modifier.fillMaxSize()
              .navigationBarsPadding()
              .verticalScroll(rememberScrollState())
              .padding(24.dp),
      verticalArrangement = Arrangement.Center,
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    // The ring redraws on every frame. Do not keep it running for an endless wait.
    WaymeshProgress(Modifier.size(58.dp), animate = !stalled)
    // Without a state from the engine there is no connection attempt to describe or stop.
    if (!connecting && !stalled) return@Column
    Spacer(Modifier.height(20.dp))
    Text(
        stringResource(if (connecting && stalled) R.string.starting_stalled else R.string.starting),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
    )
    if (!stalled) return@Column
    if (connecting) {
      Spacer(Modifier.height(8.dp))
      Text(
          stringResource(R.string.starting_stalled_detail),
          Modifier.widthIn(max = 330.dp),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
      )
    }
    Spacer(Modifier.height(24.dp))
    FilledTonalButton(onClick = onHealth) { Text(stringResource(R.string.wm_health)) }
    if (connecting && onDisconnect != null)
        TextButton(onClick = onDisconnect) { Text(stringResource(R.string.disconnect)) }
  }
}

@Composable
fun ConnectView(
    state: Ipn.State,
    isPrepared: Boolean,
    shouldStartAutomatically: Boolean,
    user: IpnLocal.LoginProfile?,
    needsLogin: Boolean,
    connectAction: () -> Unit,
    loginAction: () -> Unit,
    loginAtUrlAction: (String) -> Unit,
    selfNode: Tailcfg.Node?,
    showVPNPermissionLauncher: () -> Unit,
    loginStatus: LoginStatus = LoginStatus.Idle,
    onSetup: (() -> Unit)? = null,
) {
  if (!isAndroidTV() && state == Ipn.State.NeedsMachineAuth) {
    ApprovalLanding(selfNode, loginAtUrlAction)
    return
  }
  if (!isAndroidTV()) {
    ConnectionLanding(
        isPrepared,
        needsLogin,
        loginStatus,
        connectAction,
        loginAction,
        onSetup,
    )
    return
  }
  LaunchedEffect(isPrepared) {
    if (!isPrepared && shouldStartAutomatically) {
      showVPNPermissionLauncher()
    }
  }

  Row(
      horizontalArrangement = Arrangement.Center,
      modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth(),
    ) {
      Column(
          modifier = Modifier.padding(8.dp).fillMaxWidth(0.7f).fillMaxHeight(),
          verticalArrangement =
              Arrangement.spacedBy(
                  8.dp,
                  alignment = Alignment.CenterVertically,
              ),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        if (!isPrepared) {
          WaymeshLogo(Modifier.size(50.dp))
          Spacer(modifier = Modifier.size(1.dp))
          Text(
              text = stringResource(id = R.string.welcome_to_tailscale),
              style = MaterialTheme.typography.titleMedium,
              textAlign = TextAlign.Center,
          )
          Text(
              stringResource(R.string.give_permissions),
              style = MaterialTheme.typography.titleSmall,
              textAlign = TextAlign.Center,
          )
          Spacer(modifier = Modifier.size(1.dp))
          PrimaryActionButton(onClick = connectAction) {
            Text(
                text = stringResource(id = R.string.connect),
                fontSize = MaterialTheme.typography.titleMedium.fontSize,
            )
          }
        } else if (state == Ipn.State.NeedsMachineAuth) {
          Icon(
              modifier = Modifier.size(40.dp),
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
          )
          Text(
              text = stringResource(id = R.string.machine_auth_required),
              style = MaterialTheme.typography.titleMedium,
              textAlign = TextAlign.Center,
          )
          Text(
              text = stringResource(id = R.string.machine_auth_explainer),
              style = MaterialTheme.typography.bodyMedium,
              textAlign = TextAlign.Center,
          )
          Spacer(modifier = Modifier.size(1.dp))

          val prefs by Notifier.prefs.collectAsStateWithLifecycle()
          if (canOpenAdminConsole(prefs) && selfNode != null) {
            PrimaryActionButton(onClick = { loginAtUrlAction(selfNode.nodeAdminUrl) }) {
              Text(
                  text = stringResource(id = R.string.open_admin_console),
                  fontSize = MaterialTheme.typography.titleMedium.fontSize,
              )
            }
          }
        } else if (!needsLogin) {
          Icon(
              painter = painterResource(id = R.drawable.power),
              contentDescription = null,
              modifier = Modifier.size(40.dp),
              tint = MaterialTheme.colorScheme.disabled,
          )
          Text(
              text = stringResource(id = R.string.not_connected),
              fontSize = MaterialTheme.typography.titleMedium.fontSize,
              fontWeight = FontWeight.SemiBold,
              textAlign = TextAlign.Center,
              fontFamily = MaterialTheme.typography.titleMedium.fontFamily,
          )
          val name = user?.NetworkProfile?.tailnetNameForDisplay()
          if (!name.isNullOrBlank()) {
            Text(
                buildAnnotatedString {
                  append(stringResource(id = R.string.connect_to_tailnet_prefix))
                  pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                  append(name)
                  pop()
                  append(stringResource(id = R.string.connect_to_tailnet_suffix))
                },
                fontSize = MaterialTheme.typography.titleMedium.fontSize,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
            )
          }
          Spacer(modifier = Modifier.size(1.dp))
          PrimaryActionButton(onClick = connectAction) {
            Text(
                text = stringResource(id = R.string.connect),
                fontSize = MaterialTheme.typography.titleMedium.fontSize,
            )
          }
        } else {
          WaymeshLogo(Modifier.size(50.dp))
          Spacer(modifier = Modifier.size(1.dp))
          Text(
              text = stringResource(id = R.string.welcome_to_tailscale),
              style = MaterialTheme.typography.titleMedium,
              textAlign = TextAlign.Center,
          )
          Text(
              stringResource(R.string.login_to_join_your_tailnet),
              style = MaterialTheme.typography.titleSmall,
              textAlign = TextAlign.Center,
          )
          Spacer(modifier = Modifier.size(1.dp))
          val message = loginMessage(loginStatus)
          if (message != null) {
            Text(
                text = message,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color =
                    if (loginStatus == LoginStatus.Delayed)
                        MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
          }
          val waiting = loginStatus == LoginStatus.Waiting
          PrimaryActionButton(onClick = loginAction, enabled = !waiting) {
            val label =
                when {
                  waiting -> R.string.login_waiting
                  message != null -> R.string.try_again
                  else -> R.string.log_in
                }
            Text(
                text = stringResource(label),
                fontSize = MaterialTheme.typography.titleMedium.fontSize,
            )
          }
        }
      }
    }
  }
}

@Preview(showBackground = true)
@Composable
private fun ConnectViewPreview() {
  var isPrepared by remember { mutableStateOf(false) }
  var showUser by remember { mutableStateOf(false) }
  var showNode by remember { mutableStateOf(false) }
  var showState by remember { mutableStateOf(false) }
  var state by remember { mutableStateOf(Ipn.State.NoState) }
  val user =
      IpnLocal.LoginProfile(
          ID = "id",
          Name = "name",
          Key = "key",
          UserProfile = Tailcfg.UserProfile(ID = -1),
          NetworkProfile = null,
          LocalUserID = "id",
          ControlURL = null,
      )

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.horizontalScroll(rememberScrollState()),
    ) {
      Button(onClick = { isPrepared = !isPrepared }) { Text("Prepared: $isPrepared") }
      Button(onClick = { showState = true }) {
        Text("State: $state")
        DropdownMenu(expanded = showState, onDismissRequest = { showState = false }) {
          Ipn.State.entries.forEach { entry ->
            DropdownMenuItem(text = { Text("$entry") }, onClick = { state = entry })
          }
        }
      }
      Button(onClick = { showUser = !showUser }) { Text("User: $showUser") }
      Button(onClick = { showNode = !showNode }) { Text("Node: $showNode") }
    }

    ConnectView(
        state = state,
        isPrepared = isPrepared,
        shouldStartAutomatically = false,
        user = if (showUser) user else null,
        needsLogin = state == Ipn.State.NeedsLogin || !showUser,
        connectAction = {},
        loginAction = {},
        loginAtUrlAction = {},
        selfNode = if (showNode) Tailcfg.Node() else null,
        showVPNPermissionLauncher = {},
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PeerList(
    viewModel: MainViewModel,
    onNavigateToPeerDetails: (Tailcfg.Node) -> Unit,
    onSearchBarClick: () -> Unit,
) {
  val searchTermStr by viewModel.searchTerm.collectAsStateWithLifecycle()
  val self by viewModel.selfNode.collectAsStateWithLifecycle()
  val selfId = self?.StableID
  val peerList =
      if (searchTermStr.isBlank())
          viewModel.homeDevices
              .collectAsStateWithLifecycle()
              .value
              .takeIf { it.selfId == selfId }
              ?.groups
              .orEmpty()
      else
          viewModel.searchViewPeers.collectAsStateWithLifecycle().value?.groupsFor(selfId).orEmpty()
  val expandedPeer by viewModel.expandedMenuPeer.collectAsStateWithLifecycle()
  val showNoResults = searchTermStr.isNotEmpty() && peerList.isEmpty()

  // Restrict search to devices running API 33+ (see https://github.com/tailscale/corp/issues/27375)
  val enableSearch = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

  Column(modifier = Modifier.fillMaxSize()) {
    if (enableSearch && FeatureFlags.isEnabled("enable_new_search")) Search(onSearchBarClick)

    // Peers display
    LazyColumn(
        modifier =
            Modifier.fillMaxWidth()
                .weight(1f) // LazyColumn gets the remaining vertical space
                .background(color = MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
      // Handle case when no results are found
      if (showNoResults) {
        item {
          Spacer(
              Modifier.height(16.dp)
                  .fillMaxSize()
                  .focusable(false)
                  .background(color = MaterialTheme.colorScheme.surface),
          )
          Lists.LargeTitle(
              stringResource(id = R.string.no_results),
              bottomPadding = 8.dp,
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.Light,
          )
        }
      }

      // Iterate over peer sets to display them
      peerList.forEachIndexed { idx, peerSet ->
        if (idx != 0) {
          item(key = "user_divider_${peerSet.id}") { Lists.ItemDivider() }
        }
        item { NodesSectionHeader(peerSet = peerSet) }
        itemsWithDividers(peerSet.nodes, key = { it.StableID }) { peer ->
          ListItem(
              modifier =
                  Modifier.combinedClickable(
                      onClick = {
                        viewModel.peerForAction(selfId, peer.StableID)?.let(onNavigateToPeerDetails)
                      },
                      onLongClick = {
                        viewModel.peerForAction(selfId, peer.StableID)?.let {
                          viewModel.expandedMenuPeer.set(it)
                        }
                      },
                  ),
              colors = MaterialTheme.colorScheme.listItem,
              headlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Box(
                      modifier =
                          Modifier.padding(top = 2.dp)
                              .size(10.dp)
                              .background(
                                  color = peer.connectedColor(selfId),
                                  shape = RoundedCornerShape(percent = 50),
                              ),
                  )
                  Text(
                      text = peer.displayName,
                      style = MaterialTheme.typography.titleMedium,
                  )
                  if (expandedPeer?.StableID == peer.StableID) {
                    val netmap by viewModel.netmap.collectAsStateWithLifecycle()
                    DeviceDropdownMenu(
                        viewModel,
                        peer,
                        netmap,
                    )
                  }
                }
              },
              supportingContent = {
                Text(
                    text = peer.Addresses?.firstOrNull()?.substringBefore('/').orEmpty(),
                    style =
                        MaterialTheme.typography.bodyMedium.copy(
                            lineHeight = MaterialTheme.typography.titleMedium.lineHeight,
                        ),
                )
              },
          )
        }
      }
    }
  }
}

@Composable
fun DeviceDropdownMenu(
    viewModel: MainViewModel,
    peer: Tailcfg.Node,
    netmap: Netmap.NetworkMap?,
) {
  val favorites by viewModel.favorites.collectAsStateWithLifecycle()
  val isFavorite = favorites?.isFavoriteDevice(peer.StableID) == true

  DropdownMenu(
      expanded = true,
      onDismissRequest = viewModel::hidePeerDropdownMenu,
  ) {
    netmap?.let { netMap ->
      if (!peer.isSelfNode(netMap)) {
        DropdownMenuItem(
            leadingIcon = {
              Icon(
                  painter = painterResource(R.drawable.sensors_24),
                  contentDescription = null,
              )
            },
            text = { Text(text = stringResource(R.string.ping)) },
            onClick = {
              viewModel.hidePeerDropdownMenu()
              viewModel.startPing(peer)
            },
        )
      }
    }
    CopyMenuItem(viewModel, R.string.copy_magic_dns_address, peer.magicDNSAddress)
    CopyMenuItem(viewModel, R.string.copy_ipv4_address, peer.primaryIPv4Address)
    CopyMenuItem(viewModel, R.string.copy_ipv6_address, peer.primaryIPv6Address)

    HorizontalDivider()

    DropdownMenuItem(
        leadingIcon = {
          Icon(
              painter = painterResource(if (isFavorite) R.drawable.unpin_24 else R.drawable.pin_24),
              contentDescription = null,
          )
        },
        text = {
          Text(
              text = stringResource(if (isFavorite) R.string.unpin_device else R.string.pin_device),
          )
        },
        onClick = {
          viewModel.togglePin(peer)
          viewModel.hidePeerDropdownMenu()
        },
    )
  }
}

@Composable
private fun CopyMenuItem(viewModel: MainViewModel, @StringRes label: Int, address: String?) {
  if (address == null) return
  val context = LocalContext.current
  DropdownMenuItem(
      leadingIcon = { Icon(painterResource(R.drawable.clipboard), contentDescription = null) },
      text = { Text(stringResource(label)) },
      onClick = {
        context.copyText(address)
        viewModel.hidePeerDropdownMenu()
      },
  )
}

@Composable
fun PeerSet.sectionTitle(): String =
    if (isFavorite) stringResource(id = R.string.pinned_devices)
    else title ?: stringResource(id = R.string.unknown_user)

@Composable
fun NodesSectionHeader(peerSet: PeerSet) {
  Spacer(Modifier.height(16.dp).fillMaxSize().background(color = MaterialTheme.colorScheme.surface))
  Lists.LargeTitle(
      peerSet.sectionTitle(),
      bottomPadding = 8.dp,
      focusable = isAndroidTV(),
      style = MaterialTheme.typography.titleLarge,
      fontWeight = FontWeight.SemiBold,
      leadingIcon =
          if (peerSet.isFavorite) {
            {
              Icon(
                  painter = painterResource(R.drawable.pin_24),
                  contentDescription = null,
                  modifier = Modifier.size(16.dp),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          } else null,
  )
}

@Preview(showBackground = true)
@Composable
private fun NodesSectionHeaderPreview() {
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    NodesSectionHeader(peerSet = PeerSet(FAVORITES_ID, null, nodes = emptyList()))
    NodesSectionHeader(peerSet = PeerSet(1, "Thing", nodes = emptyList()))
  }
}

@Composable
fun ExpiryNotification(netmap: Netmap.NetworkMap, action: () -> Unit = {}) {
  Box(modifier = Modifier.background(color = MaterialTheme.colorScheme.surfaceContainer)) {
    Box(
        modifier =
            Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
                .clip(shape = RoundedCornerShape(10.dp, 10.dp, 10.dp, 10.dp))
                .fillMaxWidth(),
    ) {
      ListItem(
          modifier = Modifier.clickable { action() },
          colors = MaterialTheme.colorScheme.warningListItem,
          headlineContent = {
            Text(
                netmap.SelfNode.expiryLabel(),
                style = MaterialTheme.typography.titleMedium,
            )
          },
          supportingContent = {
            Text(
                stringResource(id = R.string.keyExpiryExplainer),
                style = MaterialTheme.typography.bodyMedium,
            )
          },
      )
    }
  }
}

@Composable
fun PromptForMissingPermissions(viewModel: MainViewModel) {
  if (viewModel.skipPromptsForAuthKeyLogin()) {
    return
  }
  Permissions.prompt.firstOrNull()?.let { (permission, request, skip) ->
    androidx.compose.material3.AlertDialog(
        onDismissRequest = skip,
        title = { Text(stringResource(permission.title)) },
        text = { Text(stringResource(permission.description)) },
        confirmButton = {
          androidx.compose.material3.TextButton(onClick = request) {
            Text(stringResource(R.string._continue))
          }
        },
        dismissButton = {
          androidx.compose.material3.TextButton(onClick = skip) {
            Text(stringResource(R.string.wm_not_now))
          }
        },
    )
  }
}

@Composable
fun Search(
    onSearchBarClick: () -> Unit, // Callback for navigating to SearchView
    backgroundColor: Color = MaterialTheme.colorScheme.background, // Default background color
) {
  Box(
      modifier =
          Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(top = 8.dp),
  ) {
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 16.dp)
                .height(56.dp)
                .clip(MaterialTheme.shapes.extraLarge) // Rounded corners for search bar
                .background(backgroundColor) // Search bar background
                .clickable(onClick = onSearchBarClick)
                .padding(horizontal = 16.dp), // Internal padding
    ) {
      Row(
          verticalAlignment = Alignment.CenterVertically, // Ensure icon aligns with text
          modifier = Modifier.fillMaxSize(),
      ) {
        // Leading Icon
        Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 0.dp), // Optional start padding for alignment
        )
        Spacer(modifier = Modifier.width(4.dp))
        // Placeholder Text
        Text(
            text = stringResource(R.string.search_ellipsis),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f), // Ensure text takes up remaining space
        )
      }
    }
  }
}
