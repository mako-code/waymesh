// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.ui.viewModel

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.TaildropDirectoryStore
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.notifier.TaildropNotifier
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.InlineShareConsumer
import com.tailscale.ipn.util.PendingInlineShare
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// A provider may reuse a URI when the same file is received again. Started
// distinguishes transfers, and the partial path stays stable across a rename.
private val Ipn.PartialFile.transferId: String
  get() = "$Started:${PartialPath?.ifBlank { null } ?: FinalPath?.ifBlank { null } ?: Name}"

// ShareFileHelper puts these in the inline share inbox instead.
private val Ipn.PartialFile.isInlineShare: Boolean
  get() = InlineShare.matches(Name) && maxOf(Received, DeclaredSize) <= InlineShare.MAX_BYTES

// Confined to the main thread. Go only reports the current transfers, so keep
// unread completions until acted on. Remember IDs from just the latest snapshot
// to avoid re-adding a consumed file while Go still reports it as complete.
internal class PendingFileQueue {
  private val unread = linkedMapOf<String, Ipn.PartialFile>()
  private var lastCompleted = emptySet<String>()
  private val files = MutableStateFlow<List<Ipn.PartialFile>>(emptyList())
  val pending: StateFlow<List<Ipn.PartialFile>> = files

  fun observe(incoming: List<Ipn.PartialFile>?) {
    if (incoming.isNullOrEmpty()) {
      lastCompleted = emptySet()
      return
    }
    val completed = mutableSetOf<String>()
    var changed = false
    for (file in incoming) {
      if (file.Done != true || file.Name.endsWith(".partial") || file.isInlineShare) continue
      val id = file.transferId
      completed.add(id)
      if (id in lastCompleted && id !in unread) continue
      if (unread[id] != file) {
        unread[id] = file
        changed = true
      }
    }
    lastCompleted = completed
    if (changed) files.value = unread.values.toList()
  }

  fun consume(id: String, open: (Ipn.PartialFile) -> Boolean) {
    val file = unread[id] ?: return
    if (!open(file)) return
    unread.remove(id)
    files.value = unread.values.toList()
  }
}

class PendingTaildropViewModel : ViewModel() {
  private val TAG = "PendingTaildropViewModel"

  sealed class PendingTaildropItem {
    abstract val id: String

    data class File(val partial: Ipn.PartialFile) : PendingTaildropItem() {
      override val id: String = partial.transferId
    }

    data class InlineShareItem(val share: PendingInlineShare) : PendingTaildropItem() {
      override val id: String = share.id
    }
  }

  private val files = PendingFileQueue()
  val pendingFiles = files.pending

  val pendingItems: StateFlow<List<PendingTaildropItem>> =
      Notifier.inlineShareInbox
          .combine(pendingFiles) { shares, files ->
            files.map { PendingTaildropItem.File(it) } +
                shares.map { PendingTaildropItem.InlineShareItem(it) }
          }
          .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

  val isPresentingPendingItemsList = MutableStateFlow(false)

  init {
    viewModelScope.launch { Notifier.incomingFiles.collect { files.observe(it) } }
    // Auto-dismiss the bottom sheet when the queue empties out, so the dismissal
    // tracks pendingItems instead of relying on a stale .value check after each consume.
    viewModelScope.launch {
      pendingItems.collect { items ->
        if (items.isEmpty()) isPresentingPendingItemsList.value = false
      }
    }
  }

  fun handleBannerTap(context: Context) {
    val items = pendingItems.value
    if (items.size >= 2) {
      isPresentingPendingItemsList.value = true
      return
    }
    items.firstOrNull()?.let { consume(context, it) }
  }

  fun consume(context: Context, item: PendingTaildropItem) {
    when (item) {
      is PendingTaildropItem.File -> files.consume(item.id) { openFile(context, it) }
      is PendingTaildropItem.InlineShareItem -> {
        if (Notifier.inlineShareInbox.value.none { it.id == item.id }) return
        // Leave the entry alone if nothing happened, so the user can retry.
        if (!InlineShareConsumer.consume(context, item.share)) return
        Notifier.removeInlineShare(item.share.id)
        TaildropNotifier.cancel(context, item.share.id)
      }
    }
  }

  fun dismiss(context: Context, item: PendingTaildropItem) {
    when (item) {
      is PendingTaildropItem.File -> files.consume(item.id) { true }
      is PendingTaildropItem.InlineShareItem -> {
        if (Notifier.inlineShareInbox.value.none { it.id == item.id }) return
        InlineShareConsumer.dismiss(context, item.share)
        Notifier.removeInlineShare(item.share.id)
        TaildropNotifier.cancel(context, item.share.id)
      }
    }
  }

  private fun openFile(context: Context, partial: Ipn.PartialFile): Boolean {
    val uri =
        partial.FinalPath?.takeIf { it.isNotBlank() }
            ?.let { runCatching { it.toUri() }.getOrNull() }
    if (uri == null) {
      openTaildropFolder(context)
      return false
    }
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: "*/*"
    val intent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(uri, mime)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    return try {
      context.startActivity(intent)
      true
    } catch (e: Exception) {
      TSLog.w(TAG, "openFile fallback to folder: ${e.javaClass.simpleName}")
      openTaildropFolder(context)
      false
    }
  }

  fun openTaildropFolder(context: Context) {
    val treeUri =
        runCatching { TaildropDirectoryStore.loadSavedDir() }.getOrNull()
            ?: run {
              TSLog.w(TAG, "openTaildropFolder: no saved Taildrop dir")
              return
            }
    val docUri =
        runCatching {
          DocumentsContract.buildDocumentUriUsingTree(
              treeUri,
              DocumentsContract.getTreeDocumentId(treeUri),
          )
        }
            .getOrNull() ?: treeUri
    val intent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(docUri, "vnd.android.document/directory")
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    try {
      context.startActivity(intent)
    } catch (e: Exception) {
      TSLog.w(TAG, "openTaildropFolder failed: $e")
    }
  }
}
