// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.viewModel.SplitTunnelAppPickerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SplitTunnelAppPickerView(
    backToSettings: () -> Unit,
    model: SplitTunnelAppPickerViewModel = viewModel(),
) {
  val apps by model.installedApps.collectAsStateWithLifecycle()
  val rules by model.rules.collectAsStateWithLifecycle()
  val included by model.mdmIncludedPackages.collectAsStateWithLifecycle()
  val excluded by model.mdmExcludedPackages.collectAsStateWithLifecycle()
  val managed = !included.value.isNullOrEmpty() || !excluded.value.isNullOrEmpty()
  val dirty = !managed && model.changed(rules)
  var query by rememberSaveable { mutableStateOf("") }
  var selectedOnly by rememberSaveable { mutableStateOf(false) }
  var confirmSwitch by rememberSaveable { mutableStateOf(false) }
  var confirmDiscard by rememberSaveable { mutableStateOf(false) }
  val leave: () -> Unit = { if (dirty) confirmDiscard = true else backToSettings() }
  val context = LocalContext.current
  val apply: () -> Unit = {
    if (!model.save())
        android.widget.Toast.makeText(
                context,
                R.string.tools_review,
                android.widget.Toast.LENGTH_LONG,
            )
            .show()
    backToSettings()
  }
  BackHandler(enabled = dirty, onBack = leave)
  if (confirmSwitch)
      SwitchAlertDialog(
          rules.include,
          {
            model.changeMode()
            confirmSwitch = false
            selectedOnly = false
            query = ""
          },
          { confirmSwitch = false },
      )
  if (confirmDiscard)
      AlertDialog(
          title = { Text(stringResource(R.string.wm_discard_question)) },
          onDismissRequest = { confirmDiscard = false },
          confirmButton = {
            TextButton(
                onClick = {
                  confirmDiscard = false
                  backToSettings()
                },
            ) {
              Text(stringResource(R.string.wm_discard))
            }
          },
          dismissButton = {
            TextButton(onClick = { confirmDiscard = false }) {
              Text(stringResource(R.string.cancel))
            }
          },
      )
  val isTv = AndroidTVUtil.isAndroidTV()
  Scaffold(
      topBar = {
        Header(
            titleRes = R.string.split_tunneling,
            onBack = leave,
            isTv = isTv,
            actions = {
              // A remote reaches the button below the list only after every app.
              if (isTv && dirty && rules.valid)
                  TextButton(onClick = apply) { Text(stringResource(R.string.wm_apply)) }
            },
        )
      },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
      if (managed) {
        SettingsGroup(spaced = true) {
          Text(
              stringResource(
                  if (!excluded.value.isNullOrEmpty())
                      R.string.certain_apps_are_not_routed_via_tailscale
                  else R.string.only_specific_apps_are_routed_via_tailscale,
              ),
              Modifier.padding(20.dp),
          )
        }
        return@Column
      }
      val checked =
          remember(rules) { if (rules.include) rules.packages else rules.packages + model.locked }
      val count = remember(apps, checked) { apps.orEmpty().count { it.packageName in checked } }
      val results =
          remember(apps, checked, query, selectedOnly) {
            val term = query.trim()
            apps.orEmpty().filter {
              (!selectedOnly || it.packageName in checked) &&
                  (it.name.contains(term, true) || it.packageName.contains(term, true))
            }
          }
      LazyColumn(
          Modifier.weight(1f),
          contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
      ) {
        item {
          SettingsGroup(inset = false) {
            Column(Modifier.padding(16.dp)) {
              Text(
                  stringResource(
                      if (rules.include) R.string.count_included_apps
                      else R.string.count_excluded_apps,
                      count,
                  ),
                  style = MaterialTheme.typography.titleMedium,
              )
              Text(
                  stringResource(
                      if (rules.include) R.string.selected_apps_will_access_tailscale
                      else
                          R.string
                              .selected_apps_will_access_the_internet_directly_without_using_tailscale,
                  ),
                  Modifier.padding(top = 6.dp),
                  style = MaterialTheme.typography.bodyMedium,
              )
              TextButton(onClick = { confirmSwitch = true }) {
                Text(
                    stringResource(
                        if (rules.include) R.string.switch_to_select_to_exclude
                        else R.string.switch_to_select_to_include,
                    ),
                )
              }
            }
          }
          OutlinedTextField(
              query,
              { query = it },
              Modifier.fillMaxWidth().padding(top = 12.dp),
              singleLine = true,
              shape = RoundedCornerShape(20.dp),
              placeholder = { Text(stringResource(R.string.wm_search_apps)) },
              trailingIcon =
                  if (query.isEmpty()) null
                  else {
                    {
                      IconButton(onClick = { query = "" }) {
                        Icon(Icons.Filled.Clear, stringResource(R.string.wm_search_clear))
                      }
                    }
                  },
          )
          FilterChip(
              selectedOnly,
              { selectedOnly = !selectedOnly },
              { Text(stringResource(R.string.wm_selected)) },
          )
          if (apps == null) CircularProgressIndicator()
          else if (results.isEmpty())
              SettingsGroup(inset = false, spaced = true) {
                Hint(stringResource(R.string.wm_no_apps))
              }
        }
        settingsItems(results, key = { it.packageName }, inset = false) { app ->
          val enabled = app.packageName !in model.locked
          val selected = app.packageName in checked
          ListItem(
              modifier =
                  Modifier.toggleable(selected, enabled = enabled, role = Role.Checkbox) {
                    model.toggle(app.packageName)
                  },
              headlineContent = { Text(app.name) },
              supportingContent = {
                Text(
                    if (enabled) app.packageName else stringResource(R.string.wm_always_excluded),
                    style = MaterialTheme.typography.bodySmall,
                )
              },
              leadingContent = {
                PackageIcon(model.installedAppsManager.packageManager, app.packageName)
              },
              trailingContent = { Checkbox(selected, onCheckedChange = null, enabled = enabled) },
          )
        }
      }
      if (dirty) {
        if (!rules.valid)
            Text(stringResource(R.string.wm_select_one), Modifier.padding(horizontal = 20.dp))
        Button(
            onClick = apply,
            enabled = rules.valid,
            modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 50.dp),
        ) {
          Text(stringResource(R.string.wm_apply))
        }
      }
    }
  }
}

