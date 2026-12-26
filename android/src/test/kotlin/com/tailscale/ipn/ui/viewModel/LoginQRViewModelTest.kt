// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock

class LoginQRViewModelTest {
  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun oversizedCustomLinkFailsAndDismissalClearsTheFailure() = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val browseToURL = MutableStateFlow<String?>("https://control.example/login/" + "a".repeat(4096))
    val model = LoginQRViewModel(browseToURL)
    try {
      assertEquals(LoginQRState.Loading, model.state.value)
      runCurrent()
      assertEquals(LoginQRState.Failed, model.state.value)
      browseToURL.value = null
      runCurrent()
      assertEquals(LoginQRState.Loading, model.state.value)
      browseToURL.value = ""
      runCurrent()
      assertEquals(LoginQRState.Failed, model.state.value)
    } finally {
      model.viewModelScope.cancel()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun onlyTailscaleLinksSupplyAnAdminConsoleCode() {
    val image = mock<ImageBitmap>()
    assertEquals(
        LoginQRState.Ready(image, "123456789"),
        loginQRState("https://login.tailscale.com/a/123456789") { image },
    )
    assertEquals(
        LoginQRState.Ready(image, null),
        loginQRState("https://control.example/a/123456789") { image },
    )
  }
}
