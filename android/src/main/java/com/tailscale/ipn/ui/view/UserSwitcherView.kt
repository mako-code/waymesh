// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.Links
import com.tailscale.ipn.ui.components.DropdownMenuItem
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.components.ListItemText
import com.tailscale.ipn.ui.dataSource.IncompleteProfileSwitch
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSource
import com.tailscale.ipn.ui.dataSource.SwitchedProfileVpnFailure
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSource
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.viewModel.AccountProfiles
import com.tailscale.ipn.ui.viewModel.UserSwitcherNav
import com.tailscale.ipn.ui.viewModel.UserSwitcherViewModel
import com.tailscale.ipn.ui.viewModel.UserSwitcherViewModelFactory
import kotlin.Boolean

@Composable
fun UserSwitcherView(
    userSwitcherNav: UserSwitcherNav,
    dataSource: UserSwitcherDataSource,
    loginActions: LoginActionsDataSource,
) {
  val context = LocalContext.current

  val factory =
      remember(dataSource, loginActions) { UserSwitcherViewModelFactory(dataSource, loginActions) }
  val userSwitcherViewModel: UserSwitcherViewModel = viewModel(factory = factory)

  val profiles by userSwitcherViewModel.profiles.collectAsStateWithLifecycle()
  val loaded = profiles as? AccountProfiles.Ready
  val currentProfileId = loaded?.current?.ID
  val netmapState by userSwitcherViewModel.netmap.collectAsStateWithLifecycle()
  val showErrorDialog by userSwitcherViewModel.errorDialog.collectAsStateWithLifecycle()
  val managed by MDMSettings.isMDMConfiguredFlow.collectAsStateWithLifecycle()

  var switchError by rememberSaveable { mutableStateOf<Int?>(null) }
  var showDeleteDialog by remember(currentProfileId) { mutableStateOf(false) }
  var removeId by rememberSaveable(managed, currentProfileId) { mutableStateOf<String?>(null) }
  val capabilityIsOwner = "https://tailscale.com/cap/is-owner"
  val isOwner = netmapState?.hasCap(capabilityIsOwner) == true

  var menuExpanded by remember { mutableStateOf(false) }
  val launchFailure = rememberLaunchFailure()
  val openLink = { url: String ->
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
        .onFailure { launchFailure() }
    Unit
  }

  val nextUserId by userSwitcherViewModel.switchingTo.collectAsStateWithLifecycle()

  UserSwitcherScreen(
      state =
          UserSwitcherUIState(
              showHeaderMenu = menuExpanded,
              showErrorDialog = showErrorDialog,
              profiles = profiles,
              nextUserId = nextUserId,
              canRemove = !managed,
          ),
      retry = userSwitcherViewModel::loadProfiles,
      toggleHeaderMenu = { menuExpanded = it },
      switchProfile = { profile ->
        userSwitcherViewModel.switchProfile(profile) { result ->
          when (val error = result.exceptionOrNull()) {
            null -> userSwitcherNav.onNavigateHome()
            is IncompleteProfileSwitch -> switchError = R.string.account_switched_incomplete
            is SwitchedProfileVpnFailure ->
                switchError =
                    if (error.reconnect) R.string.account_switched_reconnect_failed
                    else R.string.account_switched_pause_failed
            else -> userSwitcherViewModel.showErrorDialog(ErrorDialogType.SWITCH_USER_FAILED)
          }
        }
      },
      addProfile = {
        userSwitcherViewModel.addProfile { result ->
          if (result.isFailure) {
            userSwitcherViewModel.showErrorDialog(ErrorDialogType.ADD_PROFILE_FAILED)
          }
        }
      },
      logout = {
        userSwitcherViewModel.logout { result ->
          result
              .onSuccess { userSwitcherNav.onNavigateHome() }
              .onFailure { userSwitcherViewModel.showErrorDialog(ErrorDialogType.LOGOUT_FAILED) }
        }
      },
      login = { userSwitcherViewModel.login() },
      showDeleteDialog = { showDeleteDialog = true },
      removeProfile = { removeId = it.ID },
      nav = userSwitcherNav,
      isTv = AndroidTVUtil.isAndroidTV(),
  )

  // Show the error overlay if need be
  showErrorDialog?.let {
    ErrorDialog(type = it, action = { userSwitcherViewModel.clearErrorDialog() })
  }
  switchError?.let { ErrorDialog(message = it, onDismiss = { switchError = null }) }

  // Removing the current account would disconnect it, so close if it becomes current.
  loaded
      ?.takeUnless { managed }
      ?.users
      ?.find { it.ID == removeId && it.ID != currentProfileId }
      ?.let { profile ->
        AlertDialog(
            onDismissRequest = { removeId = null },
            title = { Text(stringResource(R.string.remove_account_title)) },
            text = { Text(stringResource(R.string.remove_account_confirm, accountName(profile))) },
            confirmButton = {
              TextButton(
                  onClick = {
                    removeId = null
                    userSwitcherViewModel.deleteProfile(profile) { result ->
                      if (result.isFailure)
                          userSwitcherViewModel.showErrorDialog(
                              ErrorDialogType.REMOVE_ACCOUNT_FAILED,
                          )
                    }
                  },
              ) {
                Text(
                    stringResource(R.string.remove_account),
                    color = MaterialTheme.colorScheme.error,
                )
              }
            },
            dismissButton = {
              TextButton(onClick = { removeId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
      }

  if (showDeleteDialog) {
    AlertDialog(
        onDismissRequest = { showDeleteDialog = false },
        title = { Text(text = stringResource(R.string.delete_tailnet)) },
        text = {
          if (isOwner) {
            OwnerDeleteDialogText(openLink)
          } else {
            Text(stringResource(R.string.request_deletion_nonowner))
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                showDeleteDialog = false
                openLink(Links.SUPPORT_URL)
              },
          ) {
            Text(text = stringResource(R.string.contact_support))
          }
        },
        dismissButton = {
          TextButton(onClick = { showDeleteDialog = false }) {
            Text(text = stringResource(R.string.cancel))
          }
        },
    )
  }
}

@Composable
private fun FusMenu(
    onDismiss: () -> Unit,
    onCustomClick: () -> Unit,
    onAuthKeyClick: () -> Unit,
) {
  DropdownMenu(
      expanded = true,
      onDismissRequest = onDismiss,
      modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainer),
  ) {
    DropdownMenuItem(
        onClick = onCustomClick,
        text = stringResource(id = R.string.custom_control_menu),
    )
    DropdownMenuItem(
        onClick = onAuthKeyClick,
        text = stringResource(id = R.string.auth_key_menu),
    )
  }
}

@Composable
private fun OwnerDeleteDialogText(openLink: (String) -> Unit) {
  val part1 = stringResource(R.string.request_deletion_owner_part1)
  val part2a = stringResource(R.string.request_deletion_owner_part2a)
  val part2b = stringResource(R.string.request_deletion_owner_part2b)
  val linkText = stringResource(R.string.request_deletion_owner_link)

  val annotatedText = buildAnnotatedString {
    append("$part1 ")

    pushLink(LinkAnnotation.Clickable("settings") { openLink(Links.DELETE_ACCOUNT_URL) })
    withStyle(style = SpanStyle(color = MaterialTheme.colorScheme.primary)) { append(linkText) }
    pop()

    append(" $part2a\n\n") // newline after "Delete tailnet."
    append(part2b)
  }

  Text(
      text = annotatedText,
      style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
  )
}

private data class UserSwitcherUIState(
    val showHeaderMenu: Boolean,
    val showErrorDialog: ErrorDialogType?,
    val profiles: AccountProfiles,
    val nextUserId: String?,
    val canRemove: Boolean,
)

@Composable
private fun UserSwitcherScreen(
    state: UserSwitcherUIState,
    retry: () -> Unit,
    toggleHeaderMenu: (Boolean) -> Unit,
    switchProfile: (IpnLocal.LoginProfile) -> Unit,
    addProfile: () -> Unit,
    logout: () -> Unit,
    login: () -> Unit,
    showDeleteDialog: () -> Unit,
    removeProfile: (IpnLocal.LoginProfile) -> Unit,
    nav: UserSwitcherNav,
    isTv: Boolean,
) {
  val profiles = state.profiles as? AccountProfiles.Ready
  Scaffold(
      topBar = {
        Header(
            R.string.accounts,
            onBack = nav.backToSettings,
            isTv = isTv,
            actions = {
              if (isTv && profiles != null)
                  Row {
                    if (state.showHeaderMenu) {
                      FusMenu(
                          onDismiss = { toggleHeaderMenu(false) },
                          onCustomClick = {
                            toggleHeaderMenu(false)
                            nav.onNavigateCustomControl()
                          },
                          onAuthKeyClick = {
                            toggleHeaderMenu(false)
                            nav.onNavigateToAuthKey()
                          },
                      )
                    }
                    IconButton(onClick = { toggleHeaderMenu(!state.showHeaderMenu) }) {
                      Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
                    }
                  }
            },
        )
      },
  ) { innerPadding ->
    Column(
        modifier = Modifier.padding(innerPadding).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (profiles == null) {
        if (state.profiles == AccountProfiles.Failed) {
          Text(stringResource(R.string.accounts_load_failed), Modifier.padding(16.dp))
          TextButton(onClick = retry, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(R.string.try_again))
          }
        } else LinearProgressIndicator(Modifier.fillMaxWidth())
        return@Column
      }
      val users = profiles.users
      val currentUser = profiles.loggedInUser
      LazyColumn(Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp)) {
        if (!isTv && users.isNotEmpty())
            item {
              Text(
                  stringResource(R.string.wm_accounts_help),
                  Modifier.padding(vertical = 16.dp),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
        if (users.isNotEmpty())
            item("profiles") {
              SettingsGroup(inset = false) {
                users.forEachIndexed { index, user ->
                  if (index > 0) Lists.ItemDivider()
                  if (user.ID == currentUser?.ID) {
                    UserView(profile = user, isTv = isTv, actionState = UserActionState.CURRENT)
                  } else {
                    val actionState =
                        if (user.ID == state.nextUserId) UserActionState.SWITCHING
                        else UserActionState.NONE
                    UserView(
                        profile = user,
                        isTv = isTv,
                        actionState = actionState,
                        onClick = { switchProfile(user) },
                        onRemove = if (state.canRemove) ({ removeProfile(user) }) else null,
                    )
                  }
                }
              }
            }
        item {
          if (users.isNotEmpty() || isTv) Lists.SectionDivider()
          val accountAction = if (profiles.firstLogin) login else addProfile
          val accountLabel = if (profiles.firstLogin) R.string.log_in else R.string.add_account
          if (isTv) ListItemText(accountLabel, onClick = accountAction)
          else
              Panel {
                WaymeshLink(R.drawable.wm_phone, accountLabel, accountAction)
                WaymeshLink(
                    R.drawable.wm_server,
                    R.string.custom_control_menu,
                    nav.onNavigateCustomControl,
                )
                WaymeshLink(R.drawable.wm_shield, R.string.auth_key_menu, nav.onNavigateToAuthKey)
              }
          if (currentUser != null) {
            Lists.SectionDivider()
            SettingsGroup(inset = false) {
              ListItemText(R.string.reauthenticate, onClick = login)
              Lists.ItemDivider()
              ListItemText(R.string.log_out, destructive = true, onClick = logout)
            }
            // Tailscale cannot delete a tailnet hosted on a custom control server.
            if (isTailscaleControl(currentUser.ControlURL)) {
              Lists.SectionDivider()
              SettingsGroup(inset = false) {
                ListItemText(
                    R.string.delete_tailnet,
                    destructive = true,
                    onClick = showDeleteDialog,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun UserSwitcherViewPreview() {
  val user1 =
      IpnLocal.LoginProfile(
          ID = "1",
          Name = "User 1",
          Key = "123",
          UserProfile =
              Tailcfg.UserProfile(
                  DisplayName = "Person 1",
                  LoginName = "Person 1",
              ),
          NetworkProfile = Tailcfg.NetworkProfile(DomainName = "tailscale.com"),
          LocalUserID = "1",
          ControlURL = null,
      )
  val user2 =
      IpnLocal.LoginProfile(
          ID = "2",
          Name = "User 2",
          Key = "123",
          UserProfile =
              Tailcfg.UserProfile(
                  DisplayName = "Person 2",
                  LoginName = "Person 2",
              ),
          NetworkProfile = Tailcfg.NetworkProfile(DomainName = "tailscale.com"),
          LocalUserID = "2",
          ControlURL = null,
      )
  AppTheme {
    UserSwitcherScreen(
        state =
            UserSwitcherUIState(
                showHeaderMenu = false,
                showErrorDialog = null,
                profiles = AccountProfiles.Ready(listOf(user1, user2), user1),
                nextUserId = "1",
                canRemove = true,
            ),
        retry = {},
        toggleHeaderMenu = {},
        switchProfile = {},
        addProfile = {},
        logout = {},
        login = {},
        showDeleteDialog = {},
        removeProfile = {},
        nav =
            UserSwitcherNav(
                backToSettings = {},
                onNavigateHome = {},
                onNavigateCustomControl = {},
                onNavigateToAuthKey = {},
            ),
        isTv = false,
    )
  }
}
