// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import com.tailscale.ipn.App
import com.tailscale.ipn.AppSourceChecker
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.IPNService
import com.tailscale.ipn.R
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.toolsPrefs
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TSLog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val REPOSITORY = "mako-code/waymesh"
private const val DAY_MILLIS = 24 * 60 * 60 * 1000L

/** A published release that this phone can install. */
@Serializable
internal data class Release(
    val version: String,
    val url: String,
    val size: Long,
    val sha256: String,
) {
  val notes
    get() = "https://github.com/$REPOSITORY/releases/tag/v$version"
}

internal sealed interface UpdateState {
  data object Idle : UpdateState

  data object Checking : UpdateState

  data object UpToDate : UpdateState

  data class Available(val release: Release) : UpdateState

  data class Downloading(val release: Release, val bytes: Long) : UpdateState

  data class Installing(val release: Release) : UpdateState

  data class Failed(val release: Release?, @StringRes val reason: Int) : UpdateState
}

internal val UpdateState.release: Release?
  get() =
      when (this) {
        is UpdateState.Available -> release
        is UpdateState.Downloading -> release
        is UpdateState.Installing -> release
        is UpdateState.Failed -> release
        else -> null
      }

@Serializable
private data class GitHubRelease(
    val tag_name: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
private data class GitHubAsset(
    val name: String,
    val size: Long,
    val digest: String? = null,
    val browser_download_url: String,
)

private val json = Json { ignoreUnknownKeys = true }

private fun parseVersion(version: String): List<Int>? =
    Regex("""(\d{1,6})\.(\d{1,6})\.(\d{1,6})""").matchEntire(version)?.groupValues?.drop(1)?.map {
      it.toInt()
    }

internal fun isNewer(candidate: String, installed: String): Boolean {
  val new = parseVersion(candidate) ?: return false
  val old = parseVersion(installed) ?: return false
  for (i in new.indices) if (new[i] != old[i]) return new[i] > old[i]
  return false
}

/** The newest [version], and its [release] once a verifiable APK is published. */
internal data class Latest(val version: String?, val release: Release?)

internal fun parseLatest(body: String): Latest {
  val latest = json.decodeFromString<GitHubRelease>(body)
  val version = latest.tag_name.removePrefix("v")
  if (latest.draft || latest.prerelease || parseVersion(version) == null) return Latest(null, null)
  val apk = latest.assets.find { it.name == "Waymesh-$version.apk" }
  val sha256 = apk?.digest?.removePrefix("sha256:")?.lowercase().orEmpty()
  val expectedUrl =
      "https://github.com/$REPOSITORY/releases/download/${latest.tag_name}/${apk?.name}"
  if (
      apk == null ||
          apk.size <= 0 ||
          !Regex("[0-9a-f]{64}").matches(sha256) ||
          apk.browser_download_url != expectedUrl
  )
      return Latest(version, null)
  return Latest(version, Release(version, expectedUrl, apk.size, sha256))
}

/** GitHub redirects downloads to its file host. Never follow a redirect anywhere else. */
internal fun isTrustedUrl(url: URL): Boolean =
    url.protocol == "https" &&
        url.userInfo == null &&
        (url.port == -1 || url.port == 443) &&
        (url.host == "github.com" ||
            url.host == "api.github.com" ||
            url.host.endsWith(".githubusercontent.com"))

// A clock that moved backwards must not postpone checks indefinitely.
internal fun isCheckDue(now: Long, last: Long): Boolean = now - last !in 0 until DAY_MILLIS

internal class ChecksumException : IOException("The download does not match the release")

private class StorageException(cause: IOException) : IOException(cause)

private class ExitNodeException : IOException("The exit node is still on")

private fun sha256(hash: ByteArray) = hash.joinToString("") { "%02x".format(it) }

/** Copies exactly [size] bytes and throws unless they hash to [sha256]. */
internal fun copyVerified(
    input: InputStream,
    output: OutputStream,
    size: Long,
    sha256: String,
    onProgress: (Long) -> Unit,
) {
  val digest = MessageDigest.getInstance("SHA-256")
  val buffer = ByteArray(64 * 1024)
  var total = 0L
  while (true) {
    val count = input.read(buffer)
    if (count < 0) break
    total += count
    if (total > size) throw ChecksumException()
    digest.update(buffer, 0, count)
    output.write(buffer, 0, count)
    onProgress(total)
  }
  // A dropped connection can end the stream early without an error.
  if (total < size) throw IOException("The download ended early")
  if (sha256(digest.digest()) != sha256) throw ChecksumException()
}

/** One request, including redirects. Cancellation must never disconnect a later download. */
internal class UpdateRequest {
  @Volatile private var open: HttpURLConnection? = null

  fun disconnect() {
    open?.disconnect()
  }

  suspend fun <T> read(start: URL, body: (InputStream) -> T): T {
    var url = start
    repeat(5) {
      if (!isTrustedUrl(url)) throw IOException("Untrusted address")
      val connection = url.openConnection() as HttpURLConnection
      open = connection
      try {
        currentCoroutineContext().ensureActive()
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        // The default names the phone model and Android build.
        connection.setRequestProperty("User-Agent", "Waymesh")
        connection.setRequestProperty("Accept-Encoding", "identity")
        when (val code = connection.responseCode) {
          200 -> return connection.inputStream.use(body)
          301,
          302,
          303,
          307,
          308 -> {
            val location = connection.getHeaderField("Location")
            url = URL(url, location ?: throw IOException("Redirect without an address"))
          }
          else -> throw IOException("HTTP $code")
        }
      } finally {
        open = null
        connection.disconnect()
      }
    }
    throw IOException("Too many redirects")
  }
}

/** The activity and policy observer update this gate on the main thread. */
internal class UpdateLifecycle(
    private val managed: StateFlow<Boolean>,
    private val initialize: () -> Unit,
    private val withdraw: () -> Unit,
    private val restoreRelease: () -> Unit,
) {
  private var initialized = false
  @Volatile private var pause: CompletableDeferred<Unit>? = null
  private val _ready = MutableStateFlow(false)
  val ready: StateFlow<Boolean> = _ready

  suspend fun whileResumed(
      scope: CoroutineScope,
      reload: suspend () -> Unit,
      open: suspend () -> Unit,
  ) {
    reload()
    currentCoroutineContext().ensureActive()
    if (!initialized) {
      // Settings may become eligible without another resume. Restore orphaned sessions and start
      // observing even on a managed first open, before enabling any manual operation.
      initialize()
      initialized = true
      scope.launch(Dispatchers.Main.immediate) {
        managed.collect {
          if (!it) restoreRelease()
          _ready.value = pause != null && !it
          if (it) withdraw()
        }
      }
    }
    val paused = CompletableDeferred<Unit>()
    pause = paused
    _ready.value = !managed.value
    try {
      open()
    } finally {
      _ready.value = false
      pause = null
      paused.complete(Unit)
    }
  }

  /** A pause interrupts preparation and restores the VPN, leaving the verified session open. */
  suspend fun commitWhenReady(
      releaseExitNode: suspend (onStopping: () -> Unit) -> Boolean,
      restoreTunnel: suspend (onClosed: () -> Unit) -> Unit,
      commit: () -> Boolean,
  ) = coroutineScope {
    // Android removes the network rules shortly after each close. The timer belongs to the install
    // so it keeps running across a pause, even if the VPN cannot restart.
    var settling: Job? = null
    fun onClosed() {
      settling?.cancel()
      settling = launch(start = CoroutineStart.UNDISPATCHED) { delay(1_500) }
    }

    while (true) {
      ready.first { it }
      val paused = pause ?: continue
      var stopping = false
      val preparation =
          async(start = CoroutineStart.LAZY) {
            if (releaseExitNode { stopping = true }) onClosed()
            stopping = false
            settling?.join()
          }
      // Revoke the service's stop authorization on pause, even across a quick resume.
      val onPause = paused.invokeOnCompletion { preparation.cancel() }
      try {
        preparation.join()
      } finally {
        onPause.dispose()
      }
      if (!paused.isCompleted && ready.value) {
        preparation.await()
        if (commit()) return@coroutineScope
      }
      // If the service had already claimed the stop, restore may be first to observe the close.
      restoreTunnel { if (stopping) onClosed() }
    }
  }
}

/**
 * Finds, downloads and installs new releases from GitHub.
 *
 * Automatic checks start when the app enters the foreground and can finish after a pause. Android
 * accepts an update only from the same signer and asks the user to confirm it.
 */
internal object Updater {
  private const val TAG = "Updater"
  private const val AUTOMATIC = "updateChecks"
  private const val CHECKED_AT = "updateCheckedAt"
  private const val FOUND = "updateFound"
  private const val SESSION = "updateSession"

  // The production signing certificate, as published in SECURITY.md. Android would refuse the
  // release on a build signed with any other key, so do not offer it there.
  private const val SIGNER = "83533bc9e309a78eee50245dc233e2c4fb198ddda552bec102197f9b3050eac1"

  private val app
    get() = App.get()

  private val prefs
    get() = app.toolsPrefs()

  private val installer
    get() = app.packageManager.packageInstaller

  private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
  val state: StateFlow<UpdateState> = _state

  private val _automatic = MutableStateFlow(true)
  val automatic: StateFlow<Boolean> = _automatic

  /** Android's confirmation screen, for the activity to open once for this install. */
  private class Confirmation(val session: Int, val intent: Intent)

  private val confirmation = MutableStateFlow<Confirmation?>(null)

  private val lifecycle =
      UpdateLifecycle(MDMSettings.isMDMConfiguredFlow, ::initialize, ::withdraw, ::restoreRelease)
  val ready = lifecycle.ready
  private var checking: Job? = null
  private var installing: Job? = null
  private val installs = Mutex()
  private var pending: CompletableDeferred<Int>? = null
  private var downloadRequest: UpdateRequest? = null

  /** Stores and administrators update their own installs. */
  fun isSupported(context: Context): Boolean {
    if (BuildConfig.DEBUG || MDMSettings.isMDMConfigured) return false
    if (AppSourceChecker.getInstallSource(context) in setOf("googleplay", "fdroid", "amazon"))
        return false
    return isSignedForRelease(context)
  }

  @Suppress("DEPRECATION")
  @SuppressLint("PackageManagerGetSignatures") // Only compares this app's own certificate.
  private fun isSignedForRelease(context: Context): Boolean {
    val packages = context.packageManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        return packages.hasSigningCertificate(
            context.packageName,
            SIGNER.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            PackageManager.CERT_INPUT_SHA256,
        )
    val signer =
        packages
            .getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            .signatures
            ?.singleOrNull() ?: return false
    return sha256(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())) == SIGNER
  }

  suspend fun whileResumed(reload: suspend () -> Unit, confirm: (Intent) -> Unit) {
    lifecycle.whileResumed(app.applicationScope, reload) {
      onOpen()
      confirmation.filterNotNull().collect { prompt -> takeConfirmation(prompt)?.let(confirm) }
    }
  }

  @Synchronized
  private fun onOpen() {
    if (!busy() && UpdateReconnect.pending(prefs)) recover()
    if (!eligible()) {
      withdraw()
      return
    }
    // Keep a failure readable, and never disturb an install.
    val state = _state.value
    val idle =
        state is UpdateState.Idle || state is UpdateState.UpToDate || state is UpdateState.Available
    if (
        idle &&
            _automatic.value &&
            checking?.isActive != true &&
            isCheckDue(System.currentTimeMillis(), prefs.getLong(CHECKED_AT, 0))
    )
        check(quiet = true)
  }

  private fun eligible() = ready.value && isSupported(app)

  @Synchronized
  private fun takeConfirmation(prompt: Confirmation): Intent? {
    if (
        confirmation.value !== prompt ||
            pending == null ||
            installing?.isActive != true ||
            prefs.getInt(SESSION, -1) != prompt.session ||
            !eligible()
    )
        return null
    confirmation.value = null
    return prompt.intent
  }

  @Synchronized
  private fun withdraw() {
    checking?.cancel()
    cancel()
    _state.value = UpdateState.Idle
  }

  @Synchronized
  private fun initialize() {
    _automatic.value = prefs.getBoolean(AUTOMATIC, true)
    // An install that was still pending when Android ended the process. Opening the app closed
    // Android's prompt.
    prefs
        .getInt(SESSION, -1)
        .takeIf { it != -1 && pending == null }
        ?.let {
          forgetSession()
          abandon(it)
        }
  }

  @Synchronized
  private fun restoreRelease() {
    if (_state.value !is UpdateState.Idle || !isSupported(app)) return
    val found =
        prefs.getString(FOUND, null)?.let {
          runCatching { json.decodeFromString<Release>(it) }.getOrNull()
        }
    if (found != null && isNewer(found.version, BuildConfig.VERSION_NAME))
        _state.value = UpdateState.Available(found)
  }

  @Synchronized
  fun setAutomatic(enabled: Boolean) {
    if (!eligible()) return
    prefs.edit { putBoolean(AUTOMATIC, enabled) }
    _automatic.value = enabled
  }

  /** A [quiet] check reports only a new version. A manual one replaces it. */
  @Synchronized
  fun check(quiet: Boolean = false) {
    if (!eligible() || busy()) return
    checking?.cancel()
    val before = _state.value
    if (!quiet) _state.value = UpdateState.Checking
    // Count failed attempts too, or every return to the app would try again.
    prefs.edit { putLong(CHECKED_AT, System.currentTimeMillis()) }
    checking =
        app.applicationScope.launch(Dispatchers.IO) {
          val latest =
              try {
                fetchLatest()
              } catch (e: Exception) {
                ensureActive()
                TSLog.w(TAG, "Update check failed: ${e.javaClass.simpleName}")
                publish(
                    if (quiet) before
                    else UpdateState.Failed(before.release, R.string.update_failed_network),
                )
                return@launch
              }
          val newer = latest.version?.let { isNewer(it, BuildConfig.VERSION_NAME) } == true
          val next =
              when {
                newer && latest.release != null -> UpdateState.Available(latest.release)
                quiet -> if (newer) before else UpdateState.Idle
                // Published a moment ago, with the APK still uploading.
                newer -> UpdateState.Failed(null, R.string.update_failed_incomplete)
                else -> UpdateState.UpToDate
              }
          publish(next) {
            if (!newer || latest.release != null)
                prefs.edit {
                  putString(FOUND, latest.release.takeIf { newer }?.let(json::encodeToString))
                }
          }
        }
  }

  // A cancelled job can still be finishing a blocked read. It must not report over its successor.
  private suspend inline fun publish(state: UpdateState, persist: () -> Unit = {}) {
    val context = currentCoroutineContext()
    synchronized(this) {
      if (!context.isActive) return
      persist()
      _state.value = state
    }
  }

  private fun busy() =
      _state.value is UpdateState.Downloading || _state.value is UpdateState.Installing

  @Synchronized
  fun install() {
    if (!eligible() || busy()) return
    val release = _state.value.release ?: return
    checking?.cancel()
    val request = UpdateRequest()
    downloadRequest = request
    _state.value = UpdateState.Downloading(release, 0)
    installing =
        app.applicationScope.launch(Dispatchers.IO) {
          // A retry must wait for the previous attempt to release its session and restore the VPN.
          installs.withLock { install(release, request) }
        }
  }

  private suspend fun install(release: Release, request: UpdateRequest) {
    val context = currentCoroutineContext()
    val result = CompletableDeferred<Int>()
    var session = -1
    try {
      context.ensureActive()
      kotlin.check(isSupported(app))
      // Space reserved by a download that died with an earlier process.
      for (old in installer.mySessions) abandon(old.sessionId)
      session = createSession(release)
      installer.openSession(session).use { target ->
        download(release, target, request)
        val sender = statusSender(session)
        lifecycle.commitWhenReady({ releaseExitNode(session, it) }, ::restoreTunnel) {
          synchronized(this) {
            context.ensureActive()
            kotlin.check(isSupported(app))
            prefs.edit { putInt(SESSION, session) }
            if (!ready.value) {
              forgetSession()
              return@commitWhenReady false
            }
            pending = result
            _state.value = UpdateState.Installing(release)
          }
          // Binder may block. Keep cancel() responsive and this job responsible for cleanup
          // until Android returns a final result, even if cancellation races commit().
          context.ensureActive()
          target.commit(sender)
          true
        }
      }
      if (result.await() == PackageInstaller.STATUS_SUCCESS) return
    } catch (e: Exception) {
      synchronized(this) { if (pending === result) forgetSession() }
      if (session != -1 && !result.isCompleted) abandon(session)
      if (!result.isCompleted) publish(UpdateState.Failed(release, failureMessage(e)))
      if (e !is CancellationException) TSLog.w(TAG, "Update failed: ${e.javaClass.simpleName}")
    }
    withContext(NonCancellable) { restoreTunnel() }
  }

  /** Stops a download, or withdraws an install that Android is still asking about. */
  @Synchronized
  fun cancel() {
    if (!busy()) return
    val release = _state.value.release ?: return
    val request = downloadRequest
    downloadRequest = null
    installing?.cancel()
    if (pending != null) forgetSession()
    _state.value = UpdateState.Available(release)
    if (request != null) app.applicationScope.launch(Dispatchers.IO) { request.disconnect() }
  }

  private fun forgetSession() {
    prefs.edit { remove(SESSION) }
    pending = null
    confirmation.value = null
  }

  private fun createSession(release: Release): Int {
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
    params.setAppPackageName(app.packageName)
    params.setSize(release.size)
    params.setInstallReason(PackageManager.INSTALL_REASON_USER)
    // Android can skip its confirmation when an app updates itself.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
    return reservingSpace { installer.createSession(params) }
  }

  // Android reserves the space up front, and reports a full disk only as a plain IOException.
  private inline fun <T> reservingSpace(block: () -> T): T =
      try {
        block()
      } catch (e: IOException) {
        throw StorageException(e)
      }

  private fun abandon(session: Int) {
    runCatching { installer.abandonSession(session) }
  }

  private fun failureMessage(e: Exception): Int =
      when (e) {
        is ChecksumException -> R.string.update_failed_checksum
        is StorageException -> R.string.update_failed_storage
        is ExitNodeException -> R.string.update_failed_exit
        is IOException -> R.string.update_failed_network
        else -> R.string.update_failed_install
      }

  private suspend fun download(
      release: Release,
      target: PackageInstaller.Session,
      request: UpdateRequest,
  ) {
    val context = currentCoroutineContext()
    request.read(URL(release.url)) { input ->
      reservingSpace { target.openWrite("waymesh.apk", 0, release.size) }
          .use { output ->
            var shown = 0L
            copyVerified(input, output, release.size, release.sha256) { bytes ->
              context.ensureActive()
              // One percent at a time is enough for a progress bar.
              if (bytes - shown >= release.size / 100 || bytes == release.size) {
                shown = bytes
                synchronized(this) {
                  if (context.isActive) _state.value = UpdateState.Downloading(release, bytes)
                }
              }
            }
            target.fsync(output)
          }
    }
  }

  private suspend fun fetchLatest(): Latest =
      UpdateRequest().read(URL("https://api.github.com/repos/$REPOSITORY/releases/latest")) { input
        ->
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          body.write(buffer, 0, count)
          if (body.size() > 1024 * 1024) throw IOException("Unexpected response size")
        }
        parseLatest(body.toString("UTF-8"))
      }

  // Android 10 and later can cut an app off from the network when it is replaced while its VPN
  // carries all traffic, until the phone restarts. Disconnect first. The VPN returns after the
  // update.
  private suspend fun releaseExitNode(session: Int, onStopping: () -> Unit): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    val active = app.getAppScopedViewModel().vpnActive
    if (Notifier.prefs.value?.activeExitNodeID == null) return false
    return UpdateReconnect.stop(prefs, active, session, ready) {
      // A pause can race the durable recovery write in stop().
      if (!ready.value) throw CancellationException("Paused before stopping the VPN")
      onStopping()
      isSupported(app) &&
          app.startService(
              Intent(app, IPNService::class.java)
                  .setAction(IPNService.ACTION_STOP_FOR_UPDATE)
                  .putExtra(UpdateReconnect.STOP_SESSION, session),
          ) != null
    }
  }

  private fun recover() {
    app.applicationScope.launch { installs.withLock { restoreTunnel() } }
  }

  private suspend fun restoreTunnel(onClosed: () -> Unit = {}) {
    UpdateReconnect.restore(prefs, app.getAppScopedViewModel().vpnActive) {
      onClosed()
      Everyday.reconnectAfterUpdate(app, wasActive = true)
    }
  }

  private fun statusSender(session: Int) =
      PendingIntent.getBroadcast(
              app,
              session,
              Intent(app, UpdateReceiver::class.java),
              // The installer adds its result to this intent.
              PendingIntent.FLAG_UPDATE_CURRENT or
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE
                  else 0,
          )
          .intentSender

  @Synchronized
  internal fun onInstallStatus(session: Int, status: Int, confirm: Intent?) {
    // An abandoned session still reports that it ended.
    if (session < 0 || session != prefs.getInt(SESSION, -1)) return
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
      if (!isSupported(app)) withdraw()
      else if (pending != null && installing?.isActive == true && confirm != null)
          confirmation.value = Confirmation(session, confirm)
      return
    }
    val result = pending
    forgetSession()
    result?.complete(status)
    // On success Android has already replaced this process.
    if (status == PackageInstaller.STATUS_SUCCESS) return
    TSLog.w(TAG, "Android did not install the update: $status")
    val release = _state.value.release
    _state.value =
        when (status) {
          PackageInstaller.STATUS_FAILURE_ABORTED ->
              release?.let(UpdateState::Available) ?: UpdateState.Idle
          PackageInstaller.STATUS_FAILURE_STORAGE ->
              UpdateState.Failed(release, R.string.update_failed_storage)
          else -> UpdateState.Failed(release, R.string.update_failed_install)
        }
    // This broadcast may have started a new process with no live install job.
    if (result == null) recover()
  }
}

