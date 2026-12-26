// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.dataSource.ExitNodePickerDataSource
import com.tailscale.ipn.ui.model.ExitNode
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.disabledListItem
import com.tailscale.ipn.ui.theme.listItem
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.util.flag
import com.tailscale.ipn.ui.viewModel.ExitNodePickerNav
import com.tailscale.ipn.ui.viewModel.ExitNodePickerViewModel
import com.tailscale.ipn.ui.viewModel.ExitNodePickerViewModelFactory
import com.tailscale.ipn.ui.viewModel.selected
import kotlinx.coroutines.launch

@Composable
fun MullvadExitNodePickerListView(
    exitNodePickerNav: ExitNodePickerNav,
    dataSource: ExitNodePickerDataSource,
) {
  val factory = remember(dataSource) { ExitNodePickerViewModelFactory(dataSource) }
  val exitNodePickerViewModel: ExitNodePickerViewModel = viewModel(factory = factory)
  val choices by exitNodePickerViewModel.choices.collectAsStateWithLifecycle()
  val isRunningExitNode by exitNodePickerViewModel.isRunningExitNode.collectAsStateWithLifecycle()
  val forcedExitNodeId by MDMSettings.exitNodeID.flow.collectAsStateWithLifecycle()
  val sortedCountries =
      choices.mullvadNodesByCountryCode.entries.toList().sortedBy {
        it.value.first().country.lowercase()
      }
  val actionScope = rememberCoroutineScope()
  val reportFailure = rememberWriteFailure()

  LoadingIndicator.Wrap {
    MullvadExitNodePickerListScreen(
        state =
            MullvadExitNodePickerListUIState(
                mullvadExitNodesSortedByCountry = sortedCountries,
                bestByCountry = choices.mullvadBestByCountry,
                loaded = choices.loaded,
                forcedExitNodeId = forcedExitNodeId.value,
                isRunningExitNode = isRunningExitNode,
            ),
        setExitNode = { node ->
          actionScope.launch {
            if (!LoadingIndicator.tryStart()) return@launch
            try {
              if (exitNodePickerViewModel.setExitNode(node).isFailure) {
                reportFailure()
                return@launch
              }
            } finally {
              LoadingIndicator.stop()
            }
            exitNodePickerNav.onNavigateBackHome()
          }
        },
        nav = exitNodePickerNav,
        isTv = AndroidTVUtil.isAndroidTV(),
    )
  }
}

private data class MullvadExitNodePickerListUIState(
    val mullvadExitNodesSortedByCountry: List<Map.Entry<String, List<ExitNode>>>,
    val bestByCountry: Map<String, ExitNode>,
    val loaded: Boolean,
    val forcedExitNodeId: String?,
    val isRunningExitNode: Boolean,
)

// The city row keeps its selection checkmark even if that peer goes offline.
internal fun mullvadSingleCityExit(nodes: List<ExitNode>, best: ExitNode?) =
    nodes.singleOrNull()?.let { city -> if (city.online) city else best?.takeIf { it.online } }

// Multi-city rows only open the list. A single city selects an exit directly.
internal fun mullvadCountryEnabled(
    nodes: List<ExitNode>,
    forcedExitNodeId: String?,
    isRunningExitNode: Boolean,
    best: ExitNode?,
) =
    nodes.size > 1 ||
        (mullvadSingleCityExit(nodes, best) != null &&
            forcedExitNodeId == null &&
            !isRunningExitNode)

@Composable
private fun MullvadExitNodePickerListScreen(
    state: MullvadExitNodePickerListUIState,
    setExitNode: (ExitNode) -> Unit,
    nav: ExitNodePickerNav,
    isTv: Boolean,
) {
  Scaffold(
      topBar = {
        Header(
            R.string.choose_mullvad_exit_node,
            onBack = nav.onNavigateBackToExitNodes,
            isTv = isTv,
        )
      },
  ) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      if (state.loaded && state.mullvadExitNodesSortedByCountry.isEmpty()) {
        item { Hint(stringResource(R.string.tools_no_exits)) }
      }
      settingsItems(state.mullvadExitNodesSortedByCountry) { (countryCode, nodes) ->
        val first = nodes.first()
        val best = state.bestByCountry[countryCode]
        val enabled =
            mullvadCountryEnabled(nodes, state.forcedExitNodeId, state.isRunningExitNode, best)

        Box {
          ListItem(
              modifier =
                  Modifier.clickable(enabled = enabled) {
                    if (nodes.size > 1) {
                      nav.onNavigateToMullvadCountry(countryCode)
                    } else {
                      mullvadSingleCityExit(nodes, best)?.let(setExitNode)
                    }
                  },
              colors =
                  if (enabled) MaterialTheme.colorScheme.listItem
                  else MaterialTheme.colorScheme.disabledListItem,
              leadingContent = {
                Text(
                    countryCode.flag(),
                    style = MaterialTheme.typography.titleLarge,
                )
              },
              headlineContent = {
                Text(first.country, style = MaterialTheme.typography.bodyMedium)
              },
              supportingContent = {
                Text(
                    if (nodes.size == 1) first.city
                    else "${nodes.size} ${stringResource(R.string.cities_available)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
              },
              trailingContent = {
                if (nodes.size > 1 && nodes.selected || first.selected) {
                  if (nodes.selected) {
                    Icon(
                        Icons.Outlined.Check,
                        contentDescription = stringResource(R.string.selected_exit_node),
                    )
                  }
                }
              },
          )
        }
      }
    }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun MullvadExitNodePickerPreview() {
  val node1 =
      ExitNode(
          id = "1",
          label = "Exit1",
          online = true,
          selected = true,
          mullvad = true,
          priority = 0,
          countryCode = "CA",
          country = "Canada",
          city = "Vancouver",
      )

  val node2 =
      ExitNode(
          id = "2",
          label = "Exit2",
          online = true,
          selected = false,
          mullvad = false,
          priority = 0,
          countryCode = "CA",
          country = "Canada",
          city = "Calgary",
      )

  AppTheme {
    MullvadExitNodePickerListScreen(
        state =
            MullvadExitNodePickerListUIState(
                mullvadExitNodesSortedByCountry =
                    mapOf("CA" to listOf(node1, node2)).entries.toList(),
                bestByCountry = mapOf("CA" to node1),
                loaded = true,
                forcedExitNodeId = null,
                isRunningExitNode = false,
            ),
        setExitNode = {},
        nav =
            ExitNodePickerNav(
                onNavigateBackHome = {},
                onNavigateBackToExitNodes = {},
                onNavigateToMullvad = {},
                onNavigateToMullvadInfo = {},
                onNavigateBackToMullvad = {},
                onNavigateToMullvadCountry = {},
                onNavigateToRunAsExitNode = {},
            ),
        isTv = false,
    )
  }
}
