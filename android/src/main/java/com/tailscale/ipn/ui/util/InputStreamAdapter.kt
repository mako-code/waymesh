// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

class InputStreamAdapter
@JvmOverloads
constructor(
    private val inputStream: InputStream,
    private val onCloseFailure: (Exception) -> Unit = { throw it },
) : libtailscale.InputStream {
  private val closed = AtomicBoolean()

  override fun read(): ByteArray? {
    val b = ByteArray(4096)
    val i = inputStream.read(b)
    if (i == -1) {
      return null
    }
    return b.sliceArray(0..<i)
  }

  override fun close() {
    // Go may close a body concurrently with request cleanup, even while read is blocked.
    if (!closed.compareAndSet(false, true)) return
    try {
      inputStream.close()
    } catch (e: Exception) {
      onCloseFailure(e)
    }
  }
}
