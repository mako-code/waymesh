// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tailscale.ipn.R
import com.tailscale.ipn.ShareActivity
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.dataSource.TaildropDataSourceImpl
import com.tailscale.ipn.ui.dataSource.currentTaildropSender
import com.tailscale.ipn.ui.dataSource.taildropSenders
import com.tailscale.ipn.ui.dataSource.withFailedSends
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.MainViewModel

@Composable
internal fun rememberFilePicker(peerId: String? = null): () -> Unit {
  val context = LocalContext.current
  val files =
      rememberLauncherForActivityResult(
          remember { ActivityResultContracts.OpenMultipleDocuments() },
      ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
          val share =
              Intent(context, ShareActivity::class.java).apply {
                action = Intent.ACTION_SEND_MULTIPLE
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                putExtra(ShareActivity.PREFERRED_PEER, peerId)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
              }
          context.startActivity(share)
        }
      }
  val launchFailed = rememberLaunchFailure()
  return {
    try {
      files.launch(arrayOf("*/*"))
    } catch (_: ActivityNotFoundException) {
      launchFailed()
    }
  }
}

@Composable
internal fun SendFilesButton(modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
  Button(
      onClick = onClick,
      modifier = modifier.heightIn(min = 50.dp),
      enabled = enabled,
  ) {
    Icon(painterResource(R.drawable.wm_send), null, Modifier.size(18.dp))
    Spacer(Modifier.width(8.dp))
    Text(stringResource(R.string.wm_send))
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferView(vm: MainViewModel, openDirectory: () -> Unit, back: () -> Unit) {
  val pending by vm.pendingTaildrop.pendingItems.collectAsStateWithLifecycle()
  val reported by Notifier.outgoingFiles.collectAsStateWithLifecycle()
  val failed by TaildropDataSourceImpl.failedSends.sends.collectAsStateWithLifecycle()
  val senders = remember { Notifier.netmap.taildropSenders() }
  val sender by
      senders.collectAsStateWithLifecycle(initialValue = Notifier.netmap.currentTaildropSender())
  val outgoing =
      remember(reported, failed, sender) {
        withFailedSends(reported.orEmpty(), failed, sender).takeLast(10)
      }
  val active by vm.isVpnActive.collectAsStateWithLifecycle()
  val context = LocalContext.current
  // The VPN can disconnect while the document picker is in front of this screen.
  val pickFiles = rememberFilePicker()
  val launchFailed = rememberLaunchFailure()
  SettingsPage(R.string.wm_taildrop, back) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
      NetworkHero(R.drawable.wm_send)
      if (active) SendFilesButton(Modifier.fillMaxWidth(), enabled = true, onClick = pickFiles)
      else
          Panel {
            Hint(stringResource(R.string.connect_to_vpn))
            SendFilesButton(
                modifier =
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                enabled = false,
                onClick = pickFiles,
            )
          }
      if (outgoing.isNotEmpty()) {
        SectionLabel(R.string.taildrop_file_transfers)
        Panel {
          outgoing.forEach { file ->
            ListItem(
                headlineContent = {
                  Text(file.Name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                },
                trailingContent = {
                  if (file.Finished)
                      Icon(
                          painterResource(
                              if (file.Succeeded) R.drawable.check_circle else R.drawable.warning,
                          ),
                          stringResource(
                              if (file.Succeeded) R.string.wm_sent
                              else R.string.taildrop_share_failed_short,
                          ),
                      )
                  else if (file.DeclaredSize > 0)
                      CircularProgressIndicator(
                          progress = { (file.Sent.toFloat() / file.DeclaredSize).coerceIn(0f, 1f) },
                      )
                  else CircularProgressIndicator()
                },
            )
          }
        }
      }
      SectionLabel(R.string.taildrop_received_sheet_title)
      Panel {
        if (pending.isNotEmpty())
            ListItemText(
                title =
                    pluralStringResource(
                        R.plurals.taildrop_pending_count,
                        pending.size,
                        pending.size,
                    ),
                onClick = { vm.pendingTaildrop.handleBannerTap(context) },
            )
        WaymeshLink(
            R.drawable.baseline_folder_open_24,
            R.string.taildrop_dir,
            openDirectory,
        )
        WaymeshLink(
            R.drawable.baseline_notifications_none_24,
            R.string.permission_post_notifications,
            {
              try {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                )
              } catch (_: ActivityNotFoundException) {
                launchFailed()
              } catch (_: SecurityException) {
                launchFailed()
              }
            },
        )
      }
    }
  }
  val show by vm.pendingTaildrop.isPresentingPendingItemsList.collectAsStateWithLifecycle()
  if (show)
      ModalBottomSheet(
          onDismissRequest = { vm.pendingTaildrop.isPresentingPendingItemsList.value = false },
      ) {
        InlineShareListSheet(viewModel = vm.pendingTaildrop)
      }
}
