// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.MDMSettingsChangedReceiver
import com.tailscale.ipn.mdm.StringArrayListMDMSetting
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.notifier.FavoritesManager
import com.tailscale.ipn.ui.notifier.HealthNotifier
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.AppRules
import com.tailscale.ipn.ui.viewModel.AppViewModel
import com.tailscale.ipn.ui.viewModel.AppViewModelFactory
import com.tailscale.ipn.update.UpdateReconnect
import com.tailscale.ipn.util.HardwareKeyStore
import com.tailscale.ipn.util.NoSuchKeyException
import com.tailscale.ipn.util.ShareFileHelper
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import java.lang.UnsupportedOperationException
import java.net.NetworkInterface
import java.security.GeneralSecurityException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import libtailscale.Libtailscale

class App : UninitializedApp(), libtailscale.AppContext, ViewModelStoreOwner {
  val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  companion object {
    const val FILE_CHANNEL_ID = "tailscale-files"
    const val KEY_EXPIRY_CHANNEL_ID = "tailscale-key-expiry"
    const val KEY_EXPIRY_NOTIFICATION_ID = 3
    private const val TAG = "App"
    private val interfaceJson = Json { encodeDefaults = true }
    private lateinit var appInstance: App

    /**
     * Initializes the app (if necessary) and returns the singleton app instance. Always use this
     * function to obtain an App reference to make sure the app initializes.
     */
    @JvmStatic
    fun get(): App {
      appInstance.initOnce()
      return appInstance
    }
  }

  private lateinit var app: libtailscale.Application
  override val viewModelStore: ViewModelStore by lazy { ViewModelStore() }
  var healthNotifier: HealthNotifier? = null
  lateinit var favoritesManager: FavoritesManager

  override fun getInstallSource(): String = AppSourceChecker.getInstallSource(this)

  override fun shouldUseGoogleDNSFallback(): Boolean = BuildConfig.USE_GOOGLE_DNS_FALLBACK

  override fun log(s: String, s1: String) {
    Log.d(s, s1)
  }

  fun getLibtailscaleApp(): libtailscale.Application = app

  override fun onCreate() {
    super.onCreate()
    appInstance = this
    setUnprotectedInstance(this)
    // Exported automation entry points and workers gate on the managed state before anything
    // calls App.get(). Resolve it before any component of this process runs.
    MDMSettings.loadFrom(
        lazy { getEncryptedPrefs() },
        MDMSettings.resolveRestrictions(
            this,
            getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager,
        ),
    )
    registerReceiver(
        MDMSettingsChangedReceiver(),
        IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
    )
    createNotificationChannel(
        STATUS_CHANNEL_ID,
        getString(R.string.vpn_status),
        getString(R.string.optional_notifications_which_display_the_status_of_the_vpn_tunnel),
        NotificationManagerCompat.IMPORTANCE_MIN,
    )
    createNotificationChannel(
        LIVE_CHANNEL_ID,
        getString(R.string.wm_live_title),
        getString(R.string.wm_live_channel),
        NotificationManagerCompat.IMPORTANCE_LOW,
    )
    createNotificationChannel(
        FILE_CHANNEL_ID,
        getString(R.string.taildrop_file_transfers),
        getString(R.string.notifications_delivered_when_a_file_is_received_using_taildrop),
        NotificationManagerCompat.IMPORTANCE_DEFAULT,
    )
    createNotificationChannel(
        HealthNotifier.HEALTH_CHANNEL_ID,
        getString(R.string.health_channel_name),
        getString(R.string.health_channel_description),
        NotificationManagerCompat.IMPORTANCE_HIGH,
    )
    createNotificationChannel(
        KEY_EXPIRY_CHANNEL_ID,
        getString(R.string.key_expiry_channel_name),
        getString(R.string.key_expiry_channel_description),
        NotificationManagerCompat.IMPORTANCE_DEFAULT,
    )
    // The widget is not redrawn while the process is dead, so it can still show a tunnel.
    WaymeshWidget.refresh(this)
  }

  private var isInitialized = false

  @Synchronized
  private fun initOnce() {
    if (isInitialized) {
      return
    }
    initializeApp()
    isInitialized = true
  }

