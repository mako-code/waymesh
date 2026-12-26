// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.SettingsPage
import com.tailscale.ipn.ui.components.WaymeshProgress
import com.tailscale.ipn.ui.components.deviceIcon
import com.tailscale.ipn.ui.dataSource.PeerDetailsDataSource
import com.tailscale.ipn.ui.model.GoZeroTimeString
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.off
import com.tailscale.ipn.ui.theme.on
import com.tailscale.ipn.ui.theme.short
import com.tailscale.ipn.ui.util.AndroidTVUtil.isAndroidTV
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.TimeUtil
import com.tailscale.ipn.ui.util.copyText
import com.tailscale.ipn.ui.util.itemsWithDividers
import com.tailscale.ipn.ui.viewModel.PeerDetailsViewModel
import com.tailscale.ipn.ui.viewModel.PeerDetailsViewModelFactory
import com.tailscale.ipn.ui.viewModel.PeerSettingInfo
import com.tailscale.ipn.ui.viewModel.PingViewModel
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeerDetailsView(
    onNavigateBack: () -> Unit,
    nodeId: String,
    dataSource: PeerDetailsDataSource,
    pingViewModel: PingViewModel = viewModel(),
) {
  val factory =
      remember(nodeId, pingViewModel, dataSource) {
        PeerDetailsViewModelFactory(nodeId, pingViewModel, dataSource)
      }
  val peerDetailsViewModel: PeerDetailsViewModel = viewModel(factory = factory)

  val isPinging by peerDetailsViewModel.isPinging.collectAsStateWithLifecycle()
  val favorites by peerDetailsViewModel.favorites.collectAsStateWithLifecycle()
  val isWriting by peerDetailsViewModel.isWritingFavorites.collectAsStateWithLifecycle()
  val selected by peerDetailsViewModel.selection.collectAsStateWithLifecycle()
  // The peer or its entire heading can leave composition while the picker is in front.
  val pickFiles = rememberFilePicker(nodeId)
  val current = selected
  if (current == null) {
    val hasMap by peerDetailsViewModel.hasMap.collectAsStateWithLifecycle()
    SettingsPage(R.string.wm_details, onNavigateBack, isTv = isAndroidTV()) {
      // A fresh map can take a moment after a restart.
      val timedOut by
          produceState(false) {
            delay(12_000)
            value = true
          }
      if (hasMap) Text(stringResource(R.string.wm_unavailable), Modifier.padding(24.dp))
      else
          Column(
              Modifier.fillMaxSize(),
              verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
              horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            WaymeshProgress(Modifier.size(58.dp), animate = !timedOut)
            if (timedOut) Text(stringResource(R.string.not_connected))
          }
    }
    return
  }

  val ipnState by dataSource.state.collectAsStateWithLifecycle()
  val vpnActive by dataSource.vpnActive.collectAsStateWithLifecycle()
  val connected = current.connected(ipnState, vpnActive)
  val isPinned = favorites?.isFavoriteDevice(current.node.StableID) == true
  val state =
      remember(current, connected, isWriting, isPinned) {
        PeerDetailsUIState(
            node = current.node,
            isSelf = current.isSelf,
            connected = connected,
            sameOwner = current.sameOwner,
            isWriting = isWriting,
            isPinned = isPinned,
        )
      }

  PeerDetailsScreen(
      state = state,
      startPing = { peerDetailsViewModel.startPing() },
      pickFiles = pickFiles,
      togglePin = { peerDetailsViewModel.togglePin() },
      onBack = onNavigateBack,
      isTv = isAndroidTV(),
  )

  if (isPinging) {
    ModalBottomSheet(
        onDismissRequest = { peerDetailsViewModel.onPingDismissal() },
        sheetState =
            rememberModalBottomSheetState(
                skipPartiallyExpanded = true,
            ),
    ) {
      PingView(model = peerDetailsViewModel.pingViewModel)
    }
  }
}

@Composable
private fun AddressRow(address: String, type: String, isTv: Boolean) {
  val context = LocalContext.current

  // Android TV doesn't have a clipboard, nor any way to use the values, so visible only.
  val modifier =
      if (isTv) {
        Modifier.focusable(false)
      } else {
        Modifier.clickable { context.copyText(address) }
      }

  ValueRow(address, type, modifier, copy = !isTv)
}