@Composable
private fun PackageIcon(manager: PackageManager, name: String) {
  val px = with(LocalDensity.current) { 36.dp.roundToPx() }
  val bitmap by
      produceState<ImageBitmap?>(null, name, px) {
        value =
            withContext(Dispatchers.IO) {
              try {
                manager.getApplicationIcon(name).toBitmap(px, px).asImageBitmap()
              } catch (_: PackageManager.NameNotFoundException) {
                null
              } // Uninstalled while scrolling.
            }
      }
  Box(Modifier.size(36.dp)) { bitmap?.let { Image(it, null, Modifier.fillMaxSize()) } }
}

@Composable
fun SwitchAlertDialog(allowSelected: Boolean, onConfirm: (() -> Unit), onDismiss: (() -> Unit)) {
  val switchString =
      stringResource(
          if (allowSelected) R.string.switch_to_select_to_exclude
          else R.string.switch_to_select_to_include,
      )
  val switchDescription =
      stringResource(
          if (allowSelected)
              R.string.selected_apps_will_access_the_internet_directly_without_using_tailscale
          else R.string.selected_apps_will_access_tailscale,
      )

  AlertDialog(
      title = { Text(text = "$switchString?") },
      text = {
        Text(
            text =
                stringResource(R.string.your_current_selection_will_be_cleared) +
                    "\n$switchDescription",
        )
      },
      onDismissRequest = onDismiss,
      confirmButton = { TextButton(onClick = onConfirm) { Text(text = switchString) } },
      dismissButton = {
        TextButton(onClick = onDismiss) { Text(text = stringResource(R.string.cancel)) }
      },
  )
}