  private fun initializeApp() {
    val storedUri = TaildropDirectoryStore.loadSavedDir(getEncryptedPrefs())
    val rm = getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
    val restrictions = MDMSettings.resolveRestrictions(this, rm)
    val hardwareAttestation =
        restrictions?.getBoolean(MDMSettings.KEY_HARDWARE_ATTESTATION, true) ?: true

    // Populate MDM settings before starting Tailscale so that the rsop
    // policy framework reads correct values during its initial synchronous load
    // in newPolicy(). If MDM settings are not populated, rsop caches "not configured"
    // for Hostname and only corrects it after policyReloadMinDelay,
    // at which point the device may have already registered with the wrong hostname.
    MDMSettings.loadFrom(lazy { getEncryptedPrefs() }, restrictions)

    startLibtailscale(storedUri?.toString() ?: filesDir.absolutePath, hardwareAttestation)
    healthNotifier =
        HealthNotifier(Notifier.health, Notifier.state, applicationScope, notificationManager)
    favoritesManager = FavoritesManager(Notifier.state, Notifier.netmap, applicationScope)
    val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    NextDns.load(this)
    NetworkChangeCallback.monitorDnsChanges(connectivityManager)
    VpnValidation.monitor(connectivityManager, applicationScope)
    initViewModels()
    Everyday.start(this)
    applicationScope.launch {
      var awaitingApproval = false
      combine(
              Notifier.state,
              MDMSettings.forceEnabled.flow,
              Notifier.prefs,
              Notifier.netmap,
              combine(appViewModel.vpnActive, tunnelRequested, ::Pair),
          ) { state, forceEnabled, prefs, netmap, tunnel ->
            Triple(state to tunnel, forceEnabled, getExitNodeName(prefs, netmap))
          }
          .distinctUntilChanged()
          .combine(liveStatus) { snapshot, _ -> snapshot }
          .collect { (connection, hideDisconnectAction, exitNodeName) ->
            val (state, tunnel) = connection
            val (active, requested) = tunnel
            connectedSince =
                connectionStart(
                    connectedSince,
                    state,
                    active,
                    android.os.SystemClock.elapsedRealtime(),
                )
            ableToStartVpn(state)?.let { updateConnStatus(it) }
            val vpnRunning = state == Ipn.State.Starting || state == Ipn.State.Running
            QuickToggleService.setVPNRunning(vpnRunning && active)
            if (vpnRunning && active) notificationManager.cancel(START_FAILURE_NOTIFICATION_ID)
            // One notification ID for the entire VPN lifecycle. Remove stale
            // status after logout or a stop, never leave a separate timer behind.
            when (val status = statusUpdate(state, active, requested, awaitingApproval)) {
              StatusUpdate.None -> Unit
              // Android ignores this while a foreground service owns the notification.
              StatusUpdate.Clear -> notificationManager.cancel(STATUS_NOTIFICATION_ID)
              StatusUpdate.Approval ->
                  notifyStatus(
                      buildStatusNotification(false, true, null, R.string.machine_auth_required),
                  )
              StatusUpdate.Approved -> notifyStatus(vpnRunning = false, hideDisconnectAction = true)
              StatusUpdate.Starting,
              StatusUpdate.Connected ->
                  notifyStatus(
                      vpnRunning = true,
                      hideDisconnectAction = hideDisconnectAction.value,
                      exitNodeName = exitNodeName,
                      starting = status == StatusUpdate.Starting,
                  )
            }
            awaitingApproval =
                state == Ipn.State.NeedsMachineAuth ||
                    (awaitingApproval && vpnRunning && !active && !requested)
          }
    }
    applicationScope.launch {
      combine(Notifier.netmap, MDMSettings.keyExpirationNotice.flow, Notifier.state) {
              netmap,
              notice,
              state ->
            val self = netmap?.SelfNode
            when {
              state == Ipn.State.NeedsLogin || state == Ipn.State.InUseOtherUser ->
                  Pair(null, notice.value)
              // A worker can start the app before the initial network map arrives.
              // Don't cancel a previously scheduled warning during that interval.
              self == null || state == Ipn.State.NoState -> null
              else -> Pair(self.KeyExpiry?.takeUnless { self.keyDoesNotExpire }, notice.value)
            }
          }
          .filterNotNull()
          .distinctUntilChanged()
          .collect { (expiry, notice) ->
            if (expiry == null) KeyExpiryNotificationScheduler.cancel(this@App)
            else KeyExpiryNotificationScheduler.schedule(this@App, expiry, notice)
          }
    }
  }

  fun startLibtailscale(directFileRoot: String, hardwareAttestation: Boolean) {
    app = Libtailscale.start(this.filesDir.absolutePath, directFileRoot, hardwareAttestation, this)
    ShareFileHelper.init(this, directFileRoot, applicationScope)
    Notifier.setApp(app)
    Notifier.start(applicationScope)
  }