@Composable
private fun ValueRow(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    copy: Boolean = false,
) {
  val colors = MaterialTheme.colorScheme
  Row(
      modifier
          .fillMaxWidth()
          .background(colors.surface)
          .heightIn(min = 72.dp)
          .padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Column(Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
      Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
    if (copy) Icon(painterResource(R.drawable.clipboard), null, tint = colors.onSurfaceVariant)
  }
}

private data class PeerDetailsUIState(
    val node: Tailcfg.Node,
    val isSelf: Boolean,
    val connected: Boolean,
    val sameOwner: Boolean,
    val isWriting: Boolean,
    val isPinned: Boolean,
) {
  val connectionLabel = if (connected) R.string.connected else R.string.not_connected
}

// Relative times change even when no new map arrives. Refresh immediately
// on each resume, then at the smallest unit shown by the labels.
internal suspend fun Lifecycle.refreshPeerTimes(refresh: () -> Unit) {
  repeatOnLifecycle(Lifecycle.State.RESUMED) {
    while (true) {
      refresh()
      delay(60_000)
    }
  }
}

@Composable
private fun PeerDetailsScreen(
    state: PeerDetailsUIState,
    startPing: () -> Unit,
    pickFiles: () -> Unit,
    togglePin: () -> Unit,
    onBack: () -> Unit,
    isTv: Boolean,
) {
  // Keep parsing and key-expiry formatting out of the lazy list builder. A
  // provider can supply duplicate prefixes that normalize to the same address.
  val addresses =
      remember(state.node.nameWithoutTrailingDot, state.node.Addresses) {
        state.node.displayAddresses.distinctBy { it.address }
      }
  val lastSeen = state.node.LastSeen.takeUnless { state.connected || it == GoZeroTimeString }
  val hasRelativeTime = !state.node.keyDoesNotExpire || !lastSeen.isNullOrEmpty()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val revision by
      produceState(0, lifecycle, hasRelativeTime) {
        if (hasRelativeTime) lifecycle.refreshPeerTimes { value++ }
      }
  val details =
      remember(state.node.Hostinfo.OS, state.node.KeyExpiry, lastSeen, revision) {
        val seen = TimeUtil.lastSeenLabel(lastSeen)
        listOfNotNull(seen?.let { PeerSettingInfo(R.string.last_seen, it) }) + state.node.info
      }
  SettingsPage(
      R.string.wm_details,
      onBack,
      isTv = isTv,
      tvTitle = {
        Column {
          Text(
              text = state.node.displayName,
              style = MaterialTheme.typography.titleMedium.short,
              color = MaterialTheme.colorScheme.onSurface,
          )
          Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Box(
                modifier =
                    Modifier.size(8.dp)
                        .background(
                            color =
                                if (state.connected) MaterialTheme.colorScheme.on
                                else MaterialTheme.colorScheme.off,
                            shape = RoundedCornerShape(percent = 50),
                        ),
            )

            Text(
                text = stringResource(id = state.connectionLabel),
                style = MaterialTheme.typography.bodyMedium.short,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      },
      actions = {
        if (isTv)
            IconButton(onClick = startPing) {
              Icon(
                  painter = painterResource(R.drawable.sensors_24),
                  contentDescription = stringResource(R.string.ping),
              )
            }

        IconButton(enabled = !state.isWriting, onClick = togglePin) {
          Icon(
              painterResource(if (state.isPinned) R.drawable.unpin_24 else R.drawable.pin_24),
              contentDescription =
                  stringResource(
                      if (state.isPinned) R.string.unpin_device else R.string.pin_device,
                  ),
          )
        }
      },
  ) {
    val body = Modifier.padding(horizontal = if (isTv) 0.dp else 16.dp)
    val heading: @Composable () -> Unit = {
      if (!isTv) {
        val node = state.node
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
          com.tailscale.ipn.ui.components.NetworkHero(
              node.deviceIcon(),
              deviceId = node.StableID,
          )
          Text(node.displayName, style = MaterialTheme.typography.headlineSmall)
          Text(
              listOfNotNull(
                      stringResource(state.connectionLabel),
                      node.Hostinfo.OS,
                  )
                  .joinToString("  ·  "),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          if (!state.isSelf) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              androidx.compose.material3.FilledTonalButton(
                  onClick = startPing,
                  modifier = Modifier.weight(1f).heightIn(min = 50.dp),
              ) {
                Icon(painterResource(R.drawable.wm_pulse), null, Modifier.size(20.dp))
                Text(stringResource(R.string.wm_ping), Modifier.padding(start = 8.dp))
              }
              if (state.sameOwner)
                  SendFilesButton(
                      Modifier.weight(1f),
                      enabled = node.Online == true,
                      onClick = pickFiles,
                  )
            }
          }
        }
      }
      if (!isTv) SettingsGroup(inset = false, spaced = true) { DeviceBookmarks(state.node) }
      Lists.MutedHeader(stringResource(R.string.tailscale_addresses))
    }
    val infoRows: @Composable () -> Unit = {
      Lists.SectionDivider()
      SettingsGroup(inset = false) {
        details.forEachIndexed { index, info ->
          if (index > 0) Lists.ItemDivider()
          ValueRow(title = stringResource(id = info.titleRes), value = info.value.getString())
        }
      }
    }

    // The usual DNS name and two IPs fit on one page. Avoid subcomposing
    // each row during transition layout, but bound work for longer lists.
    if (!isTv && addresses.size <= 3) {
      Column(body.verticalScroll(rememberScrollState())) {
        heading()
        SettingsGroup(inset = false) {
          addresses.forEachIndexed { index, display ->
            if (index > 0) Lists.ItemDivider()
            AddressRow(display.address, display.typeString, isTv = false)
          }
        }
        infoRows()
      }
    } else {
      LazyColumn(body) {
        item("heading") { heading() }
        itemsWithDividers(
            addresses,
            key = { "address_${it.address}" },
            contentType = { "address" },
        ) { display ->
          SettingsGroup(inset = false, spaced = true) {
            AddressRow(display.address, display.typeString, isTv)
          }
        }
        item("info") { infoRows() }
      }
    }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun PeerDetailsPreview() {
  AppTheme {
    PeerDetailsScreen(
        state =
            PeerDetailsUIState(
                node =
                    Tailcfg.Node(
                        ComputedName = "My node",
                        Addresses = listOf("100.100.100.100", "::1"),
                        Hostinfo = Tailcfg.Hostinfo(OS = "Android"),
                        Name = "node.taiilscale.ts.net",
                    ),
                isSelf = false,
                connected = false,
                sameOwner = true,
                isWriting = false,
                isPinned = true,
            ),
        startPing = {},
        pickFiles = {},
        togglePin = {},
        onBack = {},
        isTv = false,
    )
  }
}
