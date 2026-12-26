// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import androidx.navigation.NavController
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.navigation.PeerDetailsRoute
import com.tailscale.ipn.ui.theme.off
import com.tailscale.ipn.ui.theme.on
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.peerForAction
import kotlinx.coroutines.delay

@Composable
fun SearchView(
    viewModel: MainViewModel,
    navController: NavController,
    onNavigateBack: () -> Unit,
    autoFocus: Boolean, // Pass true if coming from the main view, false otherwise.
) {
  val listState = rememberLazyListState()
  // This is a destination, so NavHost owns the Back gesture. A collapsible
  // search bar here would swallow Back and leave an empty destination.
  Column(
      Modifier.fillMaxSize()
          .background(MaterialTheme.colorScheme.background)
          .safeDrawingPadding()
          .imePadding(),
  ) {
    // Cursor and composing region changes belong to the input alone. The
    // list only needs to see results as the debounced filter publishes them.
    SearchInput(viewModel, listState, onNavigateBack, autoFocus)
    SearchResults(viewModel, listState, navController)
  }
}

@Composable
private fun SearchInput(
    viewModel: MainViewModel,
    listState: LazyListState,
    onNavigateBack: () -> Unit,
    autoFocus: Boolean,
) {
  // Use TextFieldValue to preserve text and cursor position.
  var searchFieldValue by
      rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }

  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val focusRequester = remember { FocusRequester() }
  val focusManager = LocalFocusManager.current

  DisposableEffect(viewModel) {
    viewModel.updateSearchTerm(searchFieldValue.text)
    onDispose { viewModel.updateSearchTerm("") }
  }

  // Wait for this destination to finish entering. A cancelled Back preview
  // must never summon the keyboard over the device details screen.
  LaunchedEffect(lifecycle, autoFocus) {
    if (autoFocus)
        lifecycle.withResumed {
          focusRequester.requestFocus()
          viewModel.disableSearchAutoFocus()
        }
  }

  fun update(value: TextFieldValue) {
    if (value.text != searchFieldValue.text) {
      viewModel.updateSearchTerm(value.text)
      // Avoid scheduling a full list remeasure on every keystroke while the
      // debounced result set is unchanged and already at the top.
      if (listState.canScrollBackward || listState.isScrollInProgress)
          listState.requestScrollToItem(0)
    }
    searchFieldValue = value
  }

  OutlinedTextField(
      value = searchFieldValue,
      onValueChange = ::update,
      modifier =
          Modifier.fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 8.dp)
              .focusRequester(focusRequester),
      shape = RoundedCornerShape(28.dp),
      singleLine = true,
      placeholder = { Text(stringResource(R.string.smart_search)) },
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
      keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
      leadingIcon = {
        IconButton(
            onClick = {
              if (lifecycle.currentState == Lifecycle.State.RESUMED) {
                focusManager.clearFocus()
                onNavigateBack()
              }
            },
        ) {
          Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
        }
      },
      trailingIcon = {
        if (searchFieldValue.text.isNotEmpty()) {
          IconButton(
              onClick = {
                update(TextFieldValue())
                focusRequester.requestFocus()
              },
          ) {
            Icon(Icons.Default.Clear, stringResource(R.string.clear_search))
          }
        }
      },
  )
}

@Composable
private fun SearchResults(
    viewModel: MainViewModel,
    listState: LazyListState,
    navController: NavController,
) {
  val results by viewModel.searchViewPeers.collectAsStateWithLifecycle()
  val self by viewModel.selfNode.collectAsStateWithLifecycle()
  val selfId = self?.StableID
  val filteredPeers = results?.groupsFor(selfId).orEmpty()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val focusManager = LocalFocusManager.current
  val match by viewModel.smartMatches.collectAsStateWithLifecycle()
  val query by viewModel.searchTerm.collectAsStateWithLifecycle()
  val connected by viewModel.isVpnActive.collectAsStateWithLifecycle()
  val resolved =
      match?.takeIf { connected && it.self == selfId && it.query == query }?.nodes.orEmpty()
  fun openDevice(id: String) {
    if (lifecycle.currentState != Lifecycle.State.RESUMED) return
    val peer = viewModel.peerForAction(selfId, id) ?: return
    focusManager.clearFocus()
    viewModel.disableSearchAutoFocus()
    navController.navigate(PeerDetailsRoute(peer.StableID))
  }
  if (filteredPeers.isEmpty() && resolved.isEmpty()) {
    // The index briefly starts empty on entry and when restoring a query.
    // Avoid flashing a false empty state during the navigation animation.
    var showEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
      delay(180)
      showEmpty = true
    }
    if (showEmpty)
        Text(
            stringResource(R.string.no_results),
            Modifier.padding(20.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    return
  }
  LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
    if (resolved.isNotEmpty()) {
      items(resolved, key = { "smart:" + it.StableID }) { peer ->
        val address = peer.rememberPrimaryAddress()
        SettingsGroup(spaced = true) {
          if (peer == resolved.first()) {
            com.tailscale.ipn.ui.util.Lists.MutedHeader(stringResource(R.string.smart_dns))
            if (resolved.size > 1) Hint(stringResource(R.string.smart_ambiguous))
          }
          Row(
              Modifier.fillMaxWidth()
                  .clickable { openDevice(peer.StableID) }
                  .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(Modifier.weight(1f)) {
              Text(peer.nameWithoutTrailingDot, style = MaterialTheme.typography.bodyMedium)
              Text(
                  address.orEmpty(),
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.primary,
              )
              Text(
                  stringResource(
                      if (peer.Online == true || peer.StableID == selfId) R.string.smart_local
                      else R.string.smart_offline,
                  ),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            CopyAddress(peer, address)
          }
        }
      }
    }
    val exact = resolved.mapTo(mutableSetOf()) { it.StableID }
    filteredPeers.forEach { group ->
      items(
          if (exact.isEmpty()) group.nodes else group.nodes.filterNot { it.StableID in exact },
          key = { it.StableID },
      ) { peer ->
        SettingsGroup(spaced = true) {
          SearchResult(
              name = peer.displayName,
              owner = group.sectionTitle(),
              address = peer.rememberPrimaryAddress(),
              connected = peer.Online == true || peer.StableID == selfId,
          ) {
            openDevice(peer.StableID)
          }
        }
      }
    }
  }
}

@Composable
private fun SearchResult(
    name: String,
    owner: String,
    address: String?,
    connected: Boolean,
    onClick: () -> Unit,
) {
  // The number of lines is known. A regular row avoids measuring the
  // supporting text's intrinsic height on every item entering the viewport.
  val colors = MaterialTheme.colorScheme
  Row(
      Modifier.fillMaxWidth()
          .clickable(onClick = onClick)
          .heightIn(min = if (address == null) 72.dp else 88.dp)
          .padding(horizontal = 16.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Spacer(Modifier.size(10.dp).background(if (connected) colors.on else colors.off, CircleShape))
    Column {
      Text(
          name,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          style = MaterialTheme.typography.bodyLarge,
          color = colors.onSurface,
      )
      val secondary = MaterialTheme.typography.bodyMedium
      Text(owner, style = secondary, color = colors.onSurfaceVariant)
      val offline = if (connected) null else stringResource(R.string.offline)
      val detail = listOfNotNull(address, offline).joinToString(" · ")
      if (detail.isNotEmpty()) Text(detail, style = secondary, color = colors.onSurfaceVariant)
    }
  }
}