  private fun initViewModels() {
    appViewModel =
        ViewModelProvider(this, AppViewModelFactory(this, ShareFileHelper.taildropPrompt))
            .get(AppViewModel::class.java)
  }

  private val runningPreferences by lazy {
    RunningPreferenceWriter(applicationScope) { desired, completion ->
      Client(applicationScope).editPrefs(Ipn.MaskedPrefs().apply { WantRunning = desired }) { result
        ->
        completion(result.map { it.WantRunning })
      }
    }
  }

  /**
   * Returns a job that completes once the engine has answered, or a newer request replaced this.
   */
  fun setWantRunning(wantRunning: Boolean): Job {
    if (!wantRunning) tunnelWasActive = false
    return runningPreferences.submit(wantRunning)
  }

  // The local API edits whichever profile is current when the request reaches Go.
  // An accepted resume must finish before the pause that permits a profile change.
  internal suspend fun pauseForAccountChange() = runningPreferences.submit(false).await()

  @android.annotation.SuppressLint("UseKtx") // The KTX editor discards the commit result.
  @Throws(IOException::class, GeneralSecurityException::class)
  override fun encryptToPref(prefKey: String?, plaintext: String?) {
    val prefs = getEncryptedPrefs()
    // Another editor can flush the whole file, including a failed deletion.
    synchronized(prefs) {
      // Go encodes deletion as an empty string. It keeps the profile or machine key
      // on failure, but applies ordinary edits (including manual stops) in memory.
      val previous =
          if (plaintext == "") {
            try {
              prefs.getString(prefKey, null)
            } catch (_: RuntimeException) {
              // Explicit removal must still work for an unreadable profile.
              null
            }
          } else null
      val editor = prefs.edit().putString(prefKey, plaintext)
      try {
        if (!editor.commit()) throw IOException("Could not persist engine state")
      } catch (failure: Exception) {
        if (!previous.isNullOrEmpty()) {
          try {
            prefs.edit { putString(prefKey, previous) }
          } catch (e: Exception) {
            failure.addSuppressed(e)
          }
        }
        throw failure
      }
    }
  }

  @Throws(IOException::class, GeneralSecurityException::class)
  override fun decryptFromPref(prefKey: String?): String? {
    val prefs = getEncryptedPrefs()
    return synchronized(prefs) { prefs.getString(prefKey, null) }
  }

  override fun getStateStoreKeysJSON(): String {
    val prefix = "statestore-"
    val prefs = getEncryptedPrefs()
    val keys =
        synchronized(prefs) { prefs.all.keys }
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
    return org.json.JSONArray(keys).toString()
  }

