// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.util.TSLog
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import libtailscale.Libtailscale

open class IPNService : VpnService(), libtailscale.IPNService {
  private val TAG = "IPNService"
  private val randomID: String = UUID.randomUUID().toString()
  private lateinit var app: App
  val scope = CoroutineScope(Dispatchers.IO)
  @Volatile private var closed = false
  @Volatile private var tunnelRequested = false
  // isAlwaysOn stays false until a tunnel exists, so remember who started this session.
  private var startedBySystem = false
  private var loginTimeout: kotlinx.coroutines.Job? = null
  private var sessionEnd: kotlinx.coroutines.Job? = null
  // close() must not stop a service that already has a newer start queued.
  private var lastStartId = 0

  override fun id(): String {
    return randomID
  }

  @Synchronized
  override fun updateVpnStatus(status: Boolean) {
    if (status && closed) return
    if (status) app.tunnelWasActive = true
    app.getAppScopedViewModel().setVpnActive(status)
  }

  override fun onCreate() {
    super.onCreate()
    // grab app to make sure it initializes
    app = App.get()

    // VPN DNS settings are immutable. Rebuild only on an actual mode transition,
    // never on signal updates, and never start a disconnected tunnel.
    var lastMode = NetworkChangeCallback.namedPrivateDns.value
    scope.launch(nativeCommands) {
      NetworkChangeCallback.namedPrivateDns.collect { named ->
        val changed = named != lastMode
        lastMode = named
        if (changed && tunnelRequested && !closed && !MDMSettings.isMDMConfigured) {
          Libtailscale.refreshVPN(randomID)
        }
      }
    }
    NetworkChangeCallback.setUnderlyingNetworkListener { network ->
      updateUnderlyingNetwork(network)
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    lastStartId = startId
    return when (intent?.action) {
      ACTION_PAUSE,
      ACTION_STOP_AT_PLACE -> {
        if (!app.getAppScopedViewModel().vpnActive.value) {
          if (!tunnelRequested && loginTimeout == null) stopSelfResult(startId)
          return if (tunnelRequested) START_STICKY else START_NOT_STICKY
        } else if (
            Build.VERSION.SDK_INT >= 29 &&
                !isAlwaysOn &&
                !isLockdownEnabled &&
                !MDMSettings.forceEnabled.flow.value.value
        ) {
          if (intent.action == ACTION_PAUSE) {
            val minutes = intent.getIntExtra("minutes", 0)
            val account = intent.getStringExtra("owner")
            if (account.isNullOrBlank() || minutes !in setOf(15, 60)) return START_STICKY
            Everyday.schedule(this, account, minutes)
          }
          Everyday.cancelPendingConnection()
          app.setWantRunning(false)
          close()
          return START_NOT_STICKY
        }
        if (intent.action == ACTION_PAUSE)
            android.widget.Toast.makeText(
                    this,
                    R.string.tools_denied,
                    android.widget.Toast.LENGTH_LONG,
                )
                .show()
        START_STICKY
      }
      ACTION_STOP_FOR_UPDATE -> {
        if (
            app.getAppScopedViewModel().vpnActive.value &&
                Build.VERSION.SDK_INT >= 29 &&
                !isAlwaysOn &&
                !isLockdownEnabled
        ) {
          Everyday.cancelPendingConnection()
          app.setWantRunning(false)
          close()
          // The stop is not the user's. Reconnect after the update.
          app.tunnelWasActive = true
        } else if (!tunnelRequested && loginTimeout == null) stopSelfResult(startId)
        if (tunnelRequested) START_STICKY else START_NOT_STICKY
      }
      ACTION_STOP_VPN -> {
        Everyday.holdAutomation(true)
        app.setWantRunning(false)
        close()
        START_NOT_STICKY
      }
      ACTION_RESTART_VPN -> {
        if (
            !shouldRestartForAppRules(
                Notifier.state.value,
                app.getAppScopedViewModel().vpnActive.value,
            )
        ) {
          if (!tunnelRequested && loginTimeout == null) stopSelfResult(startId)
          return if (tunnelRequested) START_STICKY else START_NOT_STICKY
        }
        app.applicationScope.launch(nativeCommands) {
          if (!closed) Libtailscale.refreshVPN(randomID)
        }
        START_STICKY
      }
      ACTION_START_FOREGROUND_ONLY -> {
        // Start the foreground service notification without creating a VPN tunnel.
        // This is used during interactive login so that Android does not freeze the process
        // or restrict network access while the user completes auth in the browser.
        // An abandoned browser sign-in must not pin this process in the
        // foreground indefinitely. A real VPN start cancels this timeout.
        val active = app.getAppScopedViewModel().vpnActive
        loginTimeout?.cancel()
        loginTimeout = null
        if (!active.value) detachTunnel()
        showForegroundNotification(login = !active.value)
        if (!active.value)
            loginTimeout =
                scope.launch(Dispatchers.Main.immediate) {
                  val cancelled =
                      withTimeoutOrNull(10 * 60_000L) {
                        app.awaitingBrowser.first { !it }
                        true
                      } ?: false
                  // A rapid retry may already have scheduled a fresh foreground start.
                  if (cancelled && app.awaitingBrowser.value) return@launch
                  if (!active.value && !tunnelRequested) stopSelfResult(lastStartId)
                }
        if (active.value) START_STICKY else START_NOT_STICKY
      }
      ACTION_START_VPN -> {
        // A delivery can race with a manual stop or a newer pause.
        if (
            intent.hasExtra(AUTO_DEADLINE) &&
                !allowAutomaticStart(
                    Everyday.held(),
                    Everyday.deadline(),
                    intent.getLongExtra(AUTO_DEADLINE, -1),
                )
        ) {
          if (!tunnelRequested && loginTimeout == null) {
            // This start came through startForegroundService(). Stopping before entering the
            // foreground crashes the process.
            showForegroundNotification()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
          }
          return if (tunnelRequested) START_STICKY else START_NOT_STICKY
        }
        showForegroundNotification()
        requestTunnel()
        START_STICKY
      }
      "android.net.VpnService" -> {
        // This means we were started by Android due to Always On VPN.
        // We show a non-foreground notification because we weren't
        // started as a foreground service.
        val hideDisconnectAction = MDMSettings.forceEnabled.flow.value.value
        val exitNodeName =
            UninitializedApp.getExitNodeName(Notifier.prefs.value, Notifier.netmap.value)
        app.notifyStatus(true, hideDisconnectAction, exitNodeName, starting = true)
        startedBySystem = true
        requestTunnel()
        START_STICKY
      }
      else -> {
        // This means that we were restarted after the service was killed
        // (potentially due to OOM).
        if (UninitializedApp.get().isAbleToStartVPN() && !Everyday.held() && !Everyday.paused()) {
          showForegroundNotification()
          requestTunnel(restore = true)
          START_STICKY
        } else {
          stopSelfResult(startId)
          START_NOT_STICKY
        }
      }
    }
  }

  private fun requestTunnel(restore: Boolean = false) {
    loginTimeout?.cancel()
    loginTimeout = null
    Everyday.holdAutomation(false)
    Everyday.clearPause()
    tunnelRequested = true
    closed = false
    app.tunnelRequested.value = true
    var initial = Notifier.state.value
    val applied = if (restore) null else app.setWantRunning(true)
    // Android ignores NotificationManager.cancel() while this service owns
    // the foreground notification. Logout can close the Go tunnel without
    // delivering ACTION_STOP_VPN. Retire this service too, without writing a
    // stop preference to a newly selected account.
    sessionEnd?.cancel()
    sessionEnd =
        scope.launch(Dispatchers.Main.immediate) {
          while (true) {
            val signInNeeded = Notifier.state.awaitSessionEnd(initial, applied)
            if (closed || !tunnelRequested) return@launch
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (signInNeeded && !appInForeground()) app.notifyStartFailure()
            if (!signInNeeded || !startedBySystem) break
            // Android does not start an always-on VPN again after sign-in. Keep waiting for it.
            initial = Notifier.state.value
          }
          app.tunnelWasActive = false
          close()
        }
    app.applicationScope.launch(nativeCommands) {
      if (!closed) Libtailscale.requestVPN(this@IPNService)
    }
  }

  @Synchronized
  override fun close() {
    if (closed) return
    closed = true
    // Let the backend own state and report when its descriptor has actually
    // closed. A synthetic Stopping state can stick on a rapid stop/start
    // because the backend may already have the final requested value.
    detachTunnel()
    stopSelfResult(lastStartId)
  }

  private fun detachTunnel() {
    sessionEnd?.cancel()
    sessionEnd = null
    if (!tunnelRequested) return
    tunnelRequested = false
    startedBySystem = false
    app.tunnelRequested.value = false
    app.applicationScope.launch(nativeCommands) { Libtailscale.serviceDisconnect(this@IPNService) }
  }

  // An open app already shows the sign-in screen.
  private fun appInForeground(): Boolean {
    val process = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(process)
    return process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
  }

  // Called on the Go tunnel event loop when installing a builder failed.
  override fun disconnectVPN() {
    scope.launch(Dispatchers.Main.immediate) {
      if (!closed) {
        app.setWantRunning(false)
        close()
      }
    }
  }

  override fun onDestroy() {
    NetworkChangeCallback.setUnderlyingNetworkListener(null)
    close()
    scope.cancel()
    super.onDestroy()
  }

  override fun onRevoke() {
    // Switching to another VPN is as deliberate as a manual stop. Rules must not switch back.
    Everyday.holdAutomation(true)
    // VPN permission was granted to another app, so tell the Go backend and then set prepared to be
    // false so that when user attempts to connect again, VpnService.prepare() is called
    app.setWantRunning(false)
    setVpnPrepared(false)
    close()
    updateVpnStatus(false)
    super.onRevoke()
  }

  private fun setVpnPrepared(isPrepared: Boolean) {
    app.getAppScopedViewModel().setVpnPrepared(isPrepared)
  }

  private fun updateUnderlyingNetwork(network: Network?) {
    // null follows Android's default until our physical-network callback catches
    // up. An empty array explicitly tells Android the VPN has no connectivity.
    val networks = network?.let { arrayOf(it) }
    if (!setUnderlyingNetworks(networks)) {
      TSLog.w(TAG, "Failed to set underlying network: $network")
    } else {
      TSLog.d(TAG, "Set underlying network: $network")
    }
  }

  private fun showForegroundNotification(login: Boolean = false) {
    val hideDisconnectAction = MDMSettings.forceEnabled.flow.value.value
    val exitNodeName = UninitializedApp.getExitNodeName(Notifier.prefs.value, Notifier.netmap.value)
    val title =
        when {
          login -> R.string.wm_signing_in
          Notifier.state.value == Ipn.State.Running &&
              app.getAppScopedViewModel().vpnActive.value -> null
          else -> R.string.starting
        }
    try {
      startForeground(
          UninitializedApp.STATUS_NOTIFICATION_ID,
          UninitializedApp.get()
              .buildStatusNotification(true, login || hideDisconnectAction, exitNodeName, title),
      )
    } catch (e: Exception) {
      TSLog.e(TAG, "Failed to start foreground service: $e")
    }
  }

  private fun configIntent(): PendingIntent {
    return PendingIntent.getActivity(
        this,
        CONFIGURE_REQUEST_CODE,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
  }

  private fun allowApp(b: Builder, name: String) {
    try {
      b.addAllowedApplication(name)
    } catch (_: PackageManager.NameNotFoundException) {
      TSLog.e(TAG, "Failed to add an allowed application that is not installed")
    }
  }

  private fun disallowApp(b: Builder, name: String) {
    try {
      b.addDisallowedApplication(name)
    } catch (_: PackageManager.NameNotFoundException) {
      TSLog.e(TAG, "Failed to add a disallowed application that is not installed")
    }
  }

  override fun newBuilder(): VPNServiceBuilder {
    val b: Builder =
        Builder()
            .setConfigureIntent(configIntent())
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      b.setMetered(false) // Inherit the metered status from the underlying networks.
    }

    val underlyingNetwork = NetworkChangeCallback.cachedDefaultNetwork
    b.setUnderlyingNetworks(underlyingNetwork?.let { arrayOf(it) })

    val mdmAllowed =
        MDMSettings.includedPackages.flow.value.value
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() } ?: emptyList()
    val mdmDisallowed =
        MDMSettings.excludedPackages.flow.value.value
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() } ?: emptyList()

