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
import com.tailscale.ipn.ui.viewModel.AppRules
import com.tailscale.ipn.update.UpdateReconnect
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import libtailscale.Libtailscale

open class IPNService : VpnService() {
  private val TAG = "IPNService"
  private lateinit var app: App
  val scope = CoroutineScope(Dispatchers.IO)
  @Volatile private var tunnel: Tunnel? = null
  private val tunnelRequested
    get() = tunnel != null

  // isAlwaysOn stays false until a tunnel exists, so remember who started this session.
  private var startedBySystem = false
  private var loginTimeout: kotlinx.coroutines.Job? = null
  private var sessionEnd: kotlinx.coroutines.Job? = null
  // close() must not stop a service that already has a newer start queued.
  private var lastStartId = 0

  // STOP followed by START can reuse the Android service. Give each attachment
  // its own identity so a late Go callback cannot close its replacement.
  private inner class Tunnel : libtailscale.IPNService {
    private val id = UUID.randomUUID().toString()
    private lateinit var building: BuilderPolicy

    override fun id() = id

    override fun protect(fd: Int) = this@IPNService.protect(fd)

    // Go serializes newBuilder and updateVpnStatus on the tunnel event loop.
    override fun newBuilder(): VPNServiceBuilder {
      building = app.currentBuilderPolicy()
      return this@IPNService.newBuilder(building)
    }

    override fun updateVpnStatus(status: Boolean) {
      synchronized(this@IPNService) {
        if (status && tunnel !== this) return
        if (status) app.tunnelWasActive = true
        app.getAppScopedViewModel().setVpnActive(status)
        app.installedPolicy.value = if (status) InstalledPolicy(building) else null
        if (status) UpdateReconnect.onTunnelActive(app.toolsPrefs())
        else UpdateReconnect.onTunnelClosed()
      }
    }

    override fun close() = finish(stop = false)

    override fun disconnectVPN() = finish(stop = true)

    private fun finish(stop: Boolean) {
      scope.launch(Dispatchers.Main.immediate) {
        if (tunnel !== this@Tunnel) return@launch
        if (stop) {
          UpdateReconnect.onStartFailed()
          app.setWantRunning(false)
        }
        this@IPNService.close()
      }
    }
  }

