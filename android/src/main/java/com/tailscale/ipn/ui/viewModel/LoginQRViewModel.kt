// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import com.tailscale.ipn.ui.dataSource.LoginQRDataSource
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class LoginQRViewModelFactory(
    private val dataSource: LoginQRDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(LoginQRViewModel::class.java)) {
      return LoginQRViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

internal sealed interface LoginQRState {
  data object Loading : LoginQRState

  data object Failed : LoginQRState

  data class Ready(val image: ImageBitmap, val numCode: String?) : LoginQRState
}

class LoginQRViewModel(dataSource: LoginQRDataSource) : ViewModel() {
  internal val state: StateFlow<LoginQRState> =
      dataSource.browseToURL
          .map { loginQRState(it) }
          .stateIn(viewModelScope, SharingStarted.Eagerly, LoginQRState.Loading)
}

internal fun loginQRState(
    url: String?,
    encode: (String) -> ImageBitmap? = { it.generateQRCode(200) },
): LoginQRState {
  if (url == null) return LoginQRState.Loading
  if (url.isBlank()) return LoginQRState.Failed
  val image = encode(url) ?: return LoginQRState.Failed
  val prefix = "https://login.tailscale.com/a/"
  val numCode = url.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
  return LoginQRState.Ready(image, numCode)
}

fun String.generateQRCode(size: Int, padding: Int = 0): ImageBitmap? {
  val qrCodeWriter = QRCodeWriter()

  val encodeHints = mapOf<EncodeHintType, Any?>(EncodeHintType.MARGIN to padding)

  val bitmapMatrix =
      try {
        qrCodeWriter.encode(this, BarcodeFormat.QR_CODE, size, size, encodeHints)
      } catch (ex: WriterException) {
        return null
      }

  val qrCode = createBitmap(size, size)

  for (x in 0 until size) {
    for (y in 0 until size) {
      val shouldColorPixel = bitmapMatrix?.get(x, y) ?: false
      val pixelColor = if (shouldColorPixel) Color.BLACK else Color.WHITE
      qrCode[x, y] = pixelColor
    }
  }

  return qrCode.asImageBitmap()
}
