// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.CheckedIndicator
import com.tailscale.ipn.ui.dataSource.TaildropDataSource
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.util.Lists.SectionDivider
import com.tailscale.ipn.ui.viewModel.TaildropViewModel
import com.tailscale.ipn.ui.viewModel.TaildropViewModel.TransferState
import com.tailscale.ipn.ui.viewModel.TaildropViewModelFactory
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.TSLog
import kotlin.Boolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TaildropView(dataSource: TaildropDataSource, preferred: String? = null) {
  val TAG = "TaildropView"
  val context = LocalContext.current

  val factory = remember(dataSource) { TaildropViewModelFactory(dataSource) }
  val taildropViewModel: TaildropViewModel = viewModel(factory = factory)

  val focusRequester = remember { FocusRequester() }
  val requestedTransfers by dataSource.requestedTransfers.collectAsStateWithLifecycle()
  val transfers by taildropViewModel.transfers.collectAsStateWithLifecycle()
  val showDialog by taildropViewModel.showDialog.collectAsStateWithLifecycle()
  val ready by taildropViewModel.ready.collectAsStateWithLifecycle()
  val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(lifecycle, taildropViewModel) {
    lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
      taildropViewModel.discover()
    }
  }
  val peers by taildropViewModel.peers.collectAsStateWithLifecycle()
  val sender = peers?.sender
  val recent = peers?.recent.orEmpty()
  val other = peers?.other.orEmpty()
  val failed by taildropViewModel.loadFailed.collectAsStateWithLifecycle()
  val loading by taildropViewModel.loading.collectAsStateWithLifecycle()

  // Keep the result registered even while discovery is loading or being retried.
  var replacement by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
  val launchFailed = rememberLaunchFailure()
  val chooseAgain =
      rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenDocument() }) { uri
        ->
        val choice = replacement
        replacement = null
        if (uri != null)
            taildropViewModel.reselect(choice?.first, choice?.second, uri, context.contentResolver)
      }
  showDialog?.let { ErrorDialog(type = it, action = taildropViewModel::dismissDialog) }
  if (ready && (failed || loading)) {
    if (failed)
        androidx.compose.material3.TextButton(onClick = taildropViewModel::retryDiscovery) {
          Text(stringResource(R.string.wm_share_error) + " " + stringResource(R.string.try_again))
        }
    else androidx.compose.material3.LinearProgressIndicator()
    return
  }

  // Automatically request focus when the composable is displayed
  LaunchedEffect(Unit) {
    try {
      focusRequester.requestFocus()
    } catch (e: Exception) {
      TSLog.w(TAG, "Focus request failed: ${e.message}")
    }
  }

  val chosen = preferred?.let { peers?.find(it) }
  val retrying = remember(sender) { mutableStateOf<Tailcfg.Node?>(null) }
  val target = retrying.value
  if (target != null) {
    val current = peers?.find(target.StableID)
    val failedFiles = transfers.filter {
      it.PeerID == target.StableID && it.Finished && !it.Succeeded
    }
    if (current == null || failedFiles.isEmpty()) LaunchedEffect(target) { retrying.value = null }
    else
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { retrying.value = null },
            title = { Text(current.displayName) },
            text = {
              Column {
                Hint(stringResource(R.string.tools_pick_again))
                LazyColumn {
                  items(failedFiles, key = { it.ID }) { file ->
                    androidx.compose.material3.TextButton(
                        onClick = {
                          taildropViewModel.retryFile(current, file.ID)
                          retrying.value = null
                        },
                    ) {
                      Text(stringResource(R.string.tools_retry, file.Name))
                    }
                    androidx.compose.material3.TextButton(
                        onClick = {
                          replacement = current.StableID to file.ID
                          try {
                            chooseAgain.launch(arrayOf("*/*"))
                          } catch (_: ActivityNotFoundException) {
                            replacement = null
                            launchFailed()
                          }
                        },
                    ) {
                      Text(stringResource(R.string.tools_reselect))
                    }
                  }
                }
              }
            },
            confirmButton = {
              androidx.compose.material3.TextButton(onClick = { retrying.value = null }) {
                Text(stringResource(R.string.tools_done))
              }
            },
        )
  }
  TaildropScreen(
      state =
          TaildropUIState(
              running = ready,
              requestedTransfers = requestedTransfers,
              totalSize = taildropViewModel.totalSize,
              preferred = chosen,
              preferredUnavailable = peers != null && preferred != null && chosen == null,
              recent =
                  if (chosen == null) recent else recent.filterNot { it.StableID == preferred },
              other = if (chosen == null) other else other.filterNot { it.StableID == preferred },
              transfers = transfers,
          ),
      focusRequester = focusRequester,
      onShare = { peer ->
        if (transfers.any { it.PeerID == peer.StableID && it.Finished && !it.Succeeded })
            retrying.value = peer
        else if (sender != null && requestedTransfers.isNotEmpty())
            taildropViewModel.share(peer, sender)
      },
      onToggle = taildropViewModel::startVPN,
      transferStatusForPeer = taildropViewModel::transferStatusForPeer,
      getType = context.contentResolver::getType,
  )
}

