// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.*
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.AccountMutations
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.deviceListUpdates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal val LocalToolsOwner = compositionLocalOf<String?> { null }

@Composable
internal fun DeviceBookmarks(node: Tailcfg.Node) {
  val owner = LocalToolsOwner.current ?: return
  val id = node.StableID.takeIf { it.isNotBlank() } ?: return
  val config = toolConfig(owner) ?: return Hint(stringResource(R.string.tools_read_error))
  val entries = config.links[id].orEmpty()
  val context = LocalContext.current
  val failure = rememberWriteFailure()
  val launchFailure = rememberLaunchFailure()
  val scope = rememberCoroutineScope()
  var adding by remember(owner, id) { mutableStateOf(false) }
  fun save(change: (List<Bookmark>) -> List<Bookmark>) {
    scope.launch {
      if (activeAccount() != owner) {
        failure()
        return@launch
      }
      Everyday.edit(owner) {
        val next = change(it.links[id].orEmpty()).take(10)
        it.copy(links = if (next.isEmpty()) it.links - id else it.links + (id to next))
      }
    }
  }
  Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
    entries.forEach { link ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f)
                .clickable {
                  scope.launch {
                    if (activeAccount() == owner && validBookmark(link.url)) {
                      runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, link.url.toUri()).apply {
                              // SSH and file apps rarely declare this category.
                              if (isWebLink(link.url)) addCategory(Intent.CATEGORY_BROWSABLE)
                            },
                        )
                      }
                          .onFailure { launchFailure() }
                    }
                  }
                }
                .padding(vertical = 10.dp),
        ) {
          Text(link.name, color = MaterialTheme.colorScheme.primary)
          Text(link.url, style = MaterialTheme.typography.bodySmall, maxLines = 2)
        }
        TextButton(onClick = { save { it - link } }) { Text(stringResource(R.string.tools_remove)) }
      }
    }
    if (entries.size < 10)
        TextButton(onClick = { adding = true }) { Text(stringResource(R.string.tools_add_link)) }
  }
  if (adding) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://" + node.nameWithoutTrailingDot) }
    AlertDialog(
        onDismissRequest = { adding = false },
        title = { Text(stringResource(R.string.tools_add_link)) },
        text = {
          Column(
              Modifier.verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            OutlinedTextField(
                name,
                { name = it.take(48) },
                singleLine = true,
                label = { Text(stringResource(R.string.tools_name)) },
            )
            OutlinedTextField(
                url,
                { url = it.take(2048) },
                singleLine = true,
                label = { Text(stringResource(R.string.tools_url)) },
            )
            Hint(stringResource(R.string.tools_link_hint))
          }
        },
        confirmButton = {
          TextButton(
              enabled = name.isNotBlank() && validBookmark(url.trim()),
              onClick = {
                save { links ->
                  links.filterNot { it.url == url.trim() } + Bookmark(name.trim(), url.trim())
                }
                adding = false
              },
          ) {
            Text(stringResource(R.string.save))
          }
        },
        dismissButton = {
          TextButton(onClick = { adding = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

// Sort the current map synchronously so chips and names appear on the first frame.
// The flow skips transport-only updates and sorts on Dispatchers.Default.
@Composable
private fun rememberExitNodes(): State<List<Tailcfg.Node>> {
  val updates = remember {
    Notifier.netmap.deviceListUpdates().map { it.exitNodes() }.flowOn(Dispatchers.Default)
  }
  return updates.collectAsStateWithLifecycle(remember { Notifier.netmap.value.exitNodes() })
}

internal fun Netmap.NetworkMap?.exitNodes(): List<Tailcfg.Node> =
    this?.Peers.orEmpty()
        .filter { it.isExitNode && it.StableID.isNotBlank() }
        .distinctBy { it.StableID }
        // Building a name is costly for Mullvad nodes, so do it once per node.
        .map { it to it.exitNodeName }
        .sortedBy { (_, name) -> name }
        .map { (node, _) -> node }

@Composable
internal fun FavoriteExits(vm: MainViewModel) {
  val profile by vm.loggedInUser.collectAsStateWithLifecycle()
  val owner = accountKey(profile) ?: return
  if (MDMSettings.isMDMConfigured) return
  val ids = toolConfig(owner)?.exits ?: return
  if (ids.isEmpty()) return
  val nodes by rememberExitNodes()
  val prefs by Notifier.prefs.collectAsStateWithLifecycle()
  val busy by RoutingProfiles.busy.collectAsStateWithLifecycle()
  val result by RoutingProfiles.result.collectAsStateWithLifecycle()
  Row(
      Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    nodes
        .filter { it.StableID in ids }
        .forEach { node ->
          val selected = prefs?.activeExitNodeID == node.StableID
          FilterChip(
              selected,
              { RoutingProfiles.apply(owner, exit = if (selected) "" else node.StableID) },
              label = { Text(node.exitNodeName) },
              enabled = !busy && (selected || node.Online == true),
          )
        }
  }
  result
      ?.message
      ?.takeIf { it == R.string.tools_route_failed || it == R.string.tools_review }
      ?.let { Hint(stringResource(it)) }
}

// Presets need a concrete peer ID when an exit is active.
internal fun Ipn.Prefs?.forRoutePreset() = this?.takeUnless { it.waitingForExitNode }

// The open dialog belongs to the account that displayed it. The owner check can
// suspend while a switch, policy update or route change invalidates that screen.
internal suspend fun routePresetPrefs(
    owner: String,
    currentOwner: suspend () -> String? = ::activeAccount,
    ready: () -> Boolean = {
      !MDMSettings.isMDMConfigured &&
          !RoutingProfiles.busy.value &&
          Notifier.state.value == Ipn.State.Running &&
          App.get().hasActiveVpn()
    },
    prefs: () -> Ipn.Prefs? = { Notifier.prefs.value },
): Ipn.Prefs? {
  val mutation = AccountMutations.state.value
  if (
      mutation.busy ||
          currentOwner() != owner ||
          mutation !== AccountMutations.state.value ||
          !ready()
  )
      return null
  return prefs().forRoutePreset()
}

@Composable
internal fun ProfilePanel(owner: String, exits: () -> Unit) {
  val config = toolConfig(owner) ?: return Hint(stringResource(R.string.tools_read_error))
  val nodes by rememberExitNodes()
  val prefs by Notifier.prefs.collectAsStateWithLifecycle()
  val busy by RoutingProfiles.busy.collectAsStateWithLifecycle()
  val result by RoutingProfiles.result.collectAsStateWithLifecycle()
  val canSave = !busy && prefs.forRoutePreset() != null
  var saving by remember(owner) { mutableStateOf(false) }
  var choosing by remember(owner) { mutableStateOf(false) }
  var choice by remember(owner) { mutableStateOf<RoutePreset?>(null) }
  SectionLabel(R.string.tools_exits)
  Panel {
    WaymeshLink(
        R.drawable.globe,
        R.string.wm_exit,
        exits,
        when {
          prefs?.activeExitNodeID == null -> stringResource(R.string.none)
          prefs?.waitingForExitNode == true -> stringResource(R.string.wm_exit_waiting)
          else ->
              nodes
                  .firstOrNull { it.StableID == prefs?.activeExitNodeID && it.Online != false }
                  ?.exitNodeName ?: stringResource(R.string.wm_exit_unavailable)
        },
    )
    TextButton(onClick = { choosing = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
      Text(stringResource(R.string.tools_manage_exits, config.exits.size))
    }
  }
  if (choosing)
      AlertDialog(
          onDismissRequest = { choosing = false },
          title = { Text(stringResource(R.string.tools_exits)) },
          text = { LazyExitOptions(nodes, config, owner) },
          confirmButton = {
            TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.tools_done)) }
          },
      )
  SectionLabel(R.string.tools_profiles)
  Panel {
    Hint(stringResource(R.string.tools_profile_hint))
    config.profiles.forEach { p ->
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f)
                .clickable(enabled = !busy) { choice = p }
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
          Text(p.name, style = MaterialTheme.typography.bodyMedium)
          val exit =
              if (p.exit.isEmpty()) stringResource(R.string.none)
              else
                  nodes.firstOrNull { it.StableID == p.exit }?.exitNodeName
                      ?: stringResource(R.string.wm_unavailable)
          Text(
              stringResource(
                  R.string.tools_profile_summary,
                  exit,
                  stringResource(if (p.dns) R.string.on else R.string.off),
              ),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        TextButton(
            onClick = { Everyday.edit(owner) { it.copy(profiles = it.profiles - p) } },
            enabled = !busy,
        ) {
          Text(stringResource(R.string.tools_remove))
        }
      }
    }
    if (config.profiles.size < 12)
        TextButton(
            onClick = { saving = true },
            enabled = canSave,
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
          Text(stringResource(R.string.tools_save_profile))
        }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    result?.let { Hint(stringResource(it.message)) }
  }
  if (saving) {
    val scope = rememberCoroutineScope()
    val failure = rememberWriteFailure()
    var name by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { saving = false },
        title = { Text(stringResource(R.string.tools_save_profile)) },
        text = {
          OutlinedTextField(
              name,
              { name = it.take(48) },
              enabled = !checking,
              singleLine = true,
              label = { Text(stringResource(R.string.tools_name)) },
          )
        },
        confirmButton = {
          TextButton(
              enabled =
                  !checking &&
                      canSave &&
                      name.isNotBlank() &&
                      config.profiles.none { it.name == name.trim() },
              onClick = {
                if (checking) return@TextButton
                checking = true
                val title = name.trim()
                scope.launch {
                  val current = routePresetPrefs(owner)
                  if (!saving) return@launch
                  checking = false
                  if (current == null) {
                    failure()
                    return@launch
                  }
                  Everyday.edit(owner) {
                    it.copy(profiles = it.profiles + currentRoute(title, current))
                  }
                  saving = false
                }
              },
          ) {
            Text(stringResource(R.string.save))
          }
        },
        dismissButton = {
          TextButton(onClick = { saving = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
  choice?.let { p ->
    val node = nodes.firstOrNull { it.StableID == p.exit }
    AlertDialog(
        onDismissRequest = { choice = null },
        title = { Text(p.name) },
        text = {
          Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(
                stringResource(
                    R.string.tools_preview,
                    if (p.exit.isEmpty()) stringResource(R.string.none)
                    else node?.exitNodeName ?: stringResource(R.string.wm_unavailable),
                    stringResource(if (p.dns) R.string.on else R.string.off),
                    stringResource(
                        if (p.include) R.string.tools_include else R.string.tools_exclude,
                    ),
                    p.packages.size,
                ),
            )
            p.packages.sorted().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Hint(stringResource(R.string.tools_global))
          }
        },
        confirmButton = {
          TextButton(
              enabled = !busy && (p.exit.isEmpty() || node?.Online == true),
              onClick = {
                RoutingProfiles.apply(owner, p)
                choice = null
              },
          ) {
            Text(stringResource(R.string.tools_apply))
          }
        },
        dismissButton = {
          TextButton(onClick = { choice = null }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

@Composable
private fun LazyExitOptions(nodes: List<Tailcfg.Node>, config: ToolsConfig, owner: String) {
  androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 340.dp)) {
    if (nodes.isEmpty()) item { Hint(stringResource(R.string.tools_no_exits)) }
    items(nodes.size) { index ->
      val node = nodes[index]
      val id = node.StableID
      val checked = id in config.exits
      Row(
          Modifier.fillMaxWidth()
              .toggleable(value = checked, role = Role.Checkbox) { on ->
                Everyday.edit(owner) { it.copy(exits = if (on) it.exits + id else it.exits - id) }
              }
              .heightIn(min = 48.dp)
              .padding(vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        Checkbox(checked, null)
        Text(node.exitNodeName, Modifier.padding(start = 10.dp))
      }
    }
    item {
      TextButton(
          enabled = config.exits.isNotEmpty(),
          onClick = { Everyday.edit(owner) { it.copy(exits = emptySet()) } },
      ) {
        Text(stringResource(R.string.tools_clear_exits))
      }
    }
  }
}