  // Reuse the thread-safe preferences handle. Opening it repeats Android
  // Keystore and keyset initialization on every policy and state read.
  private val statePreferences: SharedPreferences by lazy {
    val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    EncryptedSharedPreferences.create(
        this,
        "secret_shared_prefs",
        key,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
  }

  @Throws(IOException::class, GeneralSecurityException::class)
  fun getEncryptedPrefs(): SharedPreferences = statePreferences

  /*
   * setAbleToStartVPN remembers whether or not we're able to start the VPN
   * by storing this in a shared preference. This allows us to check this
   * value without needing a fully initialized instance of the application.
   */
  private fun updateConnStatus(ableToStartVPN: Boolean) {
    setAbleToStartVPN(ableToStartVPN)
    TSLog.d("App", "Set Tile Ready: $ableToStartVPN")
  }

  override fun getDeviceName(): String {
    android.provider.Settings.Global.getString(
            contentResolver,
            android.provider.Settings.Global.DEVICE_NAME,
        )
        ?.let {
          return it
        }

    val manu = Build.MANUFACTURER
    var model = Build.MODEL
    val idx = model.lowercase(Locale.getDefault()).indexOf(manu.lowercase(Locale.getDefault()))
    if (idx != -1) {
      model = model.substring(idx + manu.length).trim()
    }
    return "$manu $model"
  }

  override fun getOSVersion(): String = Build.VERSION.RELEASE

  override fun getSDKInt(): Long = Build.VERSION.SDK_INT.toLong()

  override fun isChromeOS(): Boolean {
    return packageManager.hasSystemFeature("android.hardware.type.pc")
  }

  override fun isClientLoggingEnabled(): Boolean {
    return getIsClientLoggingEnabled()
  }

  @Serializable
  data class AddrJson(
      val ip: String,
      val prefixLen: Int,
  )

  @Serializable
  data class InterfaceJson(
      val name: String,
      val index: Int,
      val mtu: Int,
      val up: Boolean,
      val broadcast: Boolean,
      val loopback: Boolean,
      val pointToPoint: Boolean,
      val multicast: Boolean,
      val addrs: List<AddrJson>,
  )

  override fun getInterfacesAsJson(): String {
    val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
    val out = ArrayList<InterfaceJson>(interfaces.size)

    for (nif in interfaces) {
      try {
        val addrs = ArrayList<AddrJson>()
        for (ia in nif.interfaceAddresses) {
          val addr = ia.address ?: continue
          // hostAddress is stable and avoids InterfaceAddress.toString() formatting risks.
          val host = addr.hostAddress ?: continue
          addrs.add(AddrJson(ip = host, prefixLen = ia.networkPrefixLength.toInt()))
        }

        out.add(
            InterfaceJson(
                name = nif.name,
                index = nif.index,
                mtu = nif.mtu,
                up = nif.isUp,
                broadcast = nif.interfaceAddresses.any { it.broadcast != null },
                loopback = nif.isLoopback,
                pointToPoint = nif.isPointToPoint,
                multicast = nif.supportsMulticast(),
                addrs = addrs,
            ),
        )
      } catch (_: Exception) {
        continue
      }
    }

    return interfaceJson.encodeToString(out)
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyBooleanValue(key: String): Boolean {
    return getSyspolicyStringValue(key) == "true"
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyStringValue(key: String): String {
    val setting = MDMSettings.allSettingsByKey[key]?.flow?.value
    if (setting?.isSet != true) {
      throw MDMSettings.NoSuchKeyException()
    }
    return setting.value?.toString() ?: ""
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyStringArrayJSONValue(key: String): String {
    val setting = MDMSettings.allSettingsByKey[key] as? StringArrayListMDMSetting
    val values = setting?.flow?.value?.value ?: throw MDMSettings.NoSuchKeyException()
    return Json.encodeToString(values)
  }

  fun notifyPolicyChanged() {
    app.notifyPolicyChanged()
    // A managed phone uses only its administrator's DNS choice.
    NetworkChangeCallback.republishDns()
  }

  override fun hardwareAttestationKeySupported(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    } else {
      false
    }
  }

  // Loading AndroidKeyStore is not free, and every attestation call needs it.
  private val hardwareKeyStore by lazy { HardwareKeyStore() }

  private fun getKeyStore(): HardwareKeyStore {
    if (hardwareAttestationKeySupported()) {
      return hardwareKeyStore
    } else {
      throw UnsupportedOperationException()
    }
  }

  override fun hardwareAttestationKeyCreate(): String {
    return getKeyStore().createKey()
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyRelease(id: String) {
    return getKeyStore().releaseKey(id)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeySign(id: String, data: ByteArray): ByteArray {
    return getKeyStore().sign(id, data)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyPublic(id: String): ByteArray {
    return getKeyStore().public(id)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyLoad(id: String) {
    return getKeyStore().load(id)
  }

  override fun bindSocketToNetwork(fd: Int): Boolean {
    val net =
        NetworkChangeCallback.cachedDefaultNetwork
            ?: run {
              TSLog.d(TAG, "bindSocketToActiveNetwork: no cached default network; noop")
              return false
            }

    val iface = NetworkChangeCallback.cachedDefaultInterfaceName

    TSLog.d(
        TAG,
        "bindSocketToActiveNetwork: binding fd=$fd to net=$net iface=$iface",
    )

    return try {
      android.os.ParcelFileDescriptor.fromFd(fd).use { pfd -> net.bindSocket(pfd.fileDescriptor) }
      true
    } catch (e: Exception) {
      TSLog.w(
          TAG,
          "bindSocketToActiveNetwork: bind failed fd=$fd net=$net iface=$iface: $e",
      )
      false
    }
  }

  override fun getUserCACertsPEM(): ByteArray {
    val ks = java.security.KeyStore.getInstance("AndroidCAStore")
    ks.load(null)
    val sb = StringBuilder()
    val encoder = android.util.Base64.NO_WRAP
    for (alias in ks.aliases()) {
      if (!alias.startsWith("user:")) continue
      val cert = ks.getCertificate(alias) ?: continue
      val pem = android.util.Base64.encodeToString(cert.encoded, encoder)
      sb.append("-----BEGIN CERTIFICATE-----\n")
      pem.chunked(64).forEach { sb.append(it).append('\n') }
      sb.append("-----END CERTIFICATE-----\n")
    }
    return sb.toString().toByteArray(Charsets.UTF_8)
  }
}

/**
 * UninitializedApp contains all of the methods of App that can be used without having to initialize
 * the Go backend. This is useful when you want to access functions on the App without creating side
 * effects from starting the Go backend (such as launching the VPN).
 */
open class UninitializedApp : Application() {
  protected val notificationManager by lazy { NotificationManagerCompat.from(this) }

  companion object {
    const val TAG = "UninitializedApp"
    const val STATUS_NOTIFICATION_ID = 1
    const val STATUS_EXIT_NODE_FAILURE_NOTIFICATION_ID = 2
    const val START_FAILURE_NOTIFICATION_ID = 4
    const val STATUS_CHANNEL_ID = "tailscale-status"
    const val LIVE_CHANNEL_ID = "waymesh-connected"
    private const val FAILURE_CHANNEL_ID = "start_vpn_channel"
    // Key for shared preference that tracks whether or not we're able to start
    // the VPN (i.e. we're logged in and machine is authorized).
    private const val ABLE_TO_START_VPN_KEY = "ableToStartVPN"
    private const val TUNNEL_ACTIVE_KEY = "tunnelActive"

    // The value is 'disallowedApps' as it used to represent
    // only disallowed applications. This has been changed
    // and allowing/disallowing is based on ALLOW_SELECTED_APPS_KEY
    //
    // The value is kept the same to not reset everyone's configuration
    private const val SELECTED_APPS_KEY = "disallowedApps"
    private const val ALLOW_SELECTED_APPS_KEY = "allowSelectedApps"

    private const val IS_CLIENT_LOGGING_ENABLED_KEY = "isClientLoggingEnabled"
    // File for shared preferences that are not encrypted.
    private const val UNENCRYPTED_PREFERENCES = "unencrypted"
    private lateinit var appInstance: UninitializedApp

    @Volatile lateinit var appViewModel: AppViewModel

    // A tunnel runs only in a process that App.get() has initialized.
    private fun backendStarted() = ::appViewModel.isInitialized

    @JvmStatic
    fun get(): UninitializedApp {
      return appInstance
    }

    /**
     * Return the name of the active (but not the selected/prior one) exit node based on the
     * provided [Ipn.Prefs] and [Netmap.NetworkMap].
     *
     * @return The name of the exit node or `null` if there isn't one.
     */
    fun getExitNodeName(prefs: Ipn.Prefs?, netmap: Netmap.NetworkMap?): String? {
      return prefs?.activeExitNodeID?.let { exitNodeID ->
        netmap?.Peers?.find { it.StableID == exitNodeID }?.exitNodeName
      }
    }
  }

  // An incoming boundary event can wake a cold process without a tunnel.
  fun hasActiveVpn(): Boolean = backendStarted() && appViewModel.vpnActive.value

  // The backend can be running for sign-in or sharing without a VPN service.
  internal val tunnelRequested = MutableStateFlow(false)

  protected fun setUnprotectedInstance(instance: UninitializedApp) {
    appInstance = instance
  }

  protected fun setAbleToStartVPN(rdy: Boolean) {
    if (isAbleToStartVPN() != rdy)
        getUnencryptedPrefs().edit { putBoolean(ABLE_TO_START_VPN_KEY, rdy) }
  }

  /** This function can be called without initializing the App. */
  fun isAbleToStartVPN(): Boolean {
    return getUnencryptedPrefs().getBoolean(ABLE_TO_START_VPN_KEY, false)
  }

  // Cleared only when a session ends on purpose. An update kills the process with this still set.
  internal var tunnelWasActive: Boolean
    get() = getUnencryptedPrefs().getBoolean(TUNNEL_ACTIVE_KEY, false)
    set(active) {
      if (tunnelWasActive != active)
          getUnencryptedPrefs().edit { putBoolean(TUNNEL_ACTIVE_KEY, active) }
    }

  private fun getUnencryptedPrefs(): SharedPreferences {
    return getSharedPreferences(UNENCRYPTED_PREFERENCES, MODE_PRIVATE)
  }

  // Only the temporary sign-in service observes this. A VPN start
  // cancels the waiter before requesting a tunnel.
  internal val awaitingBrowser = MutableStateFlow(false)

  fun releaseLoginService() {
    if (Notifier.state.value == Ipn.State.NeedsLogin || Notifier.state.value == Ipn.State.Stopped)
        awaitingBrowser.value = false
  }

  fun startForegroundForLogin() {
    // Both custom-server and auth-key sign-ins can have installed a new, blank profile.
    retireAccountRecovery()
    // Android 14 grants the systemExempted type only after VPN consent. Without it startForeground
    // fails, and a foreground start that never enters the foreground crashes the process.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasVpnConsent()) return
    awaitingBrowser.value = true
    val intent =
        Intent(this, IPNService::class.java).apply {
          action = IPNService.ACTION_START_FOREGROUND_ONLY
        }
    try {
      startForegroundService(intent)
    } catch (e: Exception) {
      awaitingBrowser.value = false
      TSLog.e(TAG, "startForegroundForLogin hit exception: $e")
    }
  }

  fun startVPN() = sendVpnStart(null)

  internal fun startAutomaticVPN(deadline: Long = 0) = sendVpnStart(deadline)

  internal fun startForNetworkRule(identity: UUID) = sendVpnStart(0, networkRuleAccount = identity)

  internal fun startAfterUpdate() = sendVpnStart(0, IPNService.ACTION_RESUME_AFTER_UPDATE)

  // Success means Android accepted the command. The service and the engine
  // report whether a tunnel actually came up.
  private fun sendVpnStart(
      deadline: Long?,
      command: String = IPNService.ACTION_START_VPN,
      networkRuleAccount: UUID? = null,
  ): Boolean {
    try {
      if (android.net.VpnService.prepare(this) == null) {
        val intent =
            Intent(this, IPNService::class.java).apply {
              action = command
              if (deadline != null) putExtra(IPNService.AUTO_DEADLINE, deadline)
              if (networkRuleAccount != null)
                  putExtra(IPNService.NETWORK_RULE_ACCOUNT, networkRuleAccount.toString())
            }
        // PendingIntent ignores extras when matching. A rule must never replace
        // an explicit start or the reconnect requested by an account switch.
        val requestCode =
            when {
              deadline == null -> 0
              networkRuleAccount != null -> 2
              else -> 1
            }
        PendingIntent.getForegroundService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            .send()
        return true
      }
    } catch (e: Exception) {
      TSLog.e(TAG, "Could not start VPN: ${e.javaClass.simpleName}")
    }
    return false
  }

  // Neither a queued timed start nor an update retry may follow us to another account.
  internal fun retireAccountRecovery() {
    synchronized(UpdateReconnect) {
      if (!hasActiveVpn()) tunnelWasActive = false
      UpdateReconnect.clear(toolsPrefs())
    }
    Everyday.clearPause()
  }

  fun stopVPN(): Boolean {
    val started = backendStarted()
    if (
        started &&
            !sendVpnCommand(IPNService.ACTION_STOP_VPN) &&
            (hasActiveVpn() ||
                tunnelRequested.value ||
                (!Everyday.paused() && !UpdateReconnect.pending(toolsPrefs())))
    ) {
      notifyVpnFailure(R.string.vpn_stop_failed)
      return false
    }
    // A cold process may have a pause or update recovery pending. A stale
    // notification by itself must not disable the user's network rules.
    tunnelWasActive = false
    val prefs = toolsPrefs()
    // stayDisconnected already holds Everyday. Take it first and publish the hold before
    // clearing recovery so a queued replacement start fails the service's automation check.
    synchronized(Everyday) {
      synchronized(UpdateReconnect) {
        if (started || Everyday.paused() || UpdateReconnect.pending(prefs))
            Everyday.holdAutomation(true)
        UpdateReconnect.clear(prefs)
      }
    }
    return true
  }

  fun restartVPN() = sendVpnCommand(IPNService.ACTION_RESTART_VPN)

  private fun sendVpnCommand(action: String): Boolean =
      try {
        startService(Intent(this, IPNService::class.java).setAction(action)) != null
      } catch (e: Exception) {
        TSLog.e(TAG, "Could not dispatch $action: ${e.javaClass.simpleName}")
        false
      }

  fun createNotificationChannel(id: String, name: String, description: String, importance: Int) {
    val channel = NotificationChannel(id, name, importance)
    channel.description = description
    notificationManager.createNotificationChannel(channel)
  }

  private val livePreference by lazy {
    val prefs = getUnencryptedPrefs()
    MutableStateFlow(
        ConnectionDisplay(
            timer = prefs.getBoolean(StatusOption.Timer.preference, false),
            chip = prefs.getBoolean(StatusOption.Chip.preference, false),
        ),
    )
  }
  internal val liveStatus by lazy { livePreference.asStateFlow() }
  @Volatile internal var connectedSince: Long? = null

  @Volatile private var dismissedSession: Long? = null

  internal fun setLiveStatus(option: StatusOption, enabled: Boolean) {
    getUnencryptedPrefs().edit { putBoolean(option.preference, enabled) }
    if (enabled && option == StatusOption.Chip) dismissedSession = null
    livePreference.update { it.withOption(option, enabled) }
  }

  internal fun hideStatusChip(session: Long, dismissed: Boolean) {
    if (session != connectedSince) return
    if (dismissed) dismissedSession = session else setLiveStatus(StatusOption.Chip, false)
  }

  fun notifyStatus(
      vpnRunning: Boolean,
      hideDisconnectAction: Boolean,
      exitNodeName: String? = null,
      starting: Boolean = false,
  ) {
    // Respect dismissal across network-map and exit-node updates. The service
    // still posts its required foreground notification on a new start.
    if (!starting && vpnRunning && connectedSince != null && dismissedSession == connectedSince)
        return
    notifyStatus(
        buildStatusNotification(
            vpnRunning,
            hideDisconnectAction,
            exitNodeName,
            if (starting) R.string.starting else null,
        ),
    )
  }

  fun notifyStatus(notification: Notification, id: Int = STATUS_NOTIFICATION_ID) {
    if (
        android.os.Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
    ) {
      return
    }
    notificationManager.notify(id, notification)
  }

  /** Creates the channel for failures that need the user, and returns its ID. */
  fun failureChannel(): String {
    createNotificationChannel(
        FAILURE_CHANNEL_ID,
        getString(R.string.vpn_start),
        getString(
            R.string
                .notifications_delivered_when_user_interaction_is_required_to_establish_the_vpn_tunnel,
        ),
        NotificationManagerCompat.IMPORTANCE_HIGH,
    )
    return FAILURE_CHANNEL_ID
  }

  /** Tells the user to open the app, which handles sign-in and VPN consent. */
  fun notifyVpnFailure(@androidx.annotation.StringRes title: Int) {
    try {
      val intent =
          Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
      val pendingIntent =
          PendingIntent.getActivity(
              this,
              START_FAILURE_NOTIFICATION_ID,
              intent,
              PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
          )
      notifyStatus(
          NotificationCompat.Builder(this, failureChannel())
              .setSmallIcon(R.drawable.ic_notification)
              .setContentTitle(getString(title))
              .setContentText(getString(R.string.body_open_tailscale))
              .setContentIntent(pendingIntent)
              .setAutoCancel(true)
              .build(),
          START_FAILURE_NOTIFICATION_ID,
      )
    } catch (e: RuntimeException) {
      TSLog.w(TAG, "Failed to report VPN command failure: ${e.javaClass.simpleName}")
    }
  }

  fun buildStatusNotification(
      vpnRunning: Boolean,
      hideDisconnectAction: Boolean,
      exitNodeName: String? = null,
      titleOverride: Int? = null,
  ): Notification {
    val title =
        getString(titleOverride ?: if (vpnRunning) R.string.connected else R.string.not_connected)
    val session = connectedSince?.takeIf { titleOverride == null && vpnRunning }
    val display =
        liveStatus.value.forSession(session, Build.VERSION.SDK_INT >= 36, dismissedSession)
    val since = session?.takeIf { display.timer }
    val promote = display.chip
    val message =
        when {
          titleOverride != null || !vpnRunning -> null
          exitNodeName != null -> getString(R.string.using_exit_node, exitNodeName)
          since != null || promote -> getString(R.string.wm_live_direct)
          else -> null
        }
    val icon = if (vpnRunning) R.drawable.ic_notification else R.drawable.ic_notification_disabled
    val action =
        if (vpnRunning) IPNReceiver.INTENT_DISCONNECT_VPN else IPNReceiver.INTENT_CONNECT_VPN
    val actionLabel = getString(if (vpnRunning) R.string.disconnect else R.string.connect)
    val buttonIntent =
        Intent(this, NotificationActionReceiver::class.java).apply { this.action = action }
    val pendingButtonIntent: PendingIntent =
        PendingIntent.getBroadcast(
            this,
            0,
            buttonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val intent =
        Intent(this, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
    val pendingIntent: PendingIntent =
        PendingIntent.getActivity(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val builder =
        NotificationCompat.Builder(
                this,
                if (since != null || promote) LIVE_CHANNEL_ID else STATUS_CHANNEL_ID,
            )
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(!vpnRunning)
            .setOnlyAlertOnce(true)
            .setOngoing(vpnRunning)
            .setShowWhen(since != null)
            .setUsesChronometer(since != null)
            .apply {
              // System UI ticks the chronometer. No periodic service work or wakeups.
              if (since != null)
                  setWhen(
                      System.currentTimeMillis() -
                          (android.os.SystemClock.elapsedRealtime() - since),
                  )
            }
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
    if (titleOverride != R.string.machine_auth_required && (!vpnRunning || !hideDisconnectAction)) {
      builder.addAction(
          NotificationCompat.Action.Builder(0, actionLabel, pendingButtonIntent).build(),
      )
    }
    if (promote && session != null) {
      builder
          .setRequestPromotedOngoing(true)
          .setShortCriticalText(getString(R.string.wm_chip_label))
          .setDeleteIntent(StatusChipReceiver.intent(this, session, dismissed = true))
          .addAction(
              0,
              getString(R.string.wm_chip_off),
              StatusChipReceiver.intent(this, session, dismissed = false),
          )
    }
    return builder.build()
  }

  fun getIsClientLoggingEnabled(): Boolean {

    // Force client logging to be enabled, when the device is managed by MDM
    // Later this could become a dedicated MDMSetting / restriction.
    if (MDMSettings.isMDMConfigured) {
      return true
    }

    return getUnencryptedPrefs().getBoolean(IS_CLIENT_LOGGING_ENABLED_KEY, false)
  }

  fun updateIsClientLoggingEnabled(value: Boolean) {
    getUnencryptedPrefs().edit { putBoolean(IS_CLIENT_LOGGING_ENABLED_KEY, value) }
    App.get().getLibtailscaleApp().setClientLoggingEnabled(getIsClientLoggingEnabled())
  }

  // RoutingProfiles calls this on a worker thread and checks persistence
  // before requesting a single tunnel refresh.
  @android.annotation.SuppressLint("UseKtx") // Need the Boolean commit result for rollback.
  internal fun saveProfilePackages(names: Set<String>, include: Boolean): Boolean =
      getUnencryptedPrefs()
          .edit()
          .putBoolean(ALLOW_SELECTED_APPS_KEY, include)
          .putStringSet(SELECTED_APPS_KEY, names.toSet())
          .commit()

  // Both keys are written by one editor. Read the same snapshot so that the
  // selected packages are never interpreted using the opposite list mode.
  internal fun selectedAppRules(): AppRules {
    val values = getUnencryptedPrefs().all
    return AppRules(
        values[ALLOW_SELECTED_APPS_KEY] == true,
        (values[SELECTED_APPS_KEY] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
    )
  }

  internal val installedPolicy = MutableStateFlow<InstalledPolicy?>(null)
  internal val appRulesRevision = MutableStateFlow(0L)

  internal fun refreshAppRulesIfNeeded(): Boolean {
    // The service reads the preference pair on subscription and on each edit.
    // Keep the command fallback for a service that is still starting.
    if (appRulesRevision.subscriptionCount.value > 0) {
      appRulesRevision.update { it + 1 }
      return true
    }
    return !shouldRestartForAppRules(Notifier.state.value, appViewModel.vpnActive.value) ||
        installedPolicy.value?.policy == currentBuilderPolicy() ||
        restartVPN()
  }

  fun updateUserSelectedPackages(packageNames: Set<String>, allowSelected: Boolean): Boolean {
    if (packageNames.any { it.isBlank() } || (allowSelected && packageNames.isEmpty())) return false
    if (selectedAppRules() != AppRules(allowSelected, packageNames)) {
      getUnencryptedPrefs().edit {
        putBoolean(ALLOW_SELECTED_APPS_KEY, allowSelected)
        putStringSet(SELECTED_APPS_KEY, packageNames.toSet())
      }
    }
    return refreshAppRulesIfNeeded()
  }

  fun getAppScopedViewModel(): AppViewModel {
    return appViewModel
  }

  val builtInDisallowedPackageNames: List<String> =
      listOf(
          // RCS/Jibe https://github.com/tailscale/tailscale/issues/2322
          "com.google.android.apps.messaging",
          // Android Auto https://github.com/tailscale/tailscale/issues/3828
          "com.google.android.projection.gearhead",
          // GoPro https://github.com/tailscale/tailscale/issues/2554
          "com.gopro.smarty",
          // Sonos https://github.com/tailscale/tailscale/issues/2548
          "com.sonos.acr",
          "com.sonos.acr2",
          // Google Chromecast https://github.com/tailscale/tailscale/issues/3636
          "com.google.android.apps.chromecast.app",
          // Voicemail https://github.com/tailscale/tailscale/issues/13199
          "com.samsung.attvvm",
          "com.att.mobile.android.vvm",
          "com.tmobile.vvm.application",
          "com.metropcs.service.vvm",
          "com.mizmowireless.vvm",
          "com.vna.service.vvm",
          "com.dish.vvm",
          "com.comcast.modesto.vvm.client",
          // Android Connectivity Service https://github.com/tailscale/tailscale/issues/14128
          "com.google.android.apps.scone",
      )
}
