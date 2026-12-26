// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import android.content.SharedPreferences
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.edit
import androidx.work.*
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.AccountMutations
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun Context.toolsPrefs() = getSharedPreferences("waymesh_tools", Context.MODE_PRIVATE)

internal fun accountKey(profile: IpnLocal.LoginProfile?): String? =
    profile
        ?.takeUnless { it.isEmpty() }
        ?.let {
          listOf(it.ControlURL.orEmpty(), it.ID, it.UserProfile.ID.toString()).joinToString("|")
        }

internal suspend fun activeAccount(): String? =
    withTimeoutOrNull(5000) {
      accountKey(awaitSingleCallback(Client(this)::currentProfile).getOrNull())
    }

private val appSchemes = setOf("ssh", "sftp", "smb", "rdp", "vnc")

internal fun isWebLink(raw: String) = raw.startsWith("https://") || raw.startsWith("http://")

internal fun validBookmark(raw: String): Boolean = runCatching {
  val uri = URI(raw)
  // Other addresses often need a user name. A password must never be saved.
  val allowed =
      if (isWebLink(raw)) uri.userInfo == null
      else uri.scheme in appSchemes && uri.userInfo?.contains(':') != true
  allowed && !uri.host.isNullOrBlank() && uri.port != 0 && uri.port <= 65535 && raw.length <= 2048
}
    .getOrDefault(false)

@Serializable internal data class Bookmark(val name: String, val url: String)

@Serializable
internal data class RoutePreset(
    val name: String,
    val exit: String,
    val dns: Boolean,
    val include: Boolean,
    val packages: Set<String>,
)

@Serializable
internal data class ToolsConfig(
    val links: Map<String, List<Bookmark>> = emptyMap(),
    val exits: Set<String> = emptySet(),
    val profiles: List<RoutePreset> = emptyList(),
    val cellular: Boolean = false,
    val wifi: Boolean = false,
    val exceptWifi: String = "",
)

internal enum class Event {
  CONNECTED,
  DISCONNECTED,
  APPROVAL,
  PAUSED,
  RESUME,
  MANUAL_STOP,
  WIFI,
  CELLULAR,
  PLACE_CONNECT,
  PLACE_STOP,
  BLOCKED,
  ROUTE,
}

@Serializable internal data class HistoryItem(val time: Long, val event: Event)

internal fun addEvent(items: List<HistoryItem>, item: HistoryItem) = (listOf(item) + items).take(50)

internal fun networkAction(
    c: ToolsConfig,
    cell: Boolean,
    wifi: Boolean,
    ssid: String?,
    paused: Boolean,
): Event? =
    when {
      paused -> null
      cell && c.cellular -> Event.CELLULAR
      // An unreadable name may be the skipped network, so it never connects.
      wifi && c.wifi && (c.exceptWifi.isBlank() || (ssid != null && c.exceptWifi != ssid)) ->
          Event.WIFI
      else -> null
    }

private fun Ipn.State.canResumeTunnel() =
    this == Ipn.State.Stopped || this == Ipn.State.Starting || this == Ipn.State.Running

internal fun canResume(
    expected: Long,
    current: Long,
    owner: String,
    scheduled: String?,
    state: Ipn.State,
) =
    expected > 0 &&
        expected == current &&
        owner.isNotBlank() &&
        owner == scheduled &&
        state.canResumeTunnel()

internal fun allowAutomaticStart(held: Boolean, deadline: Long, expected: Long) =
    !held && expected >= 0 && deadline == expected

internal fun canReconnectAfterUpdate(
    wasActive: Boolean,
    ready: Boolean,
    held: Boolean,
    deadline: Long,
    otherVpn: Boolean,
) = wasActive && ready && !otherVpn && allowAutomaticStart(held, deadline, 0)

internal val Everyday = EverydayTools { UninitializedApp.get().toolsPrefs() }

private const val RESUME_WORK = "waymesh-resume"

