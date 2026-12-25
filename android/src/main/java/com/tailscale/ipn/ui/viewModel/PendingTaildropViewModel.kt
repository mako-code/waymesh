// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn.ui.viewModel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.notifier.TaildropNotifier
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.InlineShareConsumer
import com.tailscale.ipn.util.PendingInlineShare
import com.tailscale.ipn.util.ReceivedFiles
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

  fun consumeUri(uri: String) {
    if (unread.values.removeAll { it.FinalPath == uri }) files.value = unread.values.toList()
  }
}

class PendingTaildropViewModel : ViewModel() {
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
    viewModelScope.launch { ReceivedFiles.opened.collect(files::consumeUri) }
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
      is PendingTaildropItem.File ->
          files.consume(item.id) {
            cancelNotification(context, it)
            true
          }
      is PendingTaildropItem.InlineShareItem -> {
        if (Notifier.inlineShareInbox.value.none { it.id == item.id }) return
        InlineShareConsumer.dismiss(context, item.share)
        Notifier.removeInlineShare(item.share.id)
        TaildropNotifier.cancel(context, item.share.id)
      }
    }
  }

  private fun openFile(context: Context, partial: Ipn.PartialFile): Boolean {
    val opened = ReceivedFiles.open(context, ReceivedFiles.parse(partial.FinalPath))
    if (opened) cancelNotification(context, partial)
    return opened
  }

  private fun cancelNotification(context: Context, partial: Ipn.PartialFile) {
    partial.FinalPath?.let { TaildropNotifier.cancel(context, it) }
  }

  fun openTaildropFolder(context: Context) = ReceivedFiles.openFolder(context)
}
