// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.localapi

import android.content.Context
import com.tailscale.ipn.App
import com.tailscale.ipn.ui.model.BugReportID
import com.tailscale.ipn.ui.model.Favorites
import com.tailscale.ipn.ui.model.FavoritesRequest
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.ui.model.StableNodeID
import com.tailscale.ipn.ui.model.Tailcfg
import com.tailscale.ipn.ui.util.InputStreamAdapter
import com.tailscale.ipn.util.TSLog
import java.nio.charset.Charset
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.serializer
import libtailscale.FilePart

private object Endpoint {
  const val BUG_REPORT = "bugreport"
  const val DNS_CONFIG = "dns-config"
  const val PREFS = "prefs"
  const val FILE_TARGETS = "file-targets"
  const val START = "start"
  const val LOGIN_INTERACTIVE = "login-interactive"
  const val LOGOUT = "logout"
  const val PROFILES = "profiles/"
  const val PROFILES_CURRENT = "profiles/current"
  const val STATUS = "status"
  const val TKA_STATUS = "tka/status"
  const val PING = "ping"
  const val FILE_PUT = "file-put"
  const val ENABLE_EXIT_NODE = "set-use-exit-node-enabled"
  const val FAVORITES = "pins"
}

typealias StatusResponseHandler = (Result<IpnState.Status>) -> Unit

typealias TailnetLockStatusResponseHandler = (Result<IpnState.NetworkLockStatus>) -> Unit

typealias BugReportIdHandler = (Result<BugReportID>) -> Unit

typealias PrefsHandler = (Result<Ipn.Prefs>) -> Unit

typealias PingResultHandler = (Result<IpnState.PingResult>) -> Unit

/**
 * Client provides a mechanism for calling Go's LocalAPIClient. Every LocalAPI endpoint has a
 * corresponding method on this Client.
 */
