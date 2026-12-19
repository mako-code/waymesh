// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.localapi

import android.util.Log
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ClientTest {
  private lateinit var androidLog: MockedStatic<Log>
  private lateinit var originalLogWrapper: TSLog.LibtailscaleWrapper

  @Before
  fun setUp() {
    androidLog = Mockito.mockStatic(Log::class.java)
    originalLogWrapper = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock()
  }

  @After
  fun tearDown() {
    TSLog.libtailscaleWrapper = originalLogWrapper
    androidLog.close()
  }

  @Test
  fun constructingClientDoesNotResolveApp() = runTest {
    var calls = 0
    Client(this) {
      calls++
      throw IllegalStateException("Unexpected initialization")
    }
    assertEquals(0, calls)
  }

  @Test
  fun providerFailureIsDeliveredToCallback() = runBlocking {
    val failure = IllegalStateException("Backend initialization failed")
    val response = CompletableDeferred<Result<IpnState.Status>>()
    val client = Client(this) { throw failure }

    client.status { response.complete(it) }

    val result = withTimeout(5_000) { response.await() }
    assertSame(failure, result.exceptionOrNull())
  }

  @Test
  fun providerIsResolvedForEachRequest() = runBlocking {
    val failures =
        listOf(
            IllegalStateException("First backend"),
            IllegalStateException("Second backend"),
        )
    var calls = 0
    val client = Client(this) { throw failures[calls++] }

    suspend fun request(): Result<IpnState.Status> {
      val response = CompletableDeferred<Result<IpnState.Status>>()
      client.status { response.complete(it) }
      return withTimeout(5_000) { response.await() }
    }

    assertSame(failures[0], request().exceptionOrNull())
    assertSame(failures[1], request().exceptionOrNull())
    assertEquals(2, calls)
  }

  private fun pingPath(addresses: List<String>): String? = runBlocking {
    var path: String? = null
    val app = mock<libtailscale.Application>()
    whenever(app.callLocalAPI(any(), any(), any(), anyOrNull())).thenAnswer {
      path = it.getArgument(2)
      throw IllegalStateException("stop")
    }
    val response = CompletableDeferred<Result<IpnState.PingResult>>()
    Client(this) { app }.ping(Tailcfg.Node(Addresses = addresses)) { response.complete(it) }
    withTimeout(5_000) { response.await() }
    path
  }

  @Test
  fun loginStartKeepsPrefsTheAppDoesNotModel() = runBlocking {
    val started = CompletableDeferred<JsonObject>()
    val app = mock<libtailscale.Application>()
    whenever(app.callLocalAPI(any(), any(), any(), anyOrNull())).thenAnswer {
      val path = it.getArgument<String>(2)
      val body = it.getArgument<libtailscale.InputStream?>(3)
      val reply =
          when (path) {
            "/localapi/v0/prefs" ->
                """{"ControlURL":"https://control.example","Hostname":"box","RunWebClient":true,"AdvertiseServices":["svc:web"],"WantRunning":false}"""
            "/localapi/v0/start" -> {
              val sent = generateSequence { body!!.read() }.reduce { a, b -> a + b }
              started.complete(Json.parseToJsonElement(sent.decodeToString()).jsonObject)
              ""
            }
            else -> error("unexpected $path")
          }
      mock<libtailscale.LocalAPIResponse> {
        on { statusCode() } doReturn if (path.endsWith("start")) 204L else 200L
        on { bodyBytes() } doReturn reply.toByteArray()
      }
    }
    val response = CompletableDeferred<Result<Unit>>()

    Client(this) { app }
        .editPrefsAndStart(Ipn.MaskedPrefs(), "tskey-auth") { response.complete(it) }

    assertTrue(withTimeout(5_000) { response.await() }.isSuccess)
    val options = started.await()
    assertEquals("tskey-auth", options["AuthKey"]?.jsonPrimitive?.content)
    val prefs = options["UpdatePrefs"]!!.jsonObject
    assertEquals("box", prefs["Hostname"]?.jsonPrimitive?.content)
    assertEquals(true, prefs["RunWebClient"]?.jsonPrimitive?.boolean)
    assertEquals("svc:web", prefs["AdvertiseServices"]?.jsonArray?.single()?.jsonPrimitive?.content)
    assertEquals(true, prefs["WantRunning"]?.jsonPrimitive?.boolean)
  }

  @Test
  fun pingUsesIPv4WhenAvailable() {
    assertEquals(
        "/localapi/v0/ping?ip=100.64.0.1&type=disco",
        pingPath(listOf("100.64.0.1/32", "fd7a:115c:a1e0::1/128")),
    )
  }

  @Test
  fun pingFallsBackToIPv6() {
    assertEquals(
        "/localapi/v0/ping?ip=fd7a:115c:a1e0::1&type=disco",
        pingPath(listOf("fd7a:115c:a1e0::1/128")),
    )
  }
}