internal class EverydayTools(
    private val onPauseCleared: (cancelWork: Boolean) -> Unit = { cancelWork ->
      val app = UninitializedApp.get()
      if (cancelWork) WorkManager.getInstance(app).cancelUniqueWork(RESUME_WORK)
      WaymeshWidget.refresh(app)
    },
    preferences: () -> SharedPreferences,
) {
  private val prefs by lazy(preferences)
  private val json = Json { ignoreUnknownKeys = true }
  val revision = MutableStateFlow(0)
  val lastRule = MutableStateFlow<Event?>(null)
  val connections = MutableStateFlow(0)
  val relayed = MutableStateFlow(0)
  val direct = MutableStateFlow(0)

  private var haveBaseline = false
  internal val changes = MutableStateFlow<android.net.Network?>(null)

  @Synchronized
  fun networkChanged(n: android.net.Network?) {
    // Learning the initial route on process launch is not a switch. Avoid
    // reconnecting just because a disconnected user opens Settings.
    if (haveBaseline) changes.value = n
  }

  // Android reports the existing networks one by one, in no fixed order, or nothing while offline.
  // Only time tells when the initial route is complete.
  @Synchronized
  internal fun baselineSettled() {
    haveBaseline = true
  }

  // Drop a pending handoff when a later explicit stop wins the race.
  @Synchronized
  fun cancelPendingConnection() {
    changes.value = null
  }

  // Screens read these during composition on every revision. Decode each stored
  // value once; the writers below replace the cached copy after saving. A reader
  // that decoded before a write can only fill an empty slot, never replace it.
  private val configs = java.util.concurrent.ConcurrentHashMap<String, ToolsConfig>()
  private val events = java.util.concurrent.atomic.AtomicReference<List<HistoryItem>?>(null)

  // Missing data is a first launch. Unreadable data must survive until it can be
  // decoded again or the user explicitly clears it.
  fun config(key: String): ToolsConfig? =
      configs[key]
          ?: runCatching {
            json.decodeFromString<ToolsConfig>(prefs.getString("config:$key", null) ?: "{}")
          }
              .getOrNull()
              ?.let { configs.putIfAbsent(key, it) ?: it }

  @Synchronized
  fun edit(key: String, change: (ToolsConfig) -> ToolsConfig) {
    val next = change(config(key) ?: return)
    prefs.edit {
      putString("config:$key", json.encodeToString(next))
      putBoolean("rules:$key", next.cellular || next.wifi)
    }
    configs[key] = next
    revision.update { it + 1 }
  }

  fun history(): List<HistoryItem>? =
      events.get()
          ?: runCatching {
            json.decodeFromString<List<HistoryItem>>(prefs.getString("events", null) ?: "[]")
          }
              .getOrNull()
              ?.let { if (events.compareAndSet(null, it)) it else events.get() ?: it }

  fun logging() = prefs.getBoolean("history", false)

  @Synchronized
  fun log(event: Event) {
    if (!logging()) return
    val items = addEvent(history() ?: return, HistoryItem(System.currentTimeMillis(), event))
    prefs.edit { putString("events", json.encodeToString(items)) }
    events.set(items)
    revision.update { it + 1 }
  }

  @Synchronized
  fun historyEnabled(enabled: Boolean) {
    prefs.edit {
      putBoolean("history", enabled)
      remove("events")
    }
    events.set(emptyList())
    revision.update { it + 1 }
  }

  fun deadline() = prefs.getLong("resume", 0)

  fun paused() = deadline() != 0L

  fun pauseOwner() = prefs.getString("owner", null)

  @Synchronized
  fun clearPause(expected: Long = deadline(), cancelWork: Boolean = true) {
    if (expected == 0L || expected != deadline()) return
    prefs.edit {
      remove("resume")
      remove("owner")
    }
    // Clear the token first. Even a worker already in flight must fail the deadline check.
    revision.update { it + 1 }
    onPauseCleared(cancelWork)
  }

  fun held() = prefs.getBoolean("manualStop", false)

  @Synchronized
  fun onTunnelRequested(automatic: Boolean) {
    // Only the worker can finish a timed resume. Android accepting the command
    // doesn't guarantee that the engine will leave Stopped.
    if (automatic) cancelPendingConnection() else onManualConnect()
  }

  @Synchronized
  fun onManualConnect() {
    holdAutomation(false)
    clearPause()
  }

  @Synchronized
  fun stayDisconnected(app: App, expected: Long): Boolean {
    if (expected <= 0 || deadline() != expected) return true
    // A timed start may be waiting for its preference edit. Queue an ordered
    // stop in that case, since cancelling the worker alone cannot undo the edit.
    if (app.tunnelRequested.value) return app.stopVPN()
    holdAutomation(true)
    return true
  }

  @Synchronized
  fun holdAutomation(hold: Boolean) {
    cancelPendingConnection()
    if (hold) clearPause()
    if (held() == hold) return
    prefs.edit { putBoolean("manualStop", hold) }
    if (hold) log(Event.MANUAL_STOP)
    lastRule.value = null
    revision.update { it + 1 }
  }

  @Synchronized
  fun schedule(context: Context, owner: String, minutes: Int) {
    cancelPendingConnection()
    val until = System.currentTimeMillis() + minutes * 60000L
    val work =
        OneTimeWorkRequestBuilder<ResumeWorker>()
            .setInitialDelay(minutes.toLong(), TimeUnit.MINUTES)
            .setInputData(workDataOf("until" to until))
            .build()
    prefs.edit {
      putLong("resume", until)
      putString("owner", owner)
    }
    WorkManager.getInstance(context)
        .enqueueUniqueWork(RESUME_WORK, ExistingWorkPolicy.REPLACE, work)
    revision.update { it + 1 }
    log(Event.PAUSED)
  }

  fun start(application: App) {
    com.tailscale.ipn.places.Places.monitor(application)
    val scope = application.applicationScope
    scope.launch {
      var prior = false
      combine(Notifier.state, application.getAppScopedViewModel().vpnActive) { state, active ->
            state to active
          }
          .distinctUntilChanged()
          .collect { (state, active) ->
            val connected = state == Ipn.State.Running && active
            if (connected && !prior) {
              connections.update { it + 1 }
              log(Event.CONNECTED)
            }
            if (prior && !connected) log(Event.DISCONNECTED)
            if (state == Ipn.State.NeedsMachineAuth) log(Event.APPROVAL)
            if (state == Ipn.State.NeedsLogin || state == Ipn.State.InUseOtherUser) clearPause()
            prior = connected
            WaymeshWidget.refresh(application)
          }
    }
    scope.launch { MDMSettings.forceEnabled.flow.collect { WaymeshWidget.refresh(application) } }
    scope.launch {
      delay(2000)
      baselineSettled()
    }
    scope.launch {
      changes.collectLatest { network ->
        if (
            network == null ||
                held() ||
                paused() ||
                prefs.all.none { it.key.startsWith("rules:") && it.value == true }
        )
            return@collectLatest
        delay(1800)
        if (Notifier.state.value != Ipn.State.Stopped) return@collectLatest
        val identity = AccountMutations.state.value.identity ?: return@collectLatest
        val owner = activeAccount() ?: return@collectLatest
        val c = config(owner) ?: return@collectLatest
        if (!c.cellular && !c.wifi) return@collectLatest
        val caps =
            application
                .getSystemService(android.net.ConnectivityManager::class.java)
                ?.getNetworkCapabilities(network) ?: return@collectLatest
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val name = if (wifi && c.exceptWifi.isNotBlank()) currentWifi(application, caps) else null
        val action =
            networkAction(
                c,
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                wifi,
                name,
                paused(),
            ) ?: return@collectLatest
        if (activeAccount() != owner) return@collectLatest
        synchronized(this@EverydayTools) {
          if (
              held() ||
                  identity !== AccountMutations.state.value.identity ||
                  config(owner) != c ||
                  changes.value != network ||
                  paused() ||
                  Notifier.state.value != Ipn.State.Stopped
          )
              return@collectLatest
          requestConnection(application, action) { application.startForNetworkRule(identity) }
        }
      }
    }
  }

  // Prefer the changed network's own WifiInfo. Android redacts the name in
  // both sources unless the app may read location at that moment.
  @Suppress("DEPRECATION")
  fun currentWifi(context: Context, caps: NetworkCapabilities? = null): String? = runCatching {
    val own = if (Build.VERSION.SDK_INT >= 29) caps?.transportInfo as? WifiInfo else null
    listOfNotNull(
            own,
            context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo,
        )
        .firstNotNullOfOrNull { info ->
          info.ssid?.removeSurrounding("\"")?.takeUnless { it.isBlank() || it == "<unknown ssid>" }
        }
  }
      .getOrNull()

  @Synchronized
  fun resumeIfCurrent(application: App, expected: Long, owner: String): Boolean {
    if (!canResume(expected, deadline(), owner, pauseOwner(), Notifier.state.value)) return false
    return requestConnection(application, Event.RESUME, expected) {
      application.startAutomaticVPN(expected)
    }
  }

  fun blocked() {
    lastRule.value = Event.BLOCKED
    log(Event.BLOCKED)
  }

  private fun requestConnection(
      application: App,
      event: Event,
      expected: Long = 0,
      start: () -> Boolean,
  ): Boolean {
    if (!allowAutomaticStart(held(), deadline(), expected)) return false
    // prepare() would disconnect the other VPN. Only the user may do that.
    if (application.isAnotherVpnActive()) return false
    if (!application.isAbleToStartVPN() || !start()) {
      blocked()
      return false
    }
    lastRule.value = event
    log(event)
    return true
  }

  // Android stops the tunnel to replace the package, and restarts it only for an always-on VPN.
  fun reconnectAfterUpdate(
      app: UninitializedApp,
      wasActive: Boolean = app.tunnelWasActive,
  ): Boolean =
      canReconnectAfterUpdate(
          wasActive,
          app.isAbleToStartVPN(),
          held(),
          deadline(),
          app.isAnotherVpnActive(),
      ) && app.startAfterUpdate()
}