    var packagesList: List<String>
    var allowPackages: Boolean
    if (mdmAllowed.isNotEmpty()) {
      // An admin defined a list of packages that are exclusively allowed to be used via
      // Tailscale, so only allow those.
      packagesList = mdmAllowed
      allowPackages = true
      TSLog.d(TAG, "Included application packages were set via MDM: $mdmAllowed")
    } else if (mdmDisallowed.isNotEmpty()) {
      // An admin defined a list of packages that are excluded from accessing Tailscale,
      // so ignore user definitions and only exclude those
      packagesList = mdmDisallowed
      allowPackages = false
      TSLog.d(TAG, "Excluded application packages were set via MDM: $mdmDisallowed")
    } else {
      // Otherwise, prevent user manually disallowed apps from getting their traffic + DNS routed
      // via Tailscale
      packagesList = UninitializedApp.get().selectedPackageNames()
      allowPackages = UninitializedApp.get().allowSelectedPackages()
      // Which apps the user routes is private, and these logs can be uploaded.
      TSLog.d(TAG, "Application packages were set by user: ${packagesList.size} selected")
    }

    packagesList =
        packagesForVpnBuilder(
            packagesList = packagesList,
            allowPackages = allowPackages,
            tailscalePackageName = UninitializedApp.get().packageName,
            builtInDisallowedPackages = UninitializedApp.get().builtInDisallowedPackageNames,
        )

