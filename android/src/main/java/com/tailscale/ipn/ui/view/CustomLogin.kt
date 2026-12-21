// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.components.Header
import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import com.tailscale.ipn.ui.dataSource.CustomControlURLLoginDataSource
import com.tailscale.ipn.ui.dataSource.authKeyHost
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.listItem
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.viewModel.CustomLoginNav
import com.tailscale.ipn.ui.viewModel.LoginWithAuthKeyViewModel
import com.tailscale.ipn.ui.viewModel.LoginWithAuthKeyViewModelFactory
import com.tailscale.ipn.ui.viewModel.LoginWithCustomControlURLViewModel
import com.tailscale.ipn.ui.viewModel.LoginWithCustomControlURLViewModelFactory

data class LoginViewStrings(
    var title: String,
    var explanation: String,
    var inputTitle: String,
    var placeholder: String,
    var note: String? = null,
)

@Composable
fun LoginWithCustomControlURLView(
    customLoginNav: CustomLoginNav,
    dataSource: CustomControlURLLoginDataSource,
) {
  val factory = remember(dataSource) { LoginWithCustomControlURLViewModelFactory(dataSource) }
  val loginWithCustomControlURLViewModel: LoginWithCustomControlURLViewModel =
      viewModel(factory = factory)
  val error by loginWithCustomControlURLViewModel.errorDialog.collectAsStateWithLifecycle()
  val submitting by loginWithCustomControlURLViewModel.submitting.collectAsStateWithLifecycle()

  val strings =
      LoginViewStrings(
          title = stringResource(id = R.string.custom_control_menu),
          explanation = stringResource(id = R.string.custom_control_menu_desc),
          inputTitle = stringResource(id = R.string.custom_control_url_title),
          placeholder = stringResource(id = R.string.custom_control_placeholder),
      )

  Scaffold(
      topBar = {
        Header(
            R.string.add_account,
            onBack = customLoginNav.backToSettings,
            isTv = AndroidTVUtil.isAndroidTV(),
        )
      },
  ) { innerPadding ->
    LoginView(
        innerPadding = innerPadding,
        strings = strings,
        submitting = submitting,
        onSubmitAction = {
          loginWithCustomControlURLViewModel.setControlURL(it, customLoginNav.onNavigateHome)
        },
    )
  }

  error?.let {
    ErrorDialog(type = it, action = { loginWithCustomControlURLViewModel.clearErrorDialog() })
  }
}

@Composable
fun LoginWithAuthKeyView(
    customLoginNav: CustomLoginNav,
    dataSource: AuthKeyLoginDataSource,
) {
  val factory = remember(dataSource) { LoginWithAuthKeyViewModelFactory(dataSource) }
  val loginWithAuthKeyViewModel: LoginWithAuthKeyViewModel = viewModel(factory = factory)
  val error by loginWithAuthKeyViewModel.errorDialog.collectAsStateWithLifecycle()
  val submitting by loginWithAuthKeyViewModel.submitting.collectAsStateWithLifecycle()

  val state by Notifier.state.collectAsStateWithLifecycle()
  val prefs by Notifier.prefs.collectAsStateWithLifecycle()
  val managedServer by MDMSettings.loginURL.flow.collectAsStateWithLifecycle()
  val host = authKeyHost(state, prefs?.ControlURL, managedServer.value)

  val strings =
      LoginViewStrings(
          title = stringResource(id = R.string.auth_key_title),
          explanation = stringResource(id = R.string.auth_key_explanation),
          inputTitle = stringResource(id = R.string.auth_key_input_title),
          placeholder = stringResource(id = R.string.auth_key_placeholder),
          note = stringResource(id = R.string.auth_key_server, host),
      )

  Scaffold(
      topBar = {
        Header(
            R.string.add_account,
            onBack = customLoginNav.backToSettings,
            isTv = AndroidTVUtil.isAndroidTV(),
        )
      },
  ) { innerPadding ->
    LoginView(
        innerPadding = innerPadding,
        strings = strings,
        submitting = submitting,
        onSubmitAction = {
          loginWithAuthKeyViewModel.setAuthKey(it, customLoginNav.onNavigateHome)
        },
        maskInput = true,
    )
  }

  // Show the error overlay if need be
  error?.let { ErrorDialog(type = it, action = { loginWithAuthKeyViewModel.clearErrorDialog() }) }
}

@Composable
private fun LoginView(
    innerPadding: PaddingValues = PaddingValues(16.dp),
    strings: LoginViewStrings,
    submitting: Boolean = false,
    maskInput: Boolean = false,
    onSubmitAction: (String) -> Unit,
) {
  var textVal by remember { mutableStateOf("") }

  Column(
      modifier =
          Modifier.padding(innerPadding)
              .fillMaxWidth()
              .imePadding()
              .verticalScroll(rememberScrollState())
              .padding(horizontal = 16.dp),
  ) {
    if (!AndroidTVUtil.isAndroidTV())
        com.tailscale.ipn.ui.components.NetworkHero(R.drawable.wm_server)
    SettingsGroup(inset = false) {
      ListItem(
          colors = MaterialTheme.colorScheme.listItem,
          headlineContent = { Text(text = strings.title) },
          supportingContent = {
            Column {
              Text(text = strings.explanation)
              strings.note?.let { Text(text = it) }
            }
          },
      )

      ListItem(
          colors = MaterialTheme.colorScheme.listItem,
          headlineContent = { Text(text = strings.inputTitle) },
          supportingContent = {
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                colors =
                    TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                    ),
                textStyle = MaterialTheme.typography.bodyMedium,
                visualTransformation =
                    if (maskInput) androidx.compose.ui.text.input.PasswordVisualTransformation()
                    else androidx.compose.ui.text.input.VisualTransformation.None,
                singleLine = true,
                value = textVal,
                onValueChange = { textVal = it },
                placeholder = {
                  Text(strings.placeholder, style = MaterialTheme.typography.bodySmall)
                },
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType =
                            if (maskInput) androidx.compose.ui.text.input.KeyboardType.Password
                            else androidx.compose.ui.text.input.KeyboardType.Uri,
                        capitalization = KeyboardCapitalization.None,
                        imeAction = ImeAction.Go,
                    ),
                keyboardActions =
                    KeyboardActions(
                        onGo = {
                          if (textVal.isNotBlank() && !submitting) onSubmitAction(textVal.trim())
                        },
                    ),
            )
          },
      )

      ListItem(
          colors = MaterialTheme.colorScheme.listItem,
          headlineContent = {
            Box(modifier = Modifier.fillMaxWidth()) {
              Button(
                  modifier = Modifier.fillMaxWidth(),
                  enabled = textVal.isNotBlank() && !submitting,
                  onClick = { onSubmitAction(textVal.trim()) },
                  content = { Text(stringResource(id = R.string.add_account_short)) },
              )
            }
          },
      )
    }
  }
}

@Preview(showSystemUi = true)
@Composable
private fun LoginPreview() {
  val strings =
      LoginViewStrings(
          title = stringResource(id = R.string.auth_key_title),
          explanation = stringResource(id = R.string.auth_key_explanation),
          inputTitle = stringResource(id = R.string.auth_key_input_title),
          placeholder = stringResource(id = R.string.auth_key_placeholder),
      )

  AppTheme {
    LoginView(
        strings = strings,
        onSubmitAction = {},
    )
  }
}
