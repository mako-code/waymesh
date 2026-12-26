// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import com.tailscale.ipn.ui.components.ListItemExitNode
import com.tailscale.ipn.ui.dataSource.ExitNodePickerDataSource
import com.tailscale.ipn.ui.model.ExitNode
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.Lists
import com.tailscale.ipn.ui.util.LoadingIndicator
import com.tailscale.ipn.ui.util.flag
import com.tailscale.ipn.ui.viewModel.ExitNodePickerNav
import com.tailscale.ipn.ui.viewModel.ExitNodePickerViewModel
import com.tailscale.ipn.ui.viewModel.ExitNodePickerViewModelFactory
import java.util.Locale
import kotlin.String
import kotlinx.coroutines.launch

@Composable
fun MullvadExitNodePickerView(
    countryCode: String,
    exitNodePickerNav: ExitNodePickerNav,
    dataSource: ExitNodePickerDataSource,
) {
  val factory = remember(dataSource) { ExitNodePickerViewModelFactory(dataSource) }
  val exitNodePickerViewModel: ExitNodePickerViewModel = viewModel(factory = factory)

  val choices by exitNodePickerViewModel.choices.collectAsStateWithLifecycle()
  val isRunningExitNode by exitNodePickerViewModel.isRunningExitNode.collectAsStateWithLifecycle()
  val forcedExitNodeId by MDMSettings.exitNodeID.flow.collectAsStateWithLifecycle()
  val actionScope = rememberCoroutineScope()
  val reportFailure = rememberWriteFailure()

  val nodes = choices.mullvadNodesByCountryCode[countryCode].orEmpty()
  LoadingIndicator.Wrap {
    MullvadExitNodePickerScreen(
        state =
            MullvadExitNodePickerUIState(
                countryCode = countryCode,
                country = nodes.firstOrNull()?.country ?: Locale("", countryCode).displayCountry,
                best = choices.mullvadBestByCountry[countryCode],
                nodes = nodes,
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

private data class MullvadExitNodePickerUIState(
    val countryCode: String,
    val country: String,
    val best: ExitNode?,
    val nodes: List<ExitNode>,
    val loaded: Boolean,
    val forcedExitNodeId: String?,
    val isRunningExitNode: Boolean,
)

@Composable
private fun MullvadExitNodePickerScreen(
    state: MullvadExitNodePickerUIState,
    setExitNode: (ExitNode) -> Unit,
    nav: ExitNodePickerNav,
    isTv: Boolean,
) {
  Scaffold(
      topBar = {
        Header(
            title = { Text("${state.countryCode.flag()} ${state.country}") },
            onBack = nav.onNavigateBackToMullvad,
            isTv = isTv,
        )
      },
  ) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      if (state.loaded && state.nodes.isEmpty()) {
        item { Hint(stringResource(R.string.tools_no_exits)) }
      }
      if (
          state.best != null &&
              (state.nodes.size > 1 || state.nodes.singleOrNull()?.online == false)
      ) {
        item {
          SettingsGroup(spaced = true) {
            ListItemExitNode(
                node =
                    ExitNode(
                        id = state.best.id,
                        label = stringResource(R.string.best_available),
                        online = state.best.online,
                        selected = false,
                    ),
                forcedExitNodeId = state.forcedExitNodeId,
                isRunningExitNode = state.isRunningExitNode,
                setExitNode = setExitNode,
            )
          }
          Lists.SectionDivider()
        }
      }

      settingsItems(state.nodes) { node ->
        ListItemExitNode(
            node = node,
            forcedExitNodeId = state.forcedExitNodeId,
            isRunningExitNode = state.isRunningExitNode,
            setExitNode = setExitNode,
        )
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
    MullvadExitNodePickerScreen(
        state =
            MullvadExitNodePickerUIState(
                countryCode = "CA",
                country = "Canada",
                best = node2,
                nodes = listOf(node1, node2),
                loaded = true,
                forcedExitNodeId = "1",
                isRunningExitNode = true,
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