// Creates the trailing status view for the peer list item depending on the state of
// any requested transfers.
@Composable
private fun TrailingContentForPeer(status: TaildropViewModel.PeerTransferStatus) {
  Column(modifier = Modifier.fillMaxHeight()) {
    when (status.state) {
      TransferState.SENDING -> {
        Text(
            stringResource(id = R.string.taildrop_sending),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (status.progress == null) androidx.compose.material3.CircularProgressIndicator()
        else {
          val progress by
              androidx.compose.animation.core.animateFloatAsState(
                  status.progress.toFloat(),
                  label = "Transfer progress",
              )
          androidx.compose.material3.CircularProgressIndicator(progress = { progress })
        }
      }
      TransferState.SENT -> CheckedIndicator()
      TransferState.FAILED ->
          Text(stringResource(id = R.string.try_again), color = MaterialTheme.colorScheme.primary)
    }
  }
}

@Composable
private fun FileSharePeerList(
    preferred: Tailcfg.Node?,
    recent: List<Tailcfg.Node>,
    other: List<Tailcfg.Node>,
    stateViewGenerator: @Composable (String) -> Unit,
    onShare: (Tailcfg.Node) -> Unit,
) {
  if (preferred == null && recent.isEmpty() && other.isEmpty()) {
    SectionDivider(stringResource(R.string.my_devices))
    Column(
        modifier = Modifier.padding(horizontal = 8.dp).fillMaxHeight(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Text(
          stringResource(R.string.no_devices_to_share_with),
          style = MaterialTheme.typography.titleMedium,
      )
    }
    return
  }

  LazyColumn {
    if (preferred != null) {
      item { SectionDivider(stringResource(R.string.taildrop_selected_device)) }
      item { PeerRow(preferred, stateViewGenerator, onShare) }
    }
    if (recent.isNotEmpty()) {
      item { SectionDivider(stringResource(R.string.taildrop_recently_used)) }
      items(recent) { PeerRow(it, stateViewGenerator, onShare) }
    }
    if (other.isNotEmpty()) {
      val title =
          if (preferred == null && recent.isEmpty()) R.string.my_devices
          else R.string.taildrop_all_devices
      item { SectionDivider(stringResource(title)) }
      items(other) { PeerRow(it, stateViewGenerator, onShare) }
    }
  }
}

@Composable
private fun PeerRow(
    peer: Tailcfg.Node,
    stateViewGenerator: @Composable (String) -> Unit,
    onShare: (Tailcfg.Node) -> Unit,
) {
  SettingsGroup(spaced = true) {
    PeerView(
        peer = peer,
        onClick = { onShare(peer) },
        subtitle = { peer.Hostinfo.OS ?: "" },
        trailingContent = { stateViewGenerator(peer.StableID) },
    )
  }
}

@Composable
private fun FileShareConnectView(onToggle: () -> Unit) {
  Column(
      modifier = Modifier.padding(horizontal = 16.dp).fillMaxHeight(),
      verticalArrangement = Arrangement.spacedBy(6.dp, alignment = Alignment.CenterVertically),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(
        stringResource(R.string.connect_to_your_tailnet_to_share_files),
        style = MaterialTheme.typography.titleMedium,
    )
    Spacer(modifier = Modifier.size(1.dp))
    PrimaryActionButton(onClick = onToggle) {
      Text(
          text = stringResource(id = R.string.connect),
          fontSize = MaterialTheme.typography.titleMedium.fontSize,
      )
    }
  }
}

@Composable
private fun FileShareHeader(
    fileTransfers: List<Ipn.OutgoingFile>,
    totalSize: Long?,
    getType: (Uri) -> String?,
) {
  Column(modifier = Modifier.padding(horizontal = 12.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconForTransfer(fileTransfers, getType)
      Column(modifier = Modifier.padding(horizontal = 8.dp)) {
        val share = fileTransfers.singleOrNull()?.inlineShare
        when {
          fileTransfers.isEmpty() ->
              Text(
                  stringResource(R.string.no_files_to_share),
                  style = MaterialTheme.typography.titleMedium,
              )
          share != null ->
              Text(
                  text = share.content,
                  style = MaterialTheme.typography.titleMedium,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
              )
          fileTransfers.size == 1 -> {
            Text(fileTransfers[0].Name, style = MaterialTheme.typography.titleMedium)
            totalSize?.let { FileSizeText(it) }
          }
          else -> {
            Text(
                stringResource(R.string.file_count, fileTransfers.size),
                style = MaterialTheme.typography.titleMedium,
            )
            totalSize?.let { FileSizeText(it) }
          }
        }
      }
    }
  }
}

@Composable
private fun FileSizeText(totalSize: Long) {
  Text(
      Formatter.formatFileSize(LocalContext.current, totalSize),
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.secondary,
  )
}

@Composable
private fun IconForTransfer(
    transfers: List<Ipn.OutgoingFile>,
    getType: (Uri) -> String?,
) {
  when (transfers.size) {
    0 ->
        Icon(
            painter = painterResource(R.drawable.warning),
            contentDescription = null,
            modifier = Modifier.size(32.dp),
        )
    1 -> {
      val only = transfers[0]
      val share = only.inlineShare
      if (share != null) {
        val resource =
            if (share.kind == InlineShare.Kind.URL) R.drawable.link else R.drawable.single_file
        Icon(
            painter = painterResource(resource),
            contentDescription = null,
            modifier = Modifier.size(40.dp),
        )
        return
      }
      // Show a thumbnail for single image shares.
      // The sending app answers this, so it can be slow or fail.
      val type by
          produceState<String?>(null, only.uri) {
            value = null
            value = withContext(Dispatchers.IO) { runCatching { getType(only.uri) }.getOrNull() }
          }
      if (type?.startsWith("image/") == true)
          AsyncImage(
              model = only.uri,
              contentDescription = null,
              modifier = Modifier.size(40.dp),
          )
      else
          Icon(
              painter = painterResource(R.drawable.single_file),
              contentDescription = null,
              modifier = Modifier.size(40.dp),
          )
    }
    else ->
        Icon(
            painter = painterResource(R.drawable.single_file),
            contentDescription = null,
            modifier = Modifier.size(40.dp),
        )
  }
}

private data class TaildropUIState(
    val running: Boolean,
    val requestedTransfers: List<Ipn.OutgoingFile>,
    val totalSize: Long?,
    val recent: List<Tailcfg.Node>,
    val other: List<Tailcfg.Node>,
    val transfers: List<Ipn.OutgoingFile>,
    val preferred: Tailcfg.Node? = null,
    val preferredUnavailable: Boolean = false,
)

@Composable
private fun TaildropScreen(
    state: TaildropUIState,
    focusRequester: FocusRequester,
    onShare: (Tailcfg.Node) -> Unit,
    onToggle: () -> Unit,
    transferStatusForPeer: (files: List<Ipn.OutgoingFile>) -> TaildropViewModel.PeerTransferStatus?,
    getType: (Uri) -> String?,
) {
  Column(modifier = Modifier.focusRequester(focusRequester).focusable()) {
    FileShareHeader(
        fileTransfers = state.requestedTransfers,
        totalSize = state.totalSize,
        getType = getType,
    )

    if (state.running) {
      if (state.preferredUnavailable) Hint(stringResource(R.string.wm_unavailable))
      FileSharePeerList(
          preferred = state.preferred,
          recent = state.recent,
          other = state.other,
          stateViewGenerator = { peerId ->
            val peerFiles = state.transfers.filter { it.PeerID == peerId }
            val status = transferStatusForPeer(peerFiles)
            if (status != null) {
              TrailingContentForPeer(status = status)
            }
          },
          onShare = onShare,
      )
    } else {
      FileShareConnectView(onToggle = onToggle)
    }
  }
}

@SuppressLint("UseKtx")
@Preview(showSystemUi = true)
@Composable
private fun TaildropPreview() {
  val node1 =
      Tailcfg.Node(
          ComputedName = "My node 1",
          Addresses = listOf("100.100.100.100", "::1", "node.taiilscale.ts.net"),
          Hostinfo = Tailcfg.Hostinfo(OS = "Android"),
      )
  val node2 =
      Tailcfg.Node(
          ComputedName = "My node 2",
          Addresses = listOf("100.100.100.100", "::1", "node.taiilscale.ts.net"),
          Hostinfo = Tailcfg.Hostinfo(OS = "macOS"),
      )
  val outgoingFile =
      Ipn.OutgoingFile(Name = "thing", DeclaredSize = 100L).apply {
        uri = "content://example.test/shared/file.txt".toUri()
      }
  AppTheme {
    TaildropScreen(
        state =
            TaildropUIState(
                running = true,
                requestedTransfers = listOf(outgoingFile),
                totalSize = 200L,
                recent = listOf(node1),
                other = listOf(node2),
                transfers = listOf(outgoingFile),
            ),
        focusRequester = remember { FocusRequester() },
        onShare = {},
        onToggle = {},
        transferStatusForPeer = { null },
        getType = { null },
    )
  }
}
