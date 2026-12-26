// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.motionAllowed
import com.tailscale.ipn.ui.util.DisplayAddress
import com.tailscale.ipn.ui.util.copyText
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.ui.viewModel.CONTROL_HOST
import com.tailscale.ipn.ui.viewModel.DeviceOrder
import com.tailscale.ipn.ui.viewModel.DeviceRows
import com.tailscale.ipn.ui.viewModel.IpnViewModel.NodeState
import com.tailscale.ipn.ui.viewModel.LOGIN_HOST
import com.tailscale.ipn.ui.viewModel.LoginStatus
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.browse
import com.tailscale.ipn.update.Updater
import com.tailscale.ipn.update.release
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun WaymeshHeader(user: IpnLocal.LoginProfile?, nav: MainViewNavigation, health: Int?) {
  Row(
      Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp).heightIn(min = 58.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    WaymeshWordmark(Modifier.weight(1f))
    if (health != null)
        IconButton(onClick = nav.onNavigateToHealth) {
          Icon(
              painterResource(health),
              stringResource(R.string.wm_health),
              tint = MaterialTheme.colorScheme.error,
          )
        }
    IconButton(onClick = nav.onNavigateToSettings) {
      val update by Updater.state.collectAsStateWithLifecycle()
      val available = update.release != null
      BadgedBox({ if (available) Badge() }) {
        Icon(
            Icons.Outlined.Settings,
            stringResource(
                if (available) R.string.update_settings_badge else R.string.settings_title,
            ),
        )
      }
    }
    val accountLabel = stringResource(R.string.wm_accounts)
    if (user != null && !user.isEmpty()) {
      IconButton(
          onClick = nav.onAccounts ?: nav.onNavigateToSettings,
          modifier = Modifier.semantics { contentDescription = accountLabel },
      ) {
        Box(
            Modifier.size(34.dp).background(MaterialTheme.colorScheme.onSurface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
          val initials =
              remember(user.UserProfile.DisplayName) {
                user.UserProfile.DisplayName.trim()
                    .split(" ", limit = 3)
                    .take(2)
                    .joinToString("") { it.take(1) }
                    .uppercase()
              }
          Text(
              initials.ifBlank { user.Name.take(1).uppercase() },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.surface,
          )
        }
      }
    }
  }
}

internal fun isTailscaleControl(url: String?): Boolean {
  val control = url?.trimEnd('/')
  return control.isNullOrEmpty() ||
      control == "https://$CONTROL_HOST" ||
      control == "https://$LOGIN_HOST"
}

// NeedsMachineAuth can arrive before the first preferences snapshot identifies the server.
internal fun canOpenAdminConsole(prefs: Ipn.Prefs?): Boolean =
    prefs != null && isTailscaleControl(prefs.ControlURL)

@Composable
internal fun ApprovalLanding(self: Tailcfg.Node?, openAdmin: (String) -> Unit) {
  val scene = sceneClock(940)
  val prefs by com.tailscale.ipn.ui.notifier.Notifier.prefs.collectAsStateWithLifecycle()
  Column(
      Modifier.fillMaxSize()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
  ) {
    NetworkHero(R.drawable.wm_shield)
    Text(
        stringResource(R.string.machine_auth_required),
        Modifier.liftIn(scene, .1f),
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(14.dp))
    Text(
        stringResource(R.string.wm_pending_approval),
        Modifier.liftIn(scene, .18f),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    if (canOpenAdminConsole(prefs)) {
      Spacer(Modifier.height(28.dp))
      Box(Modifier.widthIn(max = 440.dp).liftIn(scene, .24f)) {
        PrimaryActionButton(
            { openAdmin(self?.nodeAdminUrl ?: com.tailscale.ipn.ui.Links.ADMIN_URL + "/machines") },
        ) {
          Text(stringResource(R.string.open_admin_console))
        }
      }
    }
  }
}

@Composable
internal fun loginMessage(status: LoginStatus): String? =
    when (status) {
      LoginStatus.Failed -> stringResource(R.string.login_start_failed)
      LoginStatus.TimedOut -> stringResource(R.string.login_timed_out)
      is LoginStatus.Rejected -> stringResource(R.string.login_rejected, status.reason)
      LoginStatus.Delayed -> stringResource(R.string.login_delayed)
      LoginStatus.Offline -> stringResource(R.string.login_offline)
      LoginStatus.ControlDns -> stringResource(R.string.login_dns_issue, CONTROL_HOST)
      LoginStatus.LoginDns -> stringResource(R.string.login_dns_issue, LOGIN_HOST)
      else -> null
    }

@Composable
internal fun ConnectionLanding(
    prepared: Boolean,
    login: Boolean,
    status: LoginStatus,
    connect: () -> Unit,
    signIn: () -> Unit,
    onSetup: (() -> Unit)?,
) {
  val scene = sceneClock(940)
  val waiting = prepared && login && status == LoginStatus.Waiting
  val title =
      when {
        !prepared -> R.string.wm_intro_vpn
        login -> R.string.wm_login
        else -> R.string.not_connected
      }
  val error = if (!prepared || !login) null else loginMessage(status)
  Column(
      Modifier.fillMaxSize()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 25.dp, vertical = 18.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
  ) {
    if (!login) PauseNotice()
    if (prepared) DeviceGlobe(Modifier.widthIn(max = 360.dp), seeking = waiting)
    else NetworkHero(R.drawable.wm_shield)
    Spacer(Modifier.height(20.dp))
    Text(
        stringResource(title),
        modifier = Modifier.liftIn(scene, .14f),
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(12.dp))
    if (!prepared || login) {
      Text(
          error ?: stringResource(if (!prepared) R.string.wm_consent else R.string.wm_login_hint),
          modifier = Modifier.liftIn(scene, .205f).semantics { liveRegion = LiveRegionMode.Polite },
          style = MaterialTheme.typography.bodyLarge,
          color =
              if (error == null || status == LoginStatus.Delayed)
                  MaterialTheme.colorScheme.onSurfaceVariant
              else MaterialTheme.colorScheme.error,
          textAlign = TextAlign.Center,
      )
    }
    Spacer(Modifier.height(30.dp))
    Box(Modifier.widthIn(max = 440.dp).fillMaxWidth().liftIn(scene, .27f)) {
      if (waiting) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
          CircularProgressIndicator(modifier = Modifier.size(19.dp), strokeWidth = 2.dp)
          Spacer(Modifier.width(10.dp))
          Text(stringResource(R.string.login_waiting), color = MaterialTheme.colorScheme.onSurface)
        }
      } else {
        PrimaryActionButton(if (login && prepared) signIn else connect) {
          Text(
              stringResource(
                  when {
                    !prepared || !login -> R.string.connect
                    error != null -> R.string.try_again
                    else -> R.string.log_in
                  },
              ),
          )
        }
      }
    }
    if (login && !waiting && onSetup != null)
        TextButton(onClick = onSetup, modifier = Modifier.liftIn(scene, .34f)) {
          Text(stringResource(R.string.setup_guide))
        }
    else Spacer(Modifier.height(48.dp))
  }
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  Surface(
      modifier.fillMaxWidth(),
      color = MaterialTheme.colorScheme.surface,
      shape = RoundedCornerShape(20.dp),
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(content = content)
  }
}