// Only the live install can authorize a stop. Recovery survives that job and even process death.
internal object UpdateReconnect {
  private const val KEY = "updateReconnect"
  private const val TUNNEL_TIMEOUT_MS = 5_000L
  const val STOP_SESSION = "updateSession"

  private class Stop(val session: Int, val owner: Job, val ready: StateFlow<Boolean>) {
    var claimed = false
  }

  private val stopping = MutableStateFlow<Stop?>(null)
  private val starting = MutableStateFlow(false)

  fun pending(prefs: SharedPreferences) = prefs.getBoolean(KEY, false)

  @Synchronized
  fun clear(prefs: SharedPreferences) {
    // Retire the request before waking any restore or retry waiting for this stop.
    if (pending(prefs)) prefs.edit { remove(KEY) }
    stopping.value = null
    starting.value = false
  }

  @Synchronized
  fun onTunnelActive(prefs: SharedPreferences) {
    // Repeated reports from the tunnel we're closing aren't a successful restart.
    if (stopping.value == null) clear(prefs)
  }

  @Synchronized
  fun onTunnelClosed() {
    // A replacement may be active before restore starts collecting vpnActive. Remember the
    // claimed tunnel's close, but keep the recovery preference until activation.
    if (stopping.value?.claimed == true) stopping.value = null
  }