  override fun onCreate() {
    super.onCreate()
    // grab app to make sure it initializes
    app = App.get()

    // Android copies these settings into a tunnel when it is built. Check the
    // actual installed snapshot again after establishment, including changes
    // that arrived while Go was building or while this collector was suspended.
    scope.launch(nativeCommands) {
      staleBuilderPolicies(
              app.installedPolicy,
              NetworkChangeCallback.namedPrivateDns,
              Notifier.prefs.map { it?.activeExitNodeID != null }.distinctUntilChanged(),
              MDMSettings.isMDMConfiguredFlow,
              MDMSettings.includedPackages.flow,
              MDMSettings.excludedPackages.flow,
          ) {
            app.currentBuilderPolicy()
          }
          .collect { tunnel?.let { Libtailscale.refreshVPN(it.id()) } }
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
          UpdateReconnect.clear(app.toolsPrefs())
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
            tunnelRequested &&
                app.getAppScopedViewModel().vpnActive.value &&
                Build.VERSION.SDK_INT >= 29 &&
                !isAlwaysOn &&
                !isLockdownEnabled &&
                !MDMSettings.isMDMConfigured &&
                !MDMSettings.forceEnabled.flow.value.value &&
                UpdateReconnect.claimStop(intent.getIntExtra(UpdateReconnect.STOP_SESSION, -1))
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
        UpdateReconnect.clear(app.toolsPrefs())
        Everyday.holdAutomation(true)
        app.setWantRunning(false)
        close()
        START_NOT_STICKY
      }
      ACTION_RESTART_VPN -> {
        val current = tunnel
        if (
            current == null ||
                !shouldRestartForAppRules(
                    Notifier.state.value,
                    app.getAppScopedViewModel().vpnActive.value,
                )
        ) {
          if (!tunnelRequested && loginTimeout == null) stopSelfResult(startId)
          return if (tunnelRequested) START_STICKY else START_NOT_STICKY
        }
        app.applicationScope.launch(nativeCommands) {
          if (tunnel === current && app.installedPolicy.value?.policy != app.currentBuilderPolicy())
              Libtailscale.refreshVPN(current.id())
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
        if (!showForegroundNotification(login = !active.value)) {
          app.awaitingBrowser.value = false
          return failedStart()
        }
        loginTimeout?.cancel()
        loginTimeout = null
        if (!active.value) detachTunnel()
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
        if (!showForegroundNotification()) return failedStart()
        requestTunnel(automatic = intent.hasExtra(AUTO_DEADLINE))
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
          if (!showForegroundNotification()) return failedStart()
          requestTunnel(restore = true)
          START_STICKY
        } else {
          stopSelfResult(startId)
          START_NOT_STICKY
        }
      }
    }
  }

  private fun requestTunnel(restore: Boolean = false, automatic: Boolean = false) {
    loginTimeout?.cancel()
    loginTimeout = null
    Everyday.onTunnelRequested(automatic)
    val current = tunnel ?: Tunnel().also { tunnel = it }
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
            if (tunnel !== current) return@launch
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (signInNeeded && !appInForeground())
                app.notifyVpnFailure(R.string.title_connection_failed)
            if (!signInNeeded || !startedBySystem) break
            // Android does not start an always-on VPN again after sign-in. Keep waiting for it.
            initial = Notifier.state.value
          }
          app.tunnelWasActive = false
          UpdateReconnect.onStartFailed()
          close()
        }
    app.applicationScope.launch(nativeCommands) {
      if (tunnel === current) Libtailscale.requestVPN(current)
    }
  }

  private fun failedStart(): Int {
    if (tunnelRequested) return START_STICKY
    UpdateReconnect.onStartFailed()
    if (loginTimeout == null) stopSelfResult(lastStartId)
    return START_NOT_STICKY
  }

  private fun close() {
    detachTunnel()
    // A previous stopSelfResult may have lost to this newer start ID.
    stopSelfResult(lastStartId)
  }

  @Synchronized
  private fun detachTunnel() {
    sessionEnd?.cancel()
    sessionEnd = null
    val current = tunnel ?: return
    tunnel = null
    startedBySystem = false
    app.tunnelRequested.value = false
    // The backend reports when its descriptor has actually closed.
    app.applicationScope.launch(nativeCommands) { Libtailscale.serviceDisconnect(current) }
  }

  // An open app already shows the sign-in screen.
  private fun appInForeground(): Boolean {
    val process = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(process)
    return process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
  }

  override fun onDestroy() {
    NetworkChangeCallback.setUnderlyingNetworkListener(null)
    close()
    scope.cancel()
    super.onDestroy()
  }

  override fun onRevoke() {
    // Binder can revoke consent off the main thread. Serialize the entire
    // transition with start/stop delivery, including the preference edit.
    scope.launch(Dispatchers.Main.immediate) {
      UpdateReconnect.clear(app.toolsPrefs())
      Everyday.holdAutomation(true)
      app.setWantRunning(false)
      app.getAppScopedViewModel().setVpnPrepared(false)
      close()
      app.installedPolicy.value = null
      app.getAppScopedViewModel().setVpnActive(false)
      super.onRevoke()
    }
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

  private fun showForegroundNotification(login: Boolean = false): Boolean {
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
      return true
    } catch (e: Exception) {
      TSLog.e(TAG, "Failed to start foreground service: ${e.javaClass.simpleName}")
      return false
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

  private fun newBuilder(policy: BuilderPolicy): VPNServiceBuilder {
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

    val packagesList =
        packagesForVpnBuilder(
            packagesList = policy.packages,
            allowPackages = policy.include,
            tailscalePackageName = app.packageName,
            builtInDisallowedPackages = app.builtInDisallowedPackageNames,
        )

    if (policy.include) {
      TSLog.d(TAG, "Including ${packagesList.size} apps")
      for (packageName in packagesList) allowApp(b, packageName)
    } else {
      TSLog.d(TAG, "Disallowing ${packagesList.size} apps")
      for (packageName in packagesList) disallowApp(b, packageName)
    }

    return VPNServiceBuilder(b, policy.inheritNamedDns)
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

// A restriction reload publishes individual settings under this same lock. Read the
// complete pair so a switch between allow and deny lists never installs an interim rule.
internal fun UninitializedApp.currentBuilderPolicy() =
    synchronized(MDMSettings) {
      builderPolicy(
          MDMSettings.includedPackages.flow.value.value,
          MDMSettings.excludedPackages.flow.value.value,
          NetworkChangeCallback.namedPrivateDns.value,
          MDMSettings.isMDMConfigured,
          selectedAppRules(),
          exit = Notifier.prefs.value?.activeExitNodeID != null,
      )
    }

internal data class BuilderPolicy(
    val packages: List<String>,
    val include: Boolean,
    val inheritNamedDns: Boolean,
)

// Identity matters here. A rebuild with the same settings can still miss a
// second edit while the first refresh is waiting for the native event loop.
internal class InstalledPolicy(val policy: BuilderPolicy)

internal fun staleBuilderPolicies(
    installed: StateFlow<InstalledPolicy?>,
    vararg changes: Flow<*>,
    desired: () -> BuilderPolicy,
): Flow<BuilderPolicy> =
    merge(installed, *changes)
        .map { installed.value to desired() }
        .distinctUntilChanged()
        .mapNotNull { (active, wanted) ->
          if (active != null && active.policy != wanted) wanted else null
        }

internal fun builderPolicy(
    included: String?,
    excluded: String?,
    named: Boolean,
    managed: Boolean,
    user: AppRules = AppRules(false, emptySet()),
    exit: Boolean = false,
): BuilderPolicy {
  fun packages(raw: String?) = raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
  val allowed = packages(included)
  val restricted = allowed.ifEmpty { packages(excluded) }
  return BuilderPolicy(
      restricted.ifEmpty { user.packages.sorted() },
      if (restricted.isEmpty()) user.include else allowed.isNotEmpty(),
      named && !managed && !exit,
  )
}