    if (allowPackages) {
      TSLog.d(TAG, "Including ${packagesList.size} apps")
      for (packageName in packagesList) allowApp(b, packageName)
    } else {
      TSLog.d(TAG, "Disallowing ${packagesList.size} apps")
      for (packageName in packagesList) disallowApp(b, packageName)
    }

    return VPNServiceBuilder(b)
  }

  companion object {
    // Both JNI calls rendezvous with the same Go event loop. Keep them off
    // the UI thread and ordered across old and new Android service instances.
    private val nativeCommands = Dispatchers.IO.limitedParallelism(1)
    // PendingIntent identity ignores Intent flags. Other MainActivity intents use their own codes.
    private const val CONFIGURE_REQUEST_CODE = 5
    const val ACTION_PAUSE = "app.waymesh.android.PAUSE"
    const val AUTO_DEADLINE = "automaticDeadline"
    const val ACTION_START_VPN = "app.waymesh.android.START_VPN"
    const val ACTION_STOP_AT_PLACE = "app.waymesh.android.STOP_AT_PLACE"
    const val ACTION_STOP_FOR_UPDATE = "app.waymesh.android.STOP_FOR_UPDATE"
    const val ACTION_STOP_VPN = "app.waymesh.android.STOP_VPN"
    const val ACTION_RESTART_VPN = "app.waymesh.android.RESTART_VPN"
    const val ACTION_START_FOREGROUND_ONLY = "app.waymesh.android.START_FOREGROUND_ONLY"
  }
}