class Client(
    private val scope: CoroutineScope,
    private val appProvider: () -> libtailscale.Application = { App.get().getLibtailscaleApp() },
) {
  private val TAG = Client::class.simpleName

  /**
   * Applies [prefs], then restarts the backend with WantRunning set. Start replaces every pref
   * except Persist, so this sends back the backend's own prefs JSON, which keeps the prefs the
   * Kotlin model lacks.
   */
  fun editPrefsAndStart(
      prefs: Ipn.MaskedPrefs,
      authKey: String?,
      responseHandler: (Result<Unit>) -> Unit,
  ) {
    val edit = Json.encodeToString(prefs).toByteArray()
    patch<JsonObject>(Endpoint.PREFS, edit) { result ->
      result
          .onFailure { responseHandler(Result.failure(it)) }
          .onSuccess { current ->
            val running = JsonObject(current + ("WantRunning" to JsonPrimitive(true)))
            val options = Ipn.Options(UpdatePrefs = running, AuthKey = authKey)
            post(
                Endpoint.START,
                Json.encodeToString(options).toByteArray(),
                responseHandler = responseHandler,
            )
          }
    }
  }

  fun status(responseHandler: StatusResponseHandler) {
    get(Endpoint.STATUS, responseHandler = responseHandler)
  }

  internal fun loginStatus(responseHandler: StatusResponseHandler) {
    get(Endpoint.STATUS + "?peers=false", responseHandler = responseHandler)
  }

  fun ping(peer: Tailcfg.Node, responseHandler: PingResultHandler) {
    val ip = (peer.primaryIPv4Address ?: peer.primaryIPv6Address).orEmpty()
    if (ip.isEmpty()) {
      responseHandler(Result.failure(Exception("No IP address for peer")))
      return
    }

    val path = "${Endpoint.PING}?ip=${ip}&type=disco"
    post(path, timeoutMillis = 2000L, responseHandler = responseHandler)
  }

  fun bugReportId(responseHandler: BugReportIdHandler) {
    post(Endpoint.BUG_REPORT, responseHandler = responseHandler)
  }

  fun prefs(responseHandler: PrefsHandler) {
    get(Endpoint.PREFS, responseHandler = responseHandler)
  }

  fun editPrefs(prefs: Ipn.MaskedPrefs, responseHandler: (Result<Ipn.Prefs>) -> Unit) {
    val body = Json.encodeToString(prefs).toByteArray()
    return patch(Endpoint.PREFS, body, responseHandler = responseHandler)
  }

  fun dnsConfig(responseHandler: (Result<Tailcfg.DNSConfig>) -> Unit) {
    get(Endpoint.DNS_CONFIG, responseHandler = responseHandler)
  }

  fun setUseExitNode(use: Boolean, responseHandler: (Result<Ipn.Prefs>) -> Unit) {
    val path = "${Endpoint.ENABLE_EXIT_NODE}?enabled=$use"
    return post(path, responseHandler = responseHandler)
  }

  fun profiles(responseHandler: (Result<List<IpnLocal.LoginProfile>>) -> Unit) {
    get(Endpoint.PROFILES, responseHandler = responseHandler)
  }

  fun currentProfile(responseHandler: (Result<IpnLocal.LoginProfile>) -> Unit) {
    return get(Endpoint.PROFILES_CURRENT, responseHandler = responseHandler)
  }

  fun addProfile(responseHandler: (Result<String>) -> Unit = {}) {
    return put(Endpoint.PROFILES, responseHandler = responseHandler)
  }

  fun deleteProfile(
      profile: IpnLocal.LoginProfile,
      responseHandler: (Result<String>) -> Unit = {},
  ) {
    return delete(Endpoint.PROFILES + profile.ID, responseHandler = responseHandler)
  }

  fun switchProfile(
      profile: IpnLocal.LoginProfile,
      responseHandler: (Result<String>) -> Unit = {},
  ) {
    return post(Endpoint.PROFILES + profile.ID, responseHandler = responseHandler)
  }

  fun startLoginInteractive(responseHandler: (Result<Unit>) -> Unit) {
    return post(Endpoint.LOGIN_INTERACTIVE, responseHandler = responseHandler)
  }

  fun logout(responseHandler: (Result<String>) -> Unit) {
    return post(Endpoint.LOGOUT, responseHandler = responseHandler)
  }

  fun tailnetLockStatus(responseHandler: TailnetLockStatusResponseHandler) {
    get(Endpoint.TKA_STATUS, responseHandler = responseHandler)
  }

  fun fileTargets(responseHandler: (Result<List<Ipn.FileTarget>>) -> Unit) {
    get(Endpoint.FILE_TARGETS, responseHandler = responseHandler)
  }

  fun putTaildropFiles(
      context: Context,
      peerId: StableNodeID,
      files: Collection<Ipn.OutgoingFile>,
      isCurrentSender: () -> Boolean,
      responseHandler: (Result<String>) -> Unit,
  ) {
    val manifest = Json.encodeToString(files.map { it.withEscapedName() })
    val parts = FileParts(isCurrentSender)
    parts.add(
        "manifest.json",
        InputStreamAdapter(manifest.byteInputStream(Charset.defaultCharset())),
        contentType = "application/json",
    )

    try {
      files.forEach { file ->
        val stream =
            file.inlineShare?.encoded()?.inputStream()
                ?: context.contentResolver.openInputStream(file.uri)
                ?: throw Exception("Error opening file stream")

        parts.add(
            file.withEscapedName().Name,
            InputStreamAdapter(stream, ::reportCloseFailure),
            file.DeclaredSize,
        )
      }
    } catch (e: Exception) {
      parts.close()
      val reason = "Error creating file upload body: ${e.javaClass.simpleName}"
      TSLog.e(TAG, reason)
      responseHandler(Result.failure(Exception(reason)))
      return
    }

    return postMultipart(
        "${Endpoint.FILE_PUT}/${peerId}",
        parts,
        responseHandler,
    )
  }

  // Favorites

  fun getFavorites(responseHandler: (Result<Favorites>) -> Unit) {
    get(Endpoint.FAVORITES, responseHandler = responseHandler)
  }

  fun setFavorites(favorites: FavoritesRequest, responseHandler: (Result<Favorites>) -> Unit) {
    val body = Json.encodeToString(favorites).toByteArray()
    return post(Endpoint.FAVORITES, body, responseHandler = responseHandler)
  }

  private inline fun <reified T> get(
      path: String,
      body: ByteArray? = null,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "GET",
            path = path,
            body = body,
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }

  private inline fun <reified T> put(
      path: String,
      body: ByteArray? = null,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "PUT",
            path = path,
            body = body,
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }

  private inline fun <reified T> post(
      path: String,
      body: ByteArray? = null,
      timeoutMillis: Long = 30000,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "POST",
            path = path,
            body = body,
            timeoutMillis = timeoutMillis,
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }

  private inline fun <reified T> postMultipart(
      path: String,
      parts: FileParts,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "POST",
            path = path,
            parts = parts,
            timeoutMillis = 24 * 60 * 60 * 1000, // 24 hours
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }

  private inline fun <reified T> patch(
      path: String,
      body: ByteArray? = null,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "PATCH",
            path = path,
            body = body,
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }

  private inline fun <reified T> delete(
      path: String,
      noinline responseHandler: (Result<T>) -> Unit,
  ) {
    Request(
            scope = scope,
            appProvider = appProvider,
            method = "DELETE",
            path = path,
            responseType = typeOf<T>(),
            responseHandler = responseHandler,
        )
        .execute()
  }
}