// Each primary address getter builds and parses the whole address list. Share
// one result between the row and its copy button, only for composed rows.
@Composable
internal fun Tailcfg.Node.rememberPrimaryAddress(): String? =
    remember(nameWithoutTrailingDot, Addresses) {
      val addresses = displayAddresses
      addresses.firstOrNull { it.type == DisplayAddress.addrType.V4 }?.address
          ?: addresses.firstOrNull { it.type == DisplayAddress.addrType.V6 }?.address
    }

@Composable
internal fun CopyAddress(node: Tailcfg.Node, address: String?, modifier: Modifier = Modifier) {
  if (address == null) return
  val context = LocalContext.current
  IconButton(
      onClick = { context.copyText(address, label = node.displayName) },
      modifier = modifier,
  ) {
    Icon(
        painterResource(R.drawable.clipboard),
        stringResource(R.string.wm_copy, node.displayName),
        Modifier.size(18.dp),
        tint = LocalContentColor.current,
    )
  }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun WaymeshHome(
    vm: MainViewModel,
    nav: MainViewNavigation,
    showExit: Boolean,
    allowToggle: Boolean,
    status: String,
) {
  val scene = sceneClock(990)
  val devices by vm.homeDevices.collectAsStateWithLifecycle()
  val active by vm.isVpnActive.collectAsStateWithLifecycle()
  val expanded by vm.expandedMenuPeer.collectAsStateWithLifecycle()
  val colors = MaterialTheme.colorScheme
  val self by vm.selfNode.collectAsStateWithLifecycle()
  val selfId = self?.StableID
  var onlineOnly by rememberSaveable { mutableStateOf(false) }
  var order by rememberSaveable { mutableStateOf(DeviceOrder.Default) }
  var query by rememberSaveable { mutableStateOf<String?>(null) }
  val list = rememberLazyListState()
  val focus = LocalFocusManager.current
  // Keep the globe and connection card in the same list. Anchor changes
  // to the toolbar only when the old results have already scrolled past it.
  val connectionCard = 1
  val toolbar = connectionCard + 1
  fun showFirstResult() {
    if (list.firstVisibleItemIndex >= toolbar) list.requestScrollToItem(toolbar)
  }
  fun changeQuery(text: String?) {
    query = text
    if (text == null) focus.clearFocus()
    showFirstResult()
  }
  BackHandler(enabled = query != null) { changeQuery(null) }
  val keyboardVisible = WindowInsets.isImeVisible
  val density = androidx.compose.ui.platform.LocalDensity.current
  val motion = motionAllowed()
  LaunchedEffect(query != null, keyboardVisible) {
    if (query != null && keyboardVisible && list.firstVisibleItemIndex < connectionCard) {
      // Keep the connection card visible on phones with enough space.
      val target =
          if (list.layoutInfo.viewportSize.height > with(density) { 310.dp.roundToPx() })
              connectionCard
          else toolbar
      if (motion) list.animateScrollToItem(target) else list.scrollToItem(target)
    }
  }
  // The self and peer streams may arrive in different frames during an account switch.
  val current = devices.takeIf { it.selfId == selfId }
  val online = current?.online.orEmpty()
  val peers = if (onlineOnly) online else current?.all.orEmpty()
  val term = query.orEmpty().trim()
  val plain = current == null || (term.isEmpty() && order == DeviceOrder.Default)
  // Keep showing the previous rows while a device update or new query recomputes them.
  val browsed by
      produceState<DeviceRows?>(null, current, active, term, onlineOnly, order) {
        if (current == null) return@produceState
        // The next search starts from the full list, not from the last results.
        if (plain) {
          value = DeviceRows(peers)
          return@produceState
        }
        if (term.isNotEmpty() && current.all.size > 100) delay(85)
        value = withContext(Dispatchers.Default) { current.browse(term, onlineOnly, order, active) }
      }
  val rows = if (plain) DeviceRows(peers) else browsed ?: DeviceRows(peers)
  val results = rows.nodes
  val exact = rows.exact
  val pinned = current?.pinned.orEmpty()
  expanded?.let { menu ->
    LaunchedEffect(results, menu.StableID) {
      if (results.none { it.StableID == menu.StableID } && vm.expandedMenuPeer.value === menu) {
        vm.hidePeerDropdownMenu()
      }
    }
  }
  val selected = rememberSaveable { mutableStateOf<String?>(null) }
  // selfId is null for a moment after process death. Reset only on a switch between two
  // accounts, so the restored search, sort and filter survive that gap.
  var account by rememberSaveable { mutableStateOf(selfId) }
  LaunchedEffect(selfId) {
    if (selfId == null) return@LaunchedEffect
    if (account != null && account != selfId) {
      onlineOnly = false
      order = DeviceOrder.Default
      query = null
      selected.value = null
    }
    account = selfId
  }
  // Focus changes only affect the globe and the two rows trading focus. Keep
  // this state read out of the parent and the lazy list's interval builder.
  val selection =
      remember(peers, selected) {
        derivedStateOf {
          val id = selected.value
          id?.let { target -> peers.find { it.StableID == target } }
              ?: peers.firstOrNull { it.Online == true }
              ?: peers.firstOrNull()
        }
      }
  LazyColumn(
      Modifier.fillMaxSize().navigationBarsPadding().imePadding(),
      state = list,
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    item("globe", contentType = "globe") {
      val chosen = selection.value
      val shown =
          remember(peers, chosen) {
            val visible = peers.take(4)
            if (chosen != null && chosen !in visible) visible.take(3) + chosen else visible
          }
      DeviceGlobe(
          Modifier.widthIn(max = 490.dp),
          shown,
          chosen?.StableID,
          active,
          { node ->
            if (node.StableID == chosen?.StableID) nav.onNavigateToPeerDetails(node)
            else selected.value = node.StableID
          },
          { self?.let(nav.onNavigateToPeerDetails) },
      )
    }
    item("connection", contentType = "connection") {
      Panel(Modifier.padding(top = 6.dp).liftIn(scene, .14f, 25)) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(
                    onClickLabel = stringResource(R.string.tools_title),
                    onClick = nav.onControls,
                )
                .padding(start = 17.dp, end = 12.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Box(
                  Modifier.size(10.dp)
                      .background(if (active) colors.primary else colors.outline, CircleShape),
              )
              Spacer(Modifier.width(9.dp))
              Text(
                  if (active) status else stringResource(R.string.not_connected),
                  style = MaterialTheme.typography.titleLarge,
              )
            }
            self?.let { node ->
              val addr = node.rememberPrimaryAddress()
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    listOfNotNull(node.displayName, addr).joinToString("  ·  "),
                    Modifier.weight(1f, false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                CopyAddress(node, addr, Modifier.size(32.dp))
              }
            }
          }
          val switchLabel = stringResource(R.string.wm_connection)
          Switch(
              modifier = Modifier.semantics { contentDescription = switchLabel },
              checked = active,
              onCheckedChange = vm::toggleVpn,
              enabled = allowToggle,
          )
        }
        if (showExit) {
          val nodeState by vm.nodeState.collectAsStateWithLifecycle()
          val exit by vm.exitNodeName.collectAsStateWithLifecycle()
          HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
          Row(
              Modifier.fillMaxWidth()
                  .clickable(onClick = nav.onNavigateToExitNodes)
                  .padding(horizontal = 16.dp)
                  .heightIn(min = 51.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(9.dp),
          ) {
            Icon(
                painterResource(R.drawable.globe),
                null,
                Modifier.size(19.dp),
                tint = colors.onSurfaceVariant,
            )
            Text(stringResource(R.string.wm_exit), style = MaterialTheme.typography.bodyMedium)
            val offline =
                nodeState == NodeState.OFFLINE_ENABLED || nodeState == NodeState.OFFLINE_MDM
            val desc =
                when {
                  offline -> stringResource(R.string.wm_exit_unavailable)
                  nodeState == NodeState.WAITING -> stringResource(R.string.wm_exit_waiting)
                  nodeState == NodeState.RUNNING_AS_EXIT_NODE ->
                      stringResource(R.string.running_exit_node)
                  else -> exit ?: stringResource(R.string.none)
                }
            Text(
                desc,
                Modifier.weight(1f),
                textAlign = TextAlign.End,
                color = if (offline) colors.error else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(R.drawable.wm_next), null, Modifier.size(17.dp))
          }
          FavoriteExits(vm)
        }
      }
    }
    stickyHeader(key = "devices", contentType = "devices") {
      DeviceToolbar(
          online.size,
          query,
          ::changeQuery,
          order,
          {
            order = it
            showFirstResult()
          },
          onlineOnly,
          {
            onlineOnly = it
            showFirstResult()
          },
          Modifier.background(colors.background).liftIn(scene, .20f),
      )
    }
    if (current != null && results.isEmpty())
        item("empty") {
          Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(
                stringResource(
                    when {
                      term.isNotEmpty() -> R.string.no_results
                      onlineOnly -> R.string.wm_no_online
                      else -> R.string.wm_no_peers
                    },
                ),
                color = colors.onSurfaceVariant,
            )
            if (onlineOnly)
                TextButton(onClick = { onlineOnly = false }) {
                  Text(
                      stringResource(
                          if (term.isEmpty()) R.string.wm_show_all else R.string.wm_include_offline,
                      ),
                  )
                }
          }
        }
    if (exact.size > 1)
        item("ambiguous") { Panel { Hint(stringResource(R.string.smart_ambiguous)) } }
    itemsIndexed(
        results,
        key = { _, peer -> "peer:" + peer.StableID },
        contentType = { _, _ -> "peer" },
    ) { index, node ->
      val highlighted by
          remember(selection, node.StableID) {
            derivedStateOf { selection.value?.StableID == node.StableID }
          }
      val address = node.rememberPrimaryAddress()
      val resolved = node.StableID in exact
      val isSelf = node.StableID == selfId
      val bg =
          animateColorAsState(
              if (highlighted) colors.primaryContainer else Color.Transparent,
              label = "Device focus",
          )
      val ink = if (highlighted) colors.onPrimaryContainer else colors.onSurface
      Row(
          Modifier.fillMaxWidth()
              .liftIn(scene, .245f + index.coerceAtMost(4) * .051f, 22)
              .clip(RoundedCornerShape(16.dp))
              .drawBehind { drawRect(bg.value) }
              .combinedClickable(
                  onClick = {
                    if (query != null) focus.clearFocus()
                    if (!isSelf) selected.value = node.StableID
                    nav.onNavigateToPeerDetails(node)
                  },
                  onLongClick = if (isSelf) null else ({ vm.expandedMenuPeer.set(node) }),
              )
              .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
            Modifier.size(39.dp)
                .background(
                    if (highlighted) colors.surface else colors.surfaceVariant,
                    RoundedCornerShape(12.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
          Icon(
              painterResource(node.deviceIcon()),
              null,
              Modifier.sharedDevice(node.StableID).size(22.dp),
              tint = ink,
          )
          Box(
              Modifier.align(Alignment.BottomEnd)
                  .size(11.dp)
                  .background(
                      if (active && (isSelf || node.Online == true)) colors.primary
                      else colors.outline,
                      CircleShape,
                  ),
          )
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
          Text(
              if (resolved) node.nameWithoutTrailingDot else node.displayName,
              style = MaterialTheme.typography.bodyLarge,
              color = ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
          )
          val suffix =
              when {
                isSelf -> " · " + stringResource(R.string.wm_this_device)
                node.Online == false -> " · " + stringResource(R.string.offline)
                else -> ""
              }
          if (resolved)
              Text(
                  stringResource(R.string.smart_dns),
                  color = colors.primary,
                  style = MaterialTheme.typography.labelSmall,
              )
          Text(
              address.orEmpty() + suffix,
              style = MaterialTheme.typography.bodySmall,
              color = colors.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
          )
        }
        if (node.StableID in pinned)
            Icon(
                painterResource(R.drawable.pin_24),
                stringResource(R.string.wm_pinned),
                Modifier.size(17.dp),
                tint = ink,
            )
        Box {
          CopyAddress(node, address)
          if (expanded?.StableID == node.StableID) {
            val net by vm.netmap.collectAsStateWithLifecycle()
            DeviceDropdownMenu(vm, node, net)
          }
        }
      }
    }
    // A shrinking result set must not drag the field down to the keyboard.
    // Reserve only the missing space, without measuring any offscreen rows.
    if (query != null && keyboardVisible)
        item("keyboard-space") {
          Spacer(
              Modifier.layout { measurable, constraints ->
                    val viewport = measurable.measure(constraints).height
                    val used = (72.dp + 55.dp * results.size.coerceAtMost(100)).roundToPx()
                    layout(0, (viewport - used).coerceAtLeast(0)) {}
                  }
                  .fillParentMaxHeight(),
          )
        }
  }
}
