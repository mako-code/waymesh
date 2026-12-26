// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.localapi

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.tailscale.ipn.awaitSingleCallback
import com.tailscale.ipn.ui.dataSource.FailedSends
import com.tailscale.ipn.ui.dataSource.TaildropAccount
import com.tailscale.ipn.ui.dataSource.currentTaildropSender
import com.tailscale.ipn.ui.dataSource.withFailedSends
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.InputStreamAdapter
import com.tailscale.ipn.util.InlineShare
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class ClientTest {
  private lateinit var originalLogWrapper: TSLog.LibtailscaleWrapper

  @Before
  fun setUp() {
    originalLogWrapper = TSLog.libtailscaleWrapper
    TSLog.libtailscaleWrapper = mock()
  }

  @After
  fun tearDown() {
    TSLog.libtailscaleWrapper = originalLogWrapper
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
      client.loginStatus { assertTrue(response.complete(it)) }
      return withTimeout(5_000) { response.await() }
    }

    assertSame(failures[0], request().exceptionOrNull())
    assertSame(failures[1], request().exceptionOrNull())
    assertEquals(2, calls)
  }

  private fun apiResponse(status: Long, body: String) =
      mock<libtailscale.LocalAPIResponse> {
        on { statusCode() } doReturn status
        on { bodyBytes() } doReturn body.toByteArray()
      }

  @Test
  fun profileRequestsUseTheCollectionAndTheDecodedProfileID() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val work =
        """{"ID":"p1","Name":"Work","Key":"profile-p1","LocalUserID":"",
           "UserProfile":{"ID":7,"LoginName":"alice@example.com"},
           "NetworkProfile":{"DomainName":"example.com","MagicDNSName":"example.ts.net"},
           "ControlURL":"https://control.example"}"""
    val profiles = apiResponse(200, "[$work]")
    val current = apiResponse(200, work)
    val empty = apiResponse(204, "")
    val created = apiResponse(201, "")
    whenever(app.callLocalAPI(any(), any(), any(), anyOrNull()))
        .thenReturn(profiles, empty, current, created, empty)

    withTimeout(5_000) {
      val profile = awaitSingleCallback(client::profiles).getOrThrow().single()
      assertEquals("Work", profile.Name)
      assertEquals(
          "",
          awaitSingleCallback<String> { client.switchProfile(profile, it) }.getOrThrow(),
      )
      val active = awaitSingleCallback(client::currentProfile).getOrThrow()
      assertEquals(profile.ID, active.ID)
      assertEquals("alice@example.com", active.UserProfile.LoginName)
      assertEquals("example.com", active.NetworkProfile?.tailnetNameForDisplay())
      assertEquals("control.example", active.customControlServerHostname())
      assertEquals("", awaitSingleCallback(client::addProfile).getOrThrow())
      assertEquals(
          "",
          awaitSingleCallback<String> { client.deleteProfile(profile, it) }.getOrThrow(),
      )
    }

    val calls = Mockito.inOrder(app)
    calls.verify(app).callLocalAPI(30_000L, "GET", "/localapi/v0/profiles/", null)
    calls.verify(app).callLocalAPI(30_000L, "POST", "/localapi/v0/profiles/p1", null)
    calls.verify(app).callLocalAPI(30_000L, "GET", "/localapi/v0/profiles/current", null)
    calls.verify(app).callLocalAPI(30_000L, "PUT", "/localapi/v0/profiles/", null)
    calls.verify(app).callLocalAPI(30_000L, "DELETE", "/localapi/v0/profiles/p1", null)
    Mockito.verifyNoMoreInteractions(app)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun profilesRequireAnIDButNoStorageOrWindowsOwnerFields() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val current =
        """{"ID":"p1","Name":"Work","UserProfile":{"ID":7},"ControlURL":"https://control.example"}"""
    val profiles = apiResponse(200, "[$current]")
    val active = apiResponse(200, current)
    val blank = apiResponse(200, """{"ID":"","Name":"","UserProfile":{}}""")
    val missingId = apiResponse(200, """{"Name":"Work","UserProfile":{"ID":7}}""")
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/profiles/", null)).thenReturn(profiles)
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/profiles/current", null))
        .thenReturn(active, blank, missingId)

    withTimeout(5_000) {
      val user = awaitSingleCallback(client::profiles).getOrThrow().single()
      assertEquals("p1", user.ID)
      val selected = awaitSingleCallback(client::currentProfile).getOrThrow()
      assertEquals(user, selected)
      assertEquals("control.example", selected.customControlServerHostname())
      assertTrue(awaitSingleCallback(client::currentProfile).getOrThrow().isEmpty())
      val failure = awaitSingleCallback(client::currentProfile).exceptionOrNull()
      assertEquals(listOf("ID"), (failure as MissingFieldException).missingFields)
    }
  }

  @Test
  fun loginStatusReturnsPendingLoginWithoutRequestingPeers() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val response =
        apiResponse(
            200,
            """{"Version":"1.106.7","TUN":true,"BackendState":"NeedsLogin",
               "AuthURL":"https://control.example/login","TailscaleIPs":null,"Health":[],
               "CertDomains":null,"ClientVersion":{"RunningLatest":true}}""",
        )
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/status?peers=false", null))
        .thenReturn(response)

    val status = withTimeout(5_000) { awaitSingleCallback(client::loginStatus) }.getOrThrow()
    assertEquals("NeedsLogin", status.BackendState)
    assertEquals("https://control.example/login", status.AuthURL)
  }

  @Test
  fun dnsConfigKeepsGlobalAndSplitResolversAlongsideFallbackMetadata() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val response =
        apiResponse(
            200,
            """{"Resolvers":[{"Addr":"192.0.2.1"}],"Nameservers":["192.0.2.1"],
               "Routes":{"work.example":[{"Addr":"192.0.2.2"}],"local.example":null},
               "FallbackResolvers":[{"Addr":"192.0.2.3"}],"Domains":["work.example"]}""",
        )
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/dns-config", null)).thenReturn(response)
    val config = withTimeout(5_000) { awaitSingleCallback(client::dnsConfig) }.getOrThrow()
    assertEquals("192.0.2.1", config.Resolvers!!.single().Addr)
    assertEquals("192.0.2.2", config.Routes!!.getValue("work.example")!!.single().Addr)
    assertNull(config.Routes!!.getValue("local.example"))
    assertEquals(listOf("work.example"), config.Domains)
  }

  @Test
  fun tailnetLockStatusRecognizesTheTrustedLocalKey() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val response =
        apiResponse(
            200,
            """{"Enabled":true,"PublicKey":"nlpub:ab","NodeKey":"nodekey:cd","NodeKeySigned":true,
               "TrustedKeys":[{"Key":"nlpub:ef"},{"Key":"nlpub:ab","Votes":1}],"StateID":18446744073709551615,
               "FilteredPeers":[{"Name":"other.example.com.","NodeKey":"nodekey:12",
                                 "TailscaleIPs":["100.64.0.2"]}]}""",
        )
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/tka/status", null)).thenReturn(response)

    val status = withTimeout(5_000) { awaitSingleCallback(client::tailnetLockStatus) }.getOrThrow()
    assertEquals(true, status.Enabled)
    assertEquals("nodekey:cd", status.NodeKey)
    assertEquals(true, status.NodeKeySigned)
    assertTrue(status.IsPublicKeyTrusted())
  }

  @Test
  fun fileTargetsDecodesPeerNodes() = runBlocking {
    val app = mock<libtailscale.Application>()
    val client = Client(this) { app }
    val targets =
        apiResponse(
            200,
            """[{"Node":{"StableID":"peer","Hostinfo":{"OS":"linux","Hostname":"storage",
                   "Distro":"debian","Services":[{"Proto":"tcp","Port":443}]}},
                 "PeerAPIURL":"http://100.64.0.2:80"}]""",
        )
    whenever(app.callLocalAPI(30_000L, "GET", "/localapi/v0/file-targets", null))
        .thenReturn(targets)

    val target =
        withTimeout(5_000) { awaitSingleCallback(client::fileTargets) }.getOrThrow().single()
    assertEquals("peer", target.Node.StableID)
    assertEquals("storage", target.Node.Hostinfo.Hostname)
    assertEquals("linux", target.Node.Hostinfo.OS)
    assertEquals("http://100.64.0.2:80", target.PeerAPIURL)
  }

  private fun failedPing(response: () -> libtailscale.LocalAPIResponse): Throwable = runBlocking {
    val app = mock<libtailscale.Application>()
    whenever(app.callLocalAPI(2_000L, "POST", "/localapi/v0/ping?ip=100.64.0.1&type=disco", null))
        .thenAnswer { response() }
    val result = CompletableDeferred<Result<IpnState.PingResult>>()
    Client(this) { app }
        .ping(Tailcfg.Node(Addresses = listOf("100.64.0.1/32"))) {
          result.complete(it)
        }
    val failure = withTimeout(5_000) { result.await() }.exceptionOrNull() ?: error("Ping succeeded")
    val log = argumentCaptor<String>()
    verify(TSLog.libtailscaleWrapper).sendLog(any(), log.capture())
    assertTrue(log.firstValue.contains("POST ping"))
    for (diagnostic in listOf(log.firstValue, failure.stackTraceToString())) {
      assertFalse(diagnostic.contains("100.64.0.1"))
      assertFalse(diagnostic.contains("private-body"))
    }
    failure
  }

  @Test
  fun httpFailureDrainsTheBodyWithoutReportingItAsASchemaError() {
    val response = apiResponse(403, """{"error":"private-body"}""")
    assertEquals("HTTP 403", failedPing { response }.message)
    verify(response).bodyBytes()
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun missingPingFieldReportsTheOriginalSchemaWithoutTheBody() {
    val response = apiResponse(200, """{"IP":"100.64.0.1","Err":"private-body"}""")
    val failure = failedPing { response } as MissingFieldException
    assertEquals(listOf("LatencySeconds"), failure.missingFields)
  }

  @Test
  fun malformedPingDoesNotTakeTimeoutClassificationFromTheBody() {
    val response = apiResponse(200, """{"LatencySeconds":"private-body timeout"}""")
    assertTrue(failedPing { response } is SerializationException)
  }

  @Test
  fun logoutPreservesKnownControlStage() = runBlocking {
    val app = mock<libtailscale.Application>()
    val message = "timeout for /localapi/v0/logout (control request written)"
    whenever(app.callLocalAPI(30_000L, "POST", "/localapi/v0/logout", null)).thenAnswer {
      throw IOException(message)
    }
    val result = CompletableDeferred<Result<String>>()
    Client(this) { app }.logout { result.complete(it) }
    assertEquals(message, withTimeout(5_000) { result.await() }.exceptionOrNull()?.message)
  }

  @Test
  fun timeoutKeepsItsClassificationWithoutLoggingTheQuery() {
    val failure = failedPing {
      throw IOException("timeout for /localapi/v0/ping?ip=100.64.0.1&type=disco")
    }
    assertEquals("timeout", failure.message)
  }

  @Test
  fun collidingControlIDsWhileProviderOpensCloseTheStreamAndStopTheBatch() = runBlocking {
    // Two control servers assigned the same IDs in registration order. Only the key differs.
    val self =
        Tailcfg.Node(
            ID = 1,
            StableID = "TESTCTRL00000001",
            User = 123,
            Key = "nodekey:" + "a".repeat(64),
        )
    val peer = Tailcfg.Node(ID = 2, StableID = "TESTCTRL00000002", User = 123, Online = true)
    val original = Netmap.NetworkMap(self, listOf(peer), "test", emptyMap())
    val other = original.copy(SelfNode = self.copy(Key = "nodekey:" + "b".repeat(64)))
    val current = MutableStateFlow<Netmap.NetworkMap?>(original)
    val sender = current.currentTaildropSender()!!
    val resolver = mock<ContentResolver>()
    val context = mock<Context> { on { contentResolver } doReturn resolver }
    val files =
        List(3) { i ->
          Ipn.OutgoingFile(Name = "$i.txt", DeclaredSize = 1)
              .apply { uri = mock() }
              .prepare(peer.StableID)
        }
    val first = mock<InputStream>()
    val blocked = mock<InputStream>()
    val opening = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    whenever(resolver.openInputStream(files[0].uri)).thenReturn(first)
    whenever(resolver.openInputStream(files[1].uri)).thenAnswer {
      opening.complete(Unit)
      check(release.await(5, TimeUnit.SECONDS))
      blocked
    }
    val app = mock<libtailscale.Application>()
    val response = mock<libtailscale.LocalAPIResponse> { on { statusCode() } doReturn 200L }
    whenever(app.callLocalAPIMultipart(any(), any(), any(), any())).thenReturn(response)
    val client = Client(this) { app }
    val failures = FailedSends()
    val completed = mutableListOf<Pair<String, Boolean>>()
    val recency = mutableListOf<TaildropAccount>()
    launch(Dispatchers.IO) {
      withTimeout(5_000) { opening.await() }
      current.value = other
      release.countDown()
    }
    Mockito.mockStatic(Uri::class.java).use { uris ->
      uris.`when`<String> { Uri.encode(any()) }.thenAnswer { it.getArgument<String>(0) }
      withTimeout(10_000) {
        failures.sendBatch(
            sender,
            files,
            currentSender = current::currentTaildropSender,
            completionHandler = { id, result ->
              completed += id to result.isSuccess
              // Restoring the account must not restart the rest of the batch.
              current.value = original
            },
            recordUsage = { recency += it },
        ) { file, isCurrentSender ->
          awaitSingleCallback { done ->
            client.putTaildropFiles(context, peer.StableID, listOf(file), isCurrentSender, done)
          }
        }
      }
    }
    val parts = argumentCaptor<libtailscale.FileParts>()
    verify(app)
        .callLocalAPIMultipart(
            eq(TimeUnit.HOURS.toMillis(24)),
            eq("POST"),
            eq("/localapi/v0/file-put/${peer.StableID}"),
            parts.capture(),
        )
    assertEquals(2, parts.firstValue.len())
    verify(first).close()
    verify(blocked).close()
    verify(resolver, never()).openInputStream(files[2].uri)
    assertEquals(files.mapIndexed { i, file -> file.ID to (i == 0) }, completed)
    assertEquals(files.drop(1).map { it.ID }, failures.sends.value.map { it.file.ID })
    assertEquals(listOf(sender.account), recency)
    val log = argumentCaptor<String>()
    verify(TSLog.libtailscaleWrapper).sendLog(any(), log.capture())
    assertFalse(log.firstValue.contains(self.Key))
    assertFalse(log.firstValue.contains(other.SelfNode.Key))
    current.value = other
    assertTrue(
        withFailedSends(emptyList(), failures.sends.value, current.currentTaildropSender())
            .isEmpty(),
    )
  }

  @Test
  fun multipartFilenameMatchesTheEscapedManifestEntry() = runBlocking {
    val app = mock<libtailscale.Application>()
    val response = mock<libtailscale.LocalAPIResponse> { on { statusCode() } doReturn 200L }
    val file =
        Ipn.OutgoingFile(Name = "50% off #1.txt", DeclaredSize = 4).apply {
          inlineShare = InlineShare(InlineShare.Kind.TEXT, "note")
        }
    val encoded = "50%25%20off%20%231.txt"
    whenever(app.callLocalAPIMultipart(any(), any(), any(), any())).thenAnswer { call ->
      // FileParts.get constructs a JNI object. Inspect the buffered entries before that boundary.
      fun field(target: Any, name: String) =
          target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
      val parts = field(call.getArgument<libtailscale.FileParts>(3), "parts") as List<*>
      val manifest = field(parts.first()!!, "body") as libtailscale.InputStream
      val entry = Json.parseToJsonElement(manifest.read()!!.decodeToString()).jsonArray.single()
      assertEquals(encoded, entry.jsonObject.getValue("Name").jsonPrimitive.content)
      assertEquals(encoded, field(parts[1]!!, "filename"))
      response
    }
    Mockito.mockStatic(Uri::class.java).use { uris ->
      uris.`when`<String> { Uri.encode(file.Name) }.thenReturn(encoded)
      val client = Client(this) { app }
      val context = mock<Context>()
      withTimeout(5_000) {
        awaitSingleCallback<String> { done ->
              client.putTaildropFiles(context, "peer", listOf(file), { true }, done)
            }
            .getOrThrow()
      }
      verify(app)
          .callLocalAPIMultipart(
              eq(TimeUnit.HOURS.toMillis(24)),
              eq("POST"),
              eq("/localapi/v0/file-put/peer"),
              any(),
          )
      uris.verify { Uri.encode(file.Name) }
    }
  }

  private enum class CancelAt {
    OPEN,
    BACKEND,
    SENDER_CHECK,
  }

  @Test
  fun cancellingDuringOpenClosesTheStreamWithoutDispatch() = assertCancelledUpload(CancelAt.OPEN)

  @Test
  fun cancellingDuringBackendResolutionClosesTheStreamWithoutDispatch() =
      assertCancelledUpload(CancelAt.BACKEND)

  @Test
  fun cancellingDuringTheSenderCheckClosesTheStreamWithoutDispatch() =
      assertCancelledUpload(CancelAt.SENDER_CHECK)

  private fun assertCancelledUpload(cancelAt: CancelAt) = runBlocking {
    val upload = Job()
    val app = mock<libtailscale.Application>()
    val client =
        Client(CoroutineScope(upload)) {
          if (cancelAt == CancelAt.BACKEND) upload.cancel()
          app
        }
    val resolver = mock<ContentResolver>()
    val context = mock<Context> { on { contentResolver } doReturn resolver }
    val file = Ipn.OutgoingFile(Name = "a.txt", DeclaredSize = 1).apply { uri = mock() }
    val stream = mock<InputStream>()
    val closed = CompletableDeferred<Unit>()
    whenever(stream.close()).thenAnswer { closed.complete(Unit) }
    whenever(resolver.openInputStream(file.uri)).thenAnswer {
      if (cancelAt == CancelAt.OPEN) upload.cancel()
      stream
    }
    fun isCurrentSender(): Boolean {
      if (cancelAt == CancelAt.SENDER_CHECK) upload.cancel()
      return true
    }
    Mockito.mockStatic(Uri::class.java).use { uris ->
      uris.`when`<String> { Uri.encode(file.Name) }.thenReturn(file.Name)
      client.putTaildropFiles(context, "peer", listOf(file), ::isCurrentSender) {
        error("Unexpected callback after cancellation")
      }
    }
    withTimeout(5_000) {
      closed.await()
      upload.join()
    }
    verify(stream).close()
    verifyNoInteractions(app)
  }

  @Test
  fun uploadRechecksTheSenderAfterDispatchAndResolvingTheBackend() = runBlocking {
    val resolver = mock<ContentResolver>()
    val context = mock<Context> { on { contentResolver } doReturn resolver }
    val file = Ipn.OutgoingFile(Name = "a.txt", DeclaredSize = 1).apply { uri = mock() }
    val stream = mock<InputStream>()
    whenever(resolver.openInputStream(file.uri)).thenReturn(stream)
    val app = mock<libtailscale.Application>()
    var sameSender = true
    val client =
        Client(this) {
          sameSender = false
          app
        }
    val result = CompletableDeferred<Result<String>>()
    Mockito.mockStatic(Uri::class.java).use { uris ->
      uris.`when`<String> { Uri.encode(file.Name) }.thenReturn(file.Name)
      client.putTaildropFiles(context, "peer", listOf(file), { sameSender }) { result.complete(it) }
      uris.verify { Uri.encode(file.Name) }
    }
    assertTrue(withTimeout(5_000) { result.await() }.isFailure)
    assertFalse(sameSender)
    verifyNoInteractions(app)
    verify(stream).close()
  }

  @Test
  fun uploadStreamReportsCloseFailureOnlyOnceAcrossGoAndRequestCleanup() {
    val stream = mock<InputStream>()
    val failure = IOException("close failed")
    doThrow(failure).whenever(stream).close()
    val errors = mutableListOf<Exception>()
    val adapter = InputStreamAdapter(stream) { errors.add(it) }
    adapter.close()
    adapter.close()
    verify(stream).close()
    assertEquals(listOf(failure), errors)
  }

  private fun pingPath(addresses: List<String>): String? = runBlocking {
    var path: String? = null
    val app = mock<libtailscale.Application>()
    whenever(app.callLocalAPI(eq(2_000L), eq("POST"), any(), isNull())).thenAnswer {
      path = it.getArgument(2)
      throw IllegalStateException("stop")
    }
    val response = CompletableDeferred<Result<IpnState.PingResult>>()
    Client(this) { app }.ping(Tailcfg.Node(Addresses = addresses)) { response.complete(it) }
    withTimeout(5_000) { response.await() }
    path
  }

  private fun libtailscale.InputStream.readJsonBody(): JsonObject =
      try {
        val bytes = generateSequence { read() }.reduce { a, b -> a + b }
        Json.parseToJsonElement(bytes.decodeToString()).jsonObject
      } finally {
        close()
      }

  @Test
  fun loginStartKeepsPrefsTheAppDoesNotModel() = runBlocking {
    val patched =
        """{"ControlURL":"https://control.example","Hostname":"box","WantRunning":false,
           "RunWebClient":true,"AdvertiseServices":["svc:web"],"AdvertiseTags":["tag:work"],
           "Config":{"UserProfile":{"ID":7,"LoginName":"alice@example.com"}},"ForceDaemon":true,
           "AutoUpdate":{"Check":false,"Apply":null},
           "FuturePref":{"items":[null,{"WantRunning":false}]}}"""
    for (authKey in listOf("tskey-auth", null)) {
      val started = CompletableDeferred<JsonObject>()
      val app = mock<libtailscale.Application>()
      whenever(app.callLocalAPI(eq(30_000L), eq("PATCH"), eq("/localapi/v0/prefs"), any()))
          .thenAnswer {
            val edit = it.getArgument<libtailscale.InputStream>(3).readJsonBody()
            assertEquals(
                Json.parseToJsonElement("""{"LoggedOutSet":true,"LoggedOut":false}"""),
                edit,
            )
            apiResponse(200, patched)
          }
      whenever(app.callLocalAPI(eq(30_000L), eq("POST"), eq("/localapi/v0/start"), any()))
          .thenAnswer {
            started.complete(it.getArgument<libtailscale.InputStream>(3).readJsonBody())
            apiResponse(204, "")
          }

      val client = Client(this) { app }
      val edit = Ipn.MaskedPrefs().apply { LoggedOut = false }
      withTimeout(5_000) {
        awaitSingleCallback<Unit> { client.editPrefsAndStart(edit, authKey, it) }.getOrThrow()
      }
      assertTrue("Login reported success without calling /start", started.isCompleted)
      val options = started.await()
      if (authKey == null) {
        assertEquals(setOf("UpdatePrefs"), options.keys)
      } else {
        assertEquals(setOf("AuthKey", "UpdatePrefs"), options.keys)
        assertEquals(JsonPrimitive(authKey), options["AuthKey"])
      }
      val prefs = options.getValue("UpdatePrefs").jsonObject
      assertEquals(JsonPrimitive(true), prefs["WantRunning"])
      assertEquals(
          Json.parseToJsonElement(patched).jsonObject - "WantRunning",
          prefs - "WantRunning",
      )
    }
  }

  @Test
  fun failedLoginEditDoesNotStartTheBackend() {
    val app = mock<libtailscale.Application>()
    val failure = apiResponse(403, """{"error":"forbidden"}""")
    whenever(app.callLocalAPI(eq(30_000L), eq("PATCH"), eq("/localapi/v0/prefs"), any()))
        .thenReturn(failure)
    val result = runBlocking {
      val client = Client(this) { app }
      withTimeout(5_000) {
        awaitSingleCallback<Unit> { client.editPrefsAndStart(Ipn.MaskedPrefs(), null, it) }
      }
    }
    assertEquals("HTTP 403", result.exceptionOrNull()?.message)
    verify(app).callLocalAPI(eq(30_000L), eq("PATCH"), eq("/localapi/v0/prefs"), any())
    Mockito.verifyNoMoreInteractions(app)
  }

  @Test
  fun pingUsesIPv4WhenAvailable() {
    assertEquals(
        "/localapi/v0/ping?ip=100.64.0.1&type=disco",
        pingPath(listOf("fd7a:115c:a1e0::1/128", "100.64.0.1/32")),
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
