// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

/**
 * Finds, downloads and installs new releases from GitHub.
 *
 * Checks run only while the app is open, so there is no background work. Android accepts an update
 * only from the same signer and asks the user to confirm it.
 */
internal object Updater {
  private const val TAG = "Updater"
  private const val AUTOMATIC = "updateChecks"
  private const val CHECKED_AT = "updateCheckedAt"
  private const val FOUND = "updateFound"
  private const val SESSION = "updateSession"
  // The VPN is off only because an install is pending. Android can end this process meanwhile.
  private const val RECONNECT = "updateReconnect"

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

  /** Android's confirmation screen, for the activity to open. */
  val confirmation = MutableStateFlow<Intent?>(null)

  /** Whether the user is looking at the app. */
  val resumed = MutableStateFlow(false)

  private var restored = false
  private var checking: Job? = null
  private var installing: Job? = null
  @Volatile private var connection: HttpURLConnection? = null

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

  /** Called whenever the app comes to the front. */
  @Synchronized
  fun onOpen(context: Context) {
    if (!isSupported(context)) return
    if (!restored) {
      restored = true
      restore()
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

  private fun restore() {
    _automatic.value = prefs.getBoolean(AUTOMATIC, true)
    // An install that was still pending when Android ended the process. Opening the app closed
    // Android's prompt.
    prefs.getInt(SESSION, -1).takeIf { it != -1 }?.let(::abandon)
    if (prefs.getBoolean(RECONNECT, false)) app.applicationScope.launch { restoreTunnel() }
    if (_state.value !is UpdateState.Idle) return
    val found =
        prefs.getString(FOUND, null)?.let {
          runCatching { json.decodeFromString<Release>(it) }.getOrNull()
        }
    if (found != null && isNewer(found.version, BuildConfig.VERSION_NAME))
        _state.value = UpdateState.Available(found)
  }

  fun setAutomatic(enabled: Boolean) {
    prefs.edit { putBoolean(AUTOMATIC, enabled) }
    _automatic.value = enabled
  }

  /** A [quiet] check reports only a new version. A manual one replaces it. */
  @Synchronized
  fun check(quiet: Boolean = false) {
    if (installing?.isActive == true || _state.value is UpdateState.Installing) return
    checking?.cancel()
    val before = _state.value
    if (!quiet) _state.value = UpdateState.Checking
    // Count failed attempts too, or every return to the app would try again.
    prefs.edit { putLong(CHECKED_AT, System.currentTimeMillis()) }
    checking =
        app.applicationScope.launch(Dispatchers.IO) {
          val next =
              try {
                val latest = fetchLatest()
                val newer = latest.version?.let { isNewer(it, BuildConfig.VERSION_NAME) } == true
                if (!newer || latest.release != null)
                    prefs.edit {
                      putString(FOUND, latest.release.takeIf { newer }?.let(json::encodeToString))
                    }
                when {
                  newer && latest.release != null -> UpdateState.Available(latest.release)
                  quiet -> if (newer) before else UpdateState.Idle
                  // Published a moment ago, with the APK still uploading.
                  newer -> UpdateState.Failed(null, R.string.update_failed_incomplete)
                  else -> UpdateState.UpToDate
                }
              } catch (e: Exception) {
                TSLog.w(TAG, "Update check failed: ${e.javaClass.simpleName}")
                if (quiet) before
                else UpdateState.Failed(before.release, R.string.update_failed_network)
              }
          publish(next)
        }
  }

  // A cancelled job can still be finishing a blocked read. It must not report over its successor.
  private suspend fun publish(state: UpdateState) {
    val context = currentCoroutineContext()
    synchronized(this) { if (context.isActive) _state.value = state }
  }

  @Synchronized
  fun install() {
    if (installing?.isActive == true) return
    val release = _state.value.release ?: return
    checking?.cancel()
    _state.value = UpdateState.Downloading(release, 0)
    installing =
        app.applicationScope.launch(Dispatchers.IO) {
          var session = -1
          try {
            // Space reserved by a download that died with an earlier process.
            for (old in installer.mySessions) abandon(old.sessionId)
            session = createSession(release)
            installer.openSession(session).use { target ->
              download(release, target)
              // Installing can turn the VPN off. Never do that behind the user's back.
              resumed.first { it }
              releaseExitNode()
              publish(UpdateState.Installing(release))
              currentCoroutineContext().ensureActive()
              prefs.edit { putInt(SESSION, session) }
              target.commit(statusSender(session))
            }
          } catch (e: Exception) {
            if (session != -1) abandon(session)
            // cancel() already reported the state.
            publish(UpdateState.Failed(release, failureMessage(e)))
            if (e !is CancellationException)
                TSLog.w(TAG, "Update failed: ${e.javaClass.simpleName}")
            withContext(NonCancellable) { restoreTunnel() }
          }
        }
  }

  /** Stops a download, or withdraws an install that Android is still asking about. */
  @Synchronized
  fun cancel() {
    val release = _state.value.release ?: return
    val wasInstalling = _state.value is UpdateState.Installing
    val downloading = installing?.isActive == true
    if (!wasInstalling && !downloading) return
    installing?.cancel()
    _state.value = UpdateState.Available(release)
    confirmation.value = null
    val open = connection
    app.applicationScope.launch(Dispatchers.IO) {
      // Ends a read that is waiting for a stalled server.
      open?.disconnect()
      if (!downloading) {
        prefs.getInt(SESSION, -1).takeIf { it != -1 }?.let(::abandon)
        restoreTunnel()
      }
    }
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
    if (prefs.getInt(SESSION, -1) == session) prefs.edit { remove(SESSION) }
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

  private suspend fun download(release: Release, target: PackageInstaller.Session) {
    val context = currentCoroutineContext()
    val connection = open(URL(release.url))
    try {
      connection.inputStream.use { input ->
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
    } finally {
      this.connection = null
      connection.disconnect()
    }
  }

  private fun fetchLatest(): Latest {
    val connection = open(URL("https://api.github.com/repos/$REPOSITORY/releases/latest"))
    try {
      val body = ByteArrayOutputStream()
      connection.inputStream.use { input ->
        val buffer = ByteArray(16 * 1024)
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          body.write(buffer, 0, count)
          if (body.size() > 1024 * 1024) throw IOException("Unexpected response size")
        }
      }
      return parseLatest(body.toString("UTF-8"))
    } finally {
      connection.disconnect()
    }
  }

  private fun open(start: URL): HttpURLConnection {
    var url = start
    repeat(5) {
      if (!isTrustedUrl(url)) throw IOException("Untrusted address")
      val connection = url.openConnection() as HttpURLConnection
      this.connection = connection
      connection.instanceFollowRedirects = false
      connection.connectTimeout = 15_000
      connection.readTimeout = 30_000
      // The default names the phone model and Android build.
      connection.setRequestProperty("User-Agent", "Waymesh")
      connection.setRequestProperty("Accept-Encoding", "identity")
      when (val code = connection.responseCode) {
        200 -> return connection
        301,
        302,
        303,
        307,
        308 -> {
          val location = connection.getHeaderField("Location")
          connection.disconnect()
          url = URL(url, location ?: throw IOException("Redirect without an address"))
        }
        else -> {
          connection.disconnect()
          throw IOException("HTTP $code")
        }
      }
    }
    throw IOException("Too many redirects")
  }

  // Android 10 and later can cut an app off from the network when it is replaced while its VPN
  // carries all traffic, until the phone restarts. Disconnect first. The VPN returns after the
  // update.
  private suspend fun releaseExitNode() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    val active = app.getAppScopedViewModel().vpnActive
    if (!active.value || Notifier.prefs.value?.activeExitNodeID == null) return
    prefs.edit(commit = true) { putBoolean(RECONNECT, true) }
    app.startService(
        Intent(app, IPNService::class.java).setAction(IPNService.ACTION_STOP_FOR_UPDATE),
    )
    // An always-on VPN refuses to stop.
    withTimeoutOrNull(5_000) { active.first { !it } } ?: throw ExitNodeException()
    // Android removes the VPN's network rules shortly after the tunnel closes.
    delay(1_500)
  }

  private suspend fun restoreTunnel() {
    if (!prefs.getBoolean(RECONNECT, false)) return
    prefs.edit { remove(RECONNECT) }
    // The stop may still be under way. If the VPN stays on, the user already reconnected.
    val stopped =
        withTimeoutOrNull(5_000) { app.getAppScopedViewModel().vpnActive.first { !it } } != null
    // Respects a manual stop, a pause and another VPN.
    if (stopped) Everyday.reconnectAfterUpdate(app, wasActive = true)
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
    if (session != prefs.getInt(SESSION, -1)) return
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
      confirmation.value = confirm
      return
    }
    prefs.edit { remove(SESSION) }
    confirmation.value = null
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
    app.applicationScope.launch { restoreTunnel() }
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