private class Request<T>(
    private val scope: CoroutineScope,
    private val appProvider: () -> libtailscale.Application,
    private val method: String,
    path: String,
    private val body: ByteArray? = null,
    private val parts: FileParts? = null,
    private val timeoutMillis: Long = 30000,
    private val responseType: KType,
    private val responseHandler: (Result<T>) -> Unit,
) {
  private val fullPath = "/localapi/v0/$path"
  private val endpoint = path.substringBefore('?').substringBefore('/')

  companion object {
    private const val TAG = "LocalAPIRequest"

    private val jsonDecoder = Json { ignoreUnknownKeys = true }
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun execute() {
    scope.launch(Dispatchers.IO) {
      val response: Result<T> =
          try {
            val app =
                try {
                  appProvider()
                } catch (e: Exception) {
                  // Initialization errors belong to the caller. No request has been sent yet.
                  TSLog.e(TAG, "Local API initialization failed: ${e.javaClass.simpleName}")
                  scope.launch { responseHandler(Result.failure(e)) }
                  return@launch
                }
            val resp =
                if (parts != null) {
                  // Opening the provider, dispatching to IO and obtaining the app can all block.
                  check(parts.isCurrentSender())
                  app.callLocalAPIMultipart(timeoutMillis, method, fullPath, parts)
                } else
                    app.callLocalAPI(
                        timeoutMillis,
                        method,
                        fullPath,
                        body?.let { InputStreamAdapter(it.inputStream()) },
                    )
            // Drain the Go pipe even on HTTP failure. Only successful bodies have the requested
            // schema.
            val respData = resp.bodyBytes() ?: ByteArray(0)
            val status = resp.statusCode()
            if (status >= 400) {
              Result.failure(Exception("HTTP $status"))
            } else {
              val value =
                  when (responseType) {
                    typeOf<String>() -> respData.decodeToString()
                    typeOf<Unit>() -> Unit
                    else ->
                        jsonDecoder.decodeFromStream(
                            Json.serializersModule.serializer(responseType),
                            respData.inputStream(),
                        )
                  }
              @Suppress("UNCHECKED_CAST") Result.success(value as T)
            }
          } catch (e: MissingFieldException) {
            // Decoder messages can include input excerpts and map keys. Keep only schema field
            // names.
            Result.failure(MissingFieldException(e.missingFields, responseType.toString()))
          } catch (e: SerializationException) {
            Result.failure(
                SerializationException("Invalid $responseType: ${e.javaClass.simpleName}"),
            )
          } catch (e: Exception) {
            // The Go timeout message can contain the full request (including the peer address).
            val message = e.message.orEmpty()
            val reason =
                when {
                  endpoint == Endpoint.LOGOUT && message in logoutTimeouts -> message
                  message.contains("timeout", ignoreCase = true) -> "timeout"
                  else -> e.javaClass.simpleName
                }
            Result.failure(Exception(reason))
          } finally {
            parts?.close()
          }
      response.onFailure { TSLog.e(TAG, "Local API $method $endpoint failed: ${it.message}") }
      scope.launch { responseHandler(response) }
    }
  }
}

private val logoutTimeouts =
    setOf(
            "no control connection observed",
            "control connection acquired",
            "control request written",
            "control response started",
        )
        .map { "timeout for /localapi/v0/logout ($it)" }

private fun reportCloseFailure(e: Exception) {
  TSLog.w("LocalAPIRequest", "Failed to close upload stream: ${e.javaClass.simpleName}")
}

// Keep ownership of the streams in Kotlin even if the request never reaches Go.
private class FileParts(val isCurrentSender: () -> Boolean) : libtailscale.FileParts {
  private class Part(
      val filename: String,
      val body: InputStreamAdapter,
      val contentLength: Long,
      val contentType: String,
  )

  private val parts = mutableListOf<Part>()

  fun add(
      filename: String,
      body: InputStreamAdapter,
      contentLength: Long = 0,
      contentType: String = "",
  ) {
    parts.add(Part(filename, body, contentLength, contentType))
  }

  override fun get(i: Int): FilePart {
    val part = parts[i]
    return FilePart().apply {
      filename = part.filename
      body = part.body
      contentLength = part.contentLength
      contentType = part.contentType
    }
  }

  override fun len(): Int {
    return parts.size
  }

  fun close() {
    for (part in parts) {
      try {
        part.body.close()
      } catch (e: Exception) {
        reportCloseFailure(e)
      }
    }
  }
}