// The engine can still want to run after Android has killed the service. Only a
// live request in this process can bring back the tunnel without a new dispatch.
internal suspend fun awaitTimedResume(
    state: Ipn.State,
    active: StateFlow<Boolean>,
    requested: Boolean,
    request: () -> Boolean,
): Boolean {
  if ((state == Ipn.State.Stopped || (!active.value && !requested)) && !request()) return false
  return withTimeoutOrNull(12_000) { active.first { it } } == true
}

class ResumeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val expected = inputData.getLong("until", -1)
    if (expected != Everyday.deadline()) return Result.success()
    val app = App.get()
    val state =
        withTimeoutOrNull(10000) { Notifier.state.first { it != Ipn.State.NoState } }
            ?: return retryOrStop(expected)
    if (expected != Everyday.deadline()) return Result.success()
    if (!state.canResumeTunnel()) {
      Everyday.clearPause(expected, cancelWork = false)
      return Result.success()
    }
    val account = activeAccount() ?: return retryOrStop(expected)
    if (expected != Everyday.deadline()) return Result.success()
    if (account != Everyday.pauseOwner()) {
      Everyday.clearPause(expected, cancelWork = false)
      return Result.success()
    }
    val started =
        awaitTimedResume(state, app.getAppScopedViewModel().vpnActive, app.tunnelRequested.value) {
          Everyday.resumeIfCurrent(app, expected, account)
        }
    if (!started) return retryOrStop(expected)
    Everyday.clearPause(expected, cancelWork = false)
    return Result.success()
  }

  private fun retryOrStop(expected: Long): Result {
    if (expected != Everyday.deadline()) return Result.success()
    if (runAttemptCount < 2) return Result.retry()
    // A pause that can no longer resume must not keep blocking network rules,
    // Places and the service restart.
    android.util.Log.w("ResumeWorker", "Automatic resume failed; clearing the pause")
    Everyday.clearPause(expected, cancelWork = false)
    return Result.failure()
  }
}