private const val SESSION_END_GRACE_MILLIS = 2_000L

// Waits until the engine ends the session. Returns true if it never ran because it needs a sign-in.
//
// A start can be delivered while the state still belongs to the previous session, so Stopped and
// Running count only if they outlast this start's own edit (applied). The TV starts the service
// before sign-in, so ignore a NeedsLogin that was already current (initial). Temporary transitions
// such as a DNS or network refresh never end a session.
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Flow<Ipn.State>.awaitSessionEnd(initial: Ipn.State, applied: Job?): Boolean {
  var moved = false
  var ran = false
  return transformLatest { state ->
    if (state != initial) moved = true
    when (state) {
      Ipn.State.Running -> {
        applied?.join()
        ran = true
      }
      Ipn.State.Stopped -> {
        applied?.join()
        delay(SESSION_END_GRACE_MILLIS)
        emit(false)
      }
      Ipn.State.NeedsLogin,
      Ipn.State.InUseOtherUser ->
          if (moved) {
            if (!ran) delay(SESSION_END_GRACE_MILLIS)
            emit(!ran)
          }
      else -> Unit
    }
  }
      .first()
}

// A local API edit completes asynchronously. Keep only the newest pending
// intent, and never let a slow start write land after a newer stop. Teardown
// of the Android tunnel runs independently and does not wait on preferences.
internal class RunningPreferenceWriter(
    scope: CoroutineScope,
    private val onFailure: (Throwable) -> Unit = {
      TSLog.e("IPNService", "Could not update connection preference: ${it.javaClass.simpleName}")
    },
    private val write: (Boolean, (Result<Unit>) -> Unit) -> Unit,
) {
  private class Edit(val desired: Boolean) {
    val done = Job()
  }

  private val commands =
      Channel<Edit>(Channel.CONFLATED, onUndeliveredElement = { it.done.complete() })

  init {
    scope.launch {
      for (edit in commands) {
        try {
          val result =
              withTimeoutOrNull(35_000) {
                awaitSingleCallback<Unit> { done -> write(edit.desired, done) }
              }
          if (result == null) onFailure(java.util.concurrent.TimeoutException())
          else result.onFailure(onFailure)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          onFailure(e)
        } finally {
          edit.done.complete()
        }
      }
    }
  }

  /** The returned job completes when the edit was answered, failed or was superseded. */
  fun submit(desired: Boolean): Job {
    val edit = Edit(desired)
    commands.trySend(edit)
    return edit.done
  }
}

internal fun packagesForVpnBuilder(
    packagesList: List<String>,
    allowPackages: Boolean,
    tailscalePackageName: String,
    builtInDisallowedPackages: List<String>,
): List<String> =
    if (allowPackages) {
      if (packagesList.isEmpty()) {
        emptyList()
      } else {
        (packagesList + tailscalePackageName).distinct()
      }
    } else {
      (packagesList + builtInDisallowedPackages).distinct()
    }

internal fun shouldRestartForAppRules(state: Ipn.State, active: Boolean): Boolean =
    active && (state == Ipn.State.Running || state == Ipn.State.Starting)
