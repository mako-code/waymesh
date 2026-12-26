// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLStreamHandler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateRequestTest {
  private class Connection(private val status: () -> Int) :
      HttpURLConnection(URL("https://github.com/download")) {
    val address =
        URL(
            null,
            url.toString(),
            object : URLStreamHandler() {
              override fun openConnection(url: URL) = this@Connection
            },
        )
    var disconnects = 0

    override fun connect() {}

    override fun disconnect() {
      disconnects++
    }

    override fun usingProxy() = false

    override fun getResponseCode() = status()

    override fun getInputStream() = ByteArrayInputStream(byteArrayOf(1))
  }

  @Test
  fun failedOpensAreDisconnectedAndForgotten() {
    val connection = Connection { throw SocketTimeoutException() }
    val request = UpdateRequest()
    assertThrows(SocketTimeoutException::class.java) {
      runBlocking { request.read(connection.address) { error("No response") } }
    }
    assertEquals(1, connection.disconnects)
    request.disconnect()
    assertEquals(1, connection.disconnects)
  }

  @Test
  fun aConcurrentCheckCannotStealTheDownloadCancellationHandle() = runBlocking {
    val download = UpdateRequest()
    val file = Connection { 200 }
    val check = Connection { 200 }
    download.read(file.address) {
      runBlocking {
        UpdateRequest().read(check.address) {
          download.disconnect()
          assertEquals(1, file.disconnects)
          assertEquals(0, check.disconnects)
        }
      }
    }
    assertEquals(1, check.disconnects)
  }
}