  @Synchronized
  fun onStartFailed() {
    starting.value = false
  }

  @Synchronized
  fun afterReplacement(
      prefs: SharedPreferences,
      active: Boolean,
      wasActive: Boolean,
      start: () -> Boolean,
  ) {
    if (active) return onTunnelActive(prefs)
    if (stopping.value != null) return
    // Android also replaces packages installed outside the updater, without a prior exit-node stop.
    if (wasActive && !pending(prefs)) prefs.edit { putBoolean(KEY, true) }
    requestStart(prefs, start)
  }

  private fun requestStart(prefs: SharedPreferences, start: () -> Boolean) {
    if (!pending(prefs) || starting.value) return
    // Dispatch can fail in the service or engine even after Android accepted the command.
    starting.value = true
    var accepted = false
    try {
      accepted = start()
    } finally {
      if (!accepted) starting.value = false
    }
  }

  @Synchronized
  fun claimStop(session: Int): Boolean {
    val stop = stopping.value ?: return false
    if (stop.session != session || stop.claimed || !stop.owner.isActive || !stop.ready.value)
        return false
    stop.claimed = true
    return true
  }

  @SuppressLint("UseKtx") // The KTX editor discards the commit result needed before stopping.
  suspend fun stop(
      prefs: SharedPreferences,
      active: StateFlow<Boolean>,
      session: Int,
      ready: StateFlow<Boolean>,
      dispatch: () -> Boolean,
  ): Boolean {
    // Let a previous restart finish before starting the replacement tunnel's own stop timeout.
    if (!active.value) {
      withTimeoutOrNull(TUNNEL_TIMEOUT_MS) { starting.first { !it } } ?: throw ExitNodeException()
    }
    return withTimeoutOrNull(TUNNEL_TIMEOUT_MS) {
      val stop = Stop(session, currentCoroutineContext().job, ready)
      synchronized(this@UpdateReconnect) {
        stop.owner.ensureActive()
        if (!active.value) return@withTimeoutOrNull false
        starting.value = false
        // Even a failed commit changes the in-memory preference.
        if (!prefs.edit().putBoolean(KEY, true).commit()) {
          clear(prefs)
          throw ExitNodeException()
        }
        stopping.value = stop
      }
      var closed = false
      try {
        stop.owner.ensureActive()
        if (!dispatch()) throw ExitNodeException()
        active.first { !it }
        closed = true
        true
      } finally {
        synchronized(this@UpdateReconnect) {
          if (stopping.value === stop) {
            if (!stop.claimed) clear(prefs) // Refused, timed out or cancelled before delivery.
            else if (closed) stopping.value = null
          }
        }
      }
    } ?: throw ExitNodeException()
  }

  suspend fun restore(prefs: SharedPreferences, active: StateFlow<Boolean>, start: () -> Boolean) {
    if (!pending(prefs)) return
    val stop = stopping.value
    if (stop != null) {
      // Cancellation or a timeout after the service claimed the stop. Wait for the real close,
      // unless a manual disconnect or boot has already ended recovery.
      combine(active, stopping) { up, current -> up && current === stop }.first { !it }
    }
    synchronized(this) {
      // The close callback may already have released this stop. Never release a newer one.
      if (stopping.value != null && stopping.value !== stop) return
      stopping.value = null
      if (active.value) onTunnelActive(prefs) else requestStart(prefs, start)
    }
  }
}

/** Receives results from Android's installer. */
class UpdateReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
    if (status == Int.MIN_VALUE) return
    Updater.onInstallStatus(
        intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
        status,
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java),
    )
  }
}
