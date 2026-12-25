// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration.SCREENLAYOUT_SIZE_LARGE
import android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.ShowHide
import com.tailscale.ipn.ui.components.LocalPeerTransition
import com.tailscale.ipn.ui.dataSource.DNSSettingsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.ExitNodePickerDataSourceImpl
import com.tailscale.ipn.ui.dataSource.HealthDataSourceImpl
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.LoginQRDataSourceImpl
import com.tailscale.ipn.ui.dataSource.PeerDetailsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.RunExitNodeDataSourceImpl
import com.tailscale.ipn.ui.dataSource.SettingsDataSourceImpl
import com.tailscale.ipn.ui.dataSource.SubnetRoutingDataSourceImpl
import com.tailscale.ipn.ui.dataSource.TailnetLockSetupDataSourceImpl
import com.tailscale.ipn.ui.dataSource.UserSwitcherDataSourceImpl
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.navigation.AboutRoute
import com.tailscale.ipn.ui.navigation.AppearanceRoute
import com.tailscale.ipn.ui.navigation.BugReportRoute
import com.tailscale.ipn.ui.navigation.ControlsRoute
import com.tailscale.ipn.ui.navigation.DNSSettingsRoute
import com.tailscale.ipn.ui.navigation.ExitNodesRoute
import com.tailscale.ipn.ui.navigation.HealthRoute
import com.tailscale.ipn.ui.navigation.IntroRoute
import com.tailscale.ipn.ui.navigation.LoginWithAuthKeyRoute
import com.tailscale.ipn.ui.navigation.LoginWithCustomControlRoute
import com.tailscale.ipn.ui.navigation.MDMSettingsRoute
import com.tailscale.ipn.ui.navigation.MainRoute
import com.tailscale.ipn.ui.navigation.ManagedByRoute
import com.tailscale.ipn.ui.navigation.MullvadCountryRoute
import com.tailscale.ipn.ui.navigation.MullvadInfoRoute
import com.tailscale.ipn.ui.navigation.MullvadRoute
import com.tailscale.ipn.ui.navigation.NotificationsRoute
import com.tailscale.ipn.ui.navigation.PeerDetailsRoute
import com.tailscale.ipn.ui.navigation.PermissionsRoute
import com.tailscale.ipn.ui.navigation.PlacesRoute
import com.tailscale.ipn.ui.navigation.RunExitNodeRoute
import com.tailscale.ipn.ui.navigation.SearchRoute
import com.tailscale.ipn.ui.navigation.SettingsRoute
import com.tailscale.ipn.ui.navigation.SplitTunnelingRoute
import com.tailscale.ipn.ui.navigation.SubnetRoutingRoute
import com.tailscale.ipn.ui.navigation.TaildropDirRoute
import com.tailscale.ipn.ui.navigation.TailnetLockRoute
import com.tailscale.ipn.ui.navigation.TransferRoute
import com.tailscale.ipn.ui.navigation.UpdateRoute
import com.tailscale.ipn.ui.navigation.UserSwitcherRoute
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.theme.AppTheme
import com.tailscale.ipn.ui.theme.configureWaymeshWindow
import com.tailscale.ipn.ui.theme.motionAllowed
import com.tailscale.ipn.ui.util.AndroidTVUtil
import com.tailscale.ipn.ui.util.DeepLinkNavigator
import com.tailscale.ipn.ui.util.set
import com.tailscale.ipn.ui.util.universalFit
import com.tailscale.ipn.ui.view.AboutView
import com.tailscale.ipn.ui.view.BugReportView
import com.tailscale.ipn.ui.view.DNSSettingsView
import com.tailscale.ipn.ui.view.ExitNodePickerView
import com.tailscale.ipn.ui.view.HealthView
import com.tailscale.ipn.ui.view.IntroView
import com.tailscale.ipn.ui.view.LoginQRView
import com.tailscale.ipn.ui.view.LoginWithAuthKeyView
import com.tailscale.ipn.ui.view.LoginWithCustomControlURLView
import com.tailscale.ipn.ui.view.MDMSettingsDebugView
import com.tailscale.ipn.ui.view.MainView
import com.tailscale.ipn.ui.view.MainViewNavigation
import com.tailscale.ipn.ui.view.ManagedByView
import com.tailscale.ipn.ui.view.MullvadExitNodePickerListView
import com.tailscale.ipn.ui.view.MullvadExitNodePickerView
import com.tailscale.ipn.ui.view.MullvadInfoView
import com.tailscale.ipn.ui.view.NotificationsView
import com.tailscale.ipn.ui.view.PeerDetailsView
import com.tailscale.ipn.ui.view.PermissionsView
import com.tailscale.ipn.ui.view.PrimaryActionButton
import com.tailscale.ipn.ui.view.RunExitNodeView
import com.tailscale.ipn.ui.view.SearchView
import com.tailscale.ipn.ui.view.SettingsView
import com.tailscale.ipn.ui.view.SplitTunnelAppPickerView
import com.tailscale.ipn.ui.view.SubnetRoutingView
import com.tailscale.ipn.ui.view.TaildropDirView
import com.tailscale.ipn.ui.view.TaildropDirectoryPickerPrompt
import com.tailscale.ipn.ui.view.TailnetLockSetupView
import com.tailscale.ipn.ui.view.UpdateView
import com.tailscale.ipn.ui.view.UserSwitcherView
import com.tailscale.ipn.ui.view.pickTaildropDir
import com.tailscale.ipn.ui.view.rememberLaunchFailure
import com.tailscale.ipn.ui.viewModel.AppViewModel
import com.tailscale.ipn.ui.viewModel.CustomLoginNav
import com.tailscale.ipn.ui.viewModel.DNSSettingsViewModel
import com.tailscale.ipn.ui.viewModel.DNSSettingsViewModelFactory
import com.tailscale.ipn.ui.viewModel.ExitNodePickerNav
import com.tailscale.ipn.ui.viewModel.MainViewModel
import com.tailscale.ipn.ui.viewModel.MainViewModelFactory
import com.tailscale.ipn.ui.viewModel.PermissionsViewModel
import com.tailscale.ipn.ui.viewModel.SettingsNav
import com.tailscale.ipn.ui.viewModel.UserSwitcherNav
import com.tailscale.ipn.update.Updater
import com.tailscale.ipn.util.ShareFileHelper
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// Android can silently block browser launches while the activity is in the background.
// Keep the latest request pending until resume, then claim it once, even across recreation.
internal suspend fun Lifecycle.collectBrowserLogins(
    pending: MutableStateFlow<String?>,
    openBrowser: (String) -> Unit,
) {
  repeatOnLifecycle(Lifecycle.State.RESUMED) {
    pending.collect { url -> if (url != null && pending.compareAndSet(url, null)) openBrowser(url) }
  }
}

class MainActivity : ComponentActivity() {
  private lateinit var navController: NavHostController
  private lateinit var vpnPermissionLauncher: ActivityResultLauncher<Intent>
  private lateinit var appViewModel: AppViewModel
  private lateinit var viewModel: MainViewModel
  private var deepLinkNavigator: DeepLinkNavigator? = null
  private var pendingDeepLink: Uri? = null

  val permissionsViewModel: PermissionsViewModel by viewModels()

  companion object {
    private const val TAG = "Main Activity"
    private const val START_AT_ROOT = "startAtRoot"
    private const val PENDING_DEEP_LINK = "pendingDeepLink"

    // Only the latest browser handoff should bring the app back after authentication.
    private var loginReturn: Job? = null
  }

  // Outgoing destinations can still receive taps while NavHost animates.
  // Never push a duplicate page or let a second Back empty the root stack.
  private fun openPage(route: Any) {
    if (navController.currentBackStackEntry?.lifecycle?.currentState != Lifecycle.State.RESUMED)
        return
    navController.navigate(route) { launchSingleTop = true }
  }

  // Both screens observe the same resolver snapshot and in-flight request.
  // Leaving Settings releases the model, including its subscriptions.
  private fun dnsModel(owner: NavBackStackEntry): DNSSettingsViewModel =
      ViewModelProvider(owner, DNSSettingsViewModelFactory(DNSSettingsDataSourceImpl()))[
          DNSSettingsViewModel::class.java]

  private fun popPage() {
    if (
        navController.currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED &&
            navController.previousBackStackEntry != null
    )
        navController.popBackStack()
  }

  // Async actions may finish after a swipe has already removed their
  // destination. An old callback must not pop a newer instance of that route.
  private inline fun <reified T : Any> backTo(
      source: NavBackStackEntry? = null,
      inclusive: Boolean = false,
  ): () -> Unit = {
    val top = navController.currentBackStackEntry
    if (source != null && top === source) {
      // A browser handoff can temporarily pause the app. Wait for the
      // originating entry, whose lifecycle cancels this on removal.
      source.lifecycleScope.launch {
        source.lifecycle.withResumed {
          if (navController.currentBackStackEntry === source)
              navController.popBackStack<T>(inclusive = inclusive)
        }
      }
    } else if (source == null && top?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
      navController.popBackStack<T>(inclusive = inclusive)
    }
  }

  private fun Context.isLandscapeCapable(): Boolean {
    return (resources.configuration.screenLayout and SCREENLAYOUT_SIZE_MASK) >=
        SCREENLAYOUT_SIZE_LARGE
  }

  // The loginQRCode is used to track whether or not we should be rendering a QR code
  // to the user.  This is used only on TV platforms with no browser in lieu of
  // simply opening the URL.  This should be consumed once it has been handled.
  private val loginQRCode: StateFlow<String?> = MutableStateFlow(null)

  @SuppressLint("SourceLockedOrientationActivity")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // The activity keeps its launch intent. Don't follow the link again after recreation
    // or when reopened from recents, unless it was still waiting for its device.
    if (savedInstanceState != null)
        pendingDeepLink = savedInstanceState.getString(PENDING_DEEP_LINK)?.toUri()
    else if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0)
        pendingDeepLink = deepLinkUri(intent)

    // grab app to make sure it initializes
    App.get()
    appViewModel = (application as App).getAppScopedViewModel()
    viewModel =
        ViewModelProvider(this, MainViewModelFactory(appViewModel)).get(MainViewModel::class.java)

    if (shouldSkipSetup()) setIntroScreenViewed(true)
    // (jonathan) TODO: Force the app to be portrait on small screens until we have
    // proper landscape layout support
    if (!isLandscapeCapable()) {
      requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    // Keep the already-filtered list ready for predictive Back while the
    // activity is visible. A collector with no Compose reads won't recompose
    // the whole NavHost on map updates. The VM clears the list on disconnect.
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.homeDevices.collect {} }
    }
    installSplashScreen()
    configureWaymeshWindow()
    vpnPermissionLauncher =
        registerForActivityResult(VpnPermissionContract()) { granted ->
          if (granted) {
            TSLog.d("VpnPermission", "VPN permission granted")
            appViewModel.setVpnPrepared(true)
            if (!useQRCodeLogin() && Notifier.state.value == Ipn.State.NeedsLogin) {
              viewModel.startBrowserLogin()
            } else App.get().startVPN()
          } else {
            appViewModel.setVpnPrepared(false)
            if (isAnotherVpnActive()) {
              TSLog.d("VpnPermission", "Another VPN is likely active")
              showOtherVPNConflictDialog()
            } else {
              TSLog.d("VpnPermission", "Permission was denied by the user")
              appViewModel.setVpnPrepared(false)

              AlertDialog.Builder(this)
                  .setTitle(R.string.vpn_permission_needed)
                  .setMessage(R.string.vpn_explainer)
                  .setPositiveButton(R.string.try_again) { _, _ ->
                    viewModel.showVPNPermissionLauncherIfUnauthorized()
                  }
                  .setNegativeButton(R.string.cancel, null)
                  .show()
            }
          }
        }
    viewModel.setVpnPermissionLauncher(vpnPermissionLauncher)
    val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val directoryPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
          if (uri != null) {
            try {
              // Try to take persistable permissions for both read and write.
              contentResolver.takePersistableUriPermission(
                  uri,
                  Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
              )
            } catch (e: SecurityException) {
              TSLog.e("MainActivity", "Failed to persist permissions: $e")
            }
            // Check if write permission is actually granted.
            val writePermission =
                this.checkUriPermission(
                    uri,
                    Process.myPid(),
                    Process.myUid(),
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            if (writePermission == PackageManager.PERMISSION_GRANTED) {
              TSLog.d("MainActivity", "Write permission granted for $uri")
              // Files can arrive from now on, also while the app is closed.
              if (Build.VERSION.SDK_INT >= 33 && !AndroidTVUtil.isAndroidTV()) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
              }

              lifecycleScope.launch(Dispatchers.IO) {
                try {
                  // Wake any waiting transfer first, so a prefs failure below can't strand it.
                  ShareFileHelper.setUri(uri.toString())
                  TaildropDirectoryStore.saveFileDirectory(uri)
                  permissionsViewModel.refreshCurrentDir()
                } catch (e: Exception) {
                  TSLog.e("MainActivity", "Failed to set Taildrop root: $e")
                }
              }
            } else {
              ShareFileHelper.cancelDirectoryPicker()
            }
          } else {
            ShareFileHelper.cancelDirectoryPicker()
          }
        }

    setContent {
      // The request is delivered once, so keep it when the activity is recreated.
      var showDialog by rememberSaveable { mutableStateOf(false) }
      val loginQRDataSource = remember { LoginQRDataSourceImpl() }
      val launchFailed = rememberLaunchFailure()

      LaunchedEffect(Unit) { appViewModel.triggerDirectoryPicker.collect { showDialog = true } }

      AppTheme {
        if (showDialog) {
          AlertDialog(
              onDismissRequest = {
                showDialog = false
                ShareFileHelper.cancelDirectoryPicker()
              },
              title = {
                Text(text = stringResource(id = R.string.taildrop_directory_picker_title))
              },
              text = { TaildropDirectoryPickerPrompt() },
              confirmButton = {
                PrimaryActionButton(
                    onClick = {
                      showDialog = false
                      directoryPickerLauncher.pickTaildropDir(launchFailed)
                    },
                ) {
                  Text(text = stringResource(id = R.string.taildrop_directory_picker_button))
                }
              },
          )
        }

        navController = rememberNavController()

        var showIntro by remember { mutableStateOf(needsSetup()) }
        val television = AndroidTVUtil.isAndroidTV()

        LaunchedEffect(navController) {
          val nav = DeepLinkNavigator(navController)
          deepLinkNavigator = nav
          pendingDeepLink?.let {
            when {
              showIntro -> TSLog.d(TAG, "Deep link dropped, intro not viewed: $it")
              !nav.handleOnLaunch(it) -> TSLog.d(TAG, "Deep link handler returned false for $it")
            }
            pendingDeepLink = null
          }
        }

        val frame =
            if (AndroidTVUtil.isAndroidTV())
                Modifier.background(MaterialTheme.colorScheme.inverseSurface).universalFit()
            else Modifier
        Surface(modifier = frame) {
          val animations = motionAllowed()
          // A draw-time request, not a fixed display mode. Avoid a rate vote
          // for static content, reduced motion and power saving.
          val cadence =
              if (animations && android.os.Build.VERSION.SDK_INT >= 35)
                  Modifier.preferredFrameRate(120f)
              else Modifier
          // Navigation 2.10.2 scales predictive exits down to 70%. Use the
          // same full-size crossfade for a quick pop and a seekable gesture.
          val pageIn =
              remember(animations) { if (animations) fadeIn(tween(180)) else EnterTransition.None }
          val pageOut =
              remember(animations) { if (animations) fadeOut(tween(180)) else ExitTransition.None }
          SharedTransitionLayout {
            val shared = this
            NavHost(
                modifier = cadence,
                navController = navController,
                startDestination = MainRoute,
                enterTransition = { pageIn },
                exitTransition = { pageOut },
                popEnterTransition = { pageIn },
                popExitTransition = { pageOut },
                predictivePopEnterTransition = { pageIn },
                predictivePopExitTransition = { pageOut },
            ) {
              val mainViewNav =
                  MainViewNavigation(
                      onControls = { openPage(ControlsRoute) },
                      onSetup =
                          if (shouldSkipSetup()) null
                          else
                              ({
                                getSharedPreferences("introScreen", MODE_PRIVATE).edit {
                                  putBoolean("seen", false)
                                  putBoolean("started", false)
                                }
                                showIntro = true
                              }),
                      onAccounts = { openPage(UserSwitcherRoute) },
                      onNavigateToSettings = { openPage(SettingsRoute) },
                      onNavigateToPeerDetails = { openPage(PeerDetailsRoute(it.StableID)) },
                      onNavigateToExitNodes = { openPage(ExitNodesRoute) },
                      onNavigateToHealth = { openPage(HealthRoute) },
                      onNavigateToSearch = {
                        viewModel.enableSearchAutoFocus()
                        openPage(SearchRoute)
                      },
                  )
              val settingsNav =
                  SettingsNav(
                      controls = { openPage(ControlsRoute) },
                      places = { openPage(PlacesRoute) },
                      appearance = { openPage(AppearanceRoute) },
                      notifications = { openPage(NotificationsRoute) },
                      health = { openPage(HealthRoute) },
                      transfer = { openPage(TransferRoute) },
                      exits = { openPage(ExitNodesRoute) },
                      onNavigateToBugReport = { openPage(BugReportRoute) },
                      onNavigateToAbout = { openPage(AboutRoute) },
                      updates = { openPage(UpdateRoute) },
                      onNavigateToDNSSettings = { openPage(DNSSettingsRoute) },
                      onNavigateToSplitTunneling = { openPage(SplitTunnelingRoute) },
                      onNavigateToTailnetLock = { openPage(TailnetLockRoute) },
                      onNavigateToSubnetRouting = { openPage(SubnetRoutingRoute) },
                      onNavigateToMDMSettings = { openPage(MDMSettingsRoute) },
                      onNavigateToManagedBy = { openPage(ManagedByRoute) },
                      onNavigateToUserSwitcher = { openPage(UserSwitcherRoute) },
                      onNavigateToPermissions = { openPage(PermissionsRoute) },
                      onNavigateBackHome = backTo<MainRoute>(),
                  )
              fun exitNodePickerNav(entry: NavBackStackEntry) =
                  ExitNodePickerNav(
                      onNavigateBackHome = backTo<ExitNodesRoute>(entry, inclusive = true),
                      onNavigateBackToExitNodes = backTo<ExitNodesRoute>(entry),
                      onNavigateToMullvad = { openPage(MullvadRoute) },
                      onNavigateToMullvadInfo = { openPage(MullvadInfoRoute) },
                      onNavigateBackToMullvad = backTo<MullvadRoute>(entry),
                      onNavigateToMullvadCountry = { openPage(MullvadCountryRoute(it)) },
                      onNavigateToRunAsExitNode = { openPage(RunExitNodeRoute) },
                  )
              fun userSwitcherNav(entry: NavBackStackEntry) =
                  UserSwitcherNav(
                      backToSettings = { popPage() },
                      onNavigateHome = backTo<MainRoute>(entry),
                      onNavigateCustomControl = { openPage(LoginWithCustomControlRoute) },
                      onNavigateToAuthKey = { openPage(LoginWithAuthKeyRoute) },
                  )
              fun customLoginNav(entry: NavBackStackEntry) =
                  CustomLoginNav(
                      onNavigateHome = backTo<MainRoute>(entry),
                      backToSettings = {
                        if (navController.currentBackStackEntry === entry) popPage()
                      },
                  )

              composable<MainRoute> {
                val pageScope = this
                androidx.compose.animation.Crossfade(
                    targetState = showIntro && !television,
                    animationSpec = tween(if (animations) 260 else 0),
                    label = "Finish setup",
                ) { showSetup ->
                  if (showSetup) {
                    com.tailscale.ipn.ui.view.SetupView(
                        viewModel = viewModel,
                        openAdmin = { login(it, admin = true) },
                        useServer = { openPage(LoginWithCustomControlRoute) },
                        useKey = { openPage(LoginWithAuthKeyRoute) },
                        finish = {
                          setIntroScreenViewed(true)
                          showIntro = false
                        },
                    )
                  } else
                      CompositionLocalProvider(LocalPeerTransition provides (shared to pageScope)) {
                        MainView(
                            loginAtUrl = { login(it, admin = true) },
                            navigation = mainViewNav,
                            viewModel = viewModel,
                        )
                      }
                }
              }
              composable<SearchRoute> {
                val autoFocus = viewModel.autoFocusSearch
                SearchView(
                    viewModel = viewModel,
                    navController = navController,
                    onNavigateBack = { popPage() },
                    autoFocus = autoFocus,
                )
              }
              composable<PlacesRoute> { com.tailscale.ipn.ui.view.PlacesView { popPage() } }
              composable<AppearanceRoute> { com.tailscale.ipn.ui.view.AppearanceView { popPage() } }
              composable<TransferRoute> {
                com.tailscale.ipn.ui.view.TransferView(viewModel, { openPage(TaildropDirRoute) }) {
                  popPage()
                }
              }
              composable<SettingsRoute> { entry ->
                val dataSource = remember { SettingsDataSourceImpl() }
                SettingsView(
                    settingsNav = settingsNav,
                    dnsModel = remember(entry) { dnsModel(entry) },
                    dataSource = dataSource,
                    mainViewModel = viewModel,
                    appViewModel = appViewModel,
                )
              }
              composable<ExitNodesRoute> { entry ->
                val dataSource = remember { ExitNodePickerDataSourceImpl() }
                ExitNodePickerView(
                    exitNodePickerNav = remember(entry) { exitNodePickerNav(entry) },
                    dataSource = dataSource,
                )
              }
              composable<ControlsRoute> {
                com.tailscale.ipn.ui.view.Controls(
                    viewModel,
                    { popPage() },
                    { openPage(HealthRoute) },
                    { openPage(ExitNodesRoute) },
                )
              }
              composable<HealthRoute> {
                val dataSource = remember { HealthDataSourceImpl() }
                HealthView(
                    vm = viewModel,
                    home = { navController.popBackStack<MainRoute>(false) },
                    exits = { openPage(ExitNodesRoute) },
                    backToSettings = { popPage() },
                    dataSource = dataSource,
                )
              }
              composable<MullvadRoute> { entry ->
                val dataSource = remember { ExitNodePickerDataSourceImpl() }
                MullvadExitNodePickerListView(
                    exitNodePickerNav = remember(entry) { exitNodePickerNav(entry) },
                    dataSource = dataSource,
                )
              }
              composable<MullvadInfoRoute> { entry ->
                MullvadInfoView(remember(entry) { exitNodePickerNav(entry) })
              }
              composable<MullvadCountryRoute> { entry ->
                val route = entry.toRoute<MullvadCountryRoute>()
                val dataSource = remember { ExitNodePickerDataSourceImpl() }
                MullvadExitNodePickerView(
                    countryCode = route.countryCode,
                    exitNodePickerNav = remember(entry) { exitNodePickerNav(entry) },
                    dataSource = dataSource,
                )
              }
              composable<RunExitNodeRoute> { entry ->
                val dataSource = remember { RunExitNodeDataSourceImpl() }
                RunExitNodeView(
                    exitNodePickerNav = remember(entry) { exitNodePickerNav(entry) },
                    dataSource = dataSource,
                )
              }
              composable<PeerDetailsRoute> { entry ->
                val route = entry.toRoute<PeerDetailsRoute>()
                val dataSource = remember { PeerDetailsDataSourceImpl() }
                val currentUser by viewModel.loggedInUser.collectAsStateWithLifecycle()
                CompositionLocalProvider(
                    LocalPeerTransition provides (shared to this),
                    com.tailscale.ipn.ui.view.LocalToolsOwner provides accountKey(currentUser),
                ) {
                  PeerDetailsView(
                      onNavigateBack = { popPage() },
                      nodeId = route.nodeId,
                      dataSource = dataSource,
                  )
                }
              }
              composable<BugReportRoute> { BugReportView(backTo<SettingsRoute>()) }
              composable<DNSSettingsRoute> { entry ->
                val dnsModel =
                    remember(entry) { dnsModel(navController.getBackStackEntry<SettingsRoute>()) }
                DNSSettingsView(
                    backToSettings = backTo<SettingsRoute>(),
                    dnsSettingsViewModel = dnsModel,
                    searchDevices = {
                      viewModel.enableSearchAutoFocus()
                      openPage(SearchRoute)
                    },
                )
              }
              composable<SplitTunnelingRoute> { SplitTunnelAppPickerView(backTo<SettingsRoute>()) }
              composable<SubnetRoutingRoute> {
                val dataSource = remember { SubnetRoutingDataSourceImpl() }
                SubnetRoutingView(
                    backToSettings = backTo<SettingsRoute>(),
                    dataSource = dataSource,
                )
              }
              composable<TailnetLockRoute> {
                val dataSource = remember { TailnetLockSetupDataSourceImpl() }
                TailnetLockSetupView(
                    backToSettings = backTo<SettingsRoute>(),
                    dataSource = dataSource,
                )
              }
              composable<AboutRoute> { AboutView(backTo<SettingsRoute>()) }
              composable<UpdateRoute> { UpdateView(backTo<SettingsRoute>()) }
              composable<MDMSettingsRoute> { MDMSettingsDebugView(backTo<SettingsRoute>()) }
              composable<ManagedByRoute> { ManagedByView(backTo<SettingsRoute>()) }
              composable<UserSwitcherRoute> { entry ->
                val dataSource = remember { UserSwitcherDataSourceImpl() }
                val loginActions = remember { LoginActionsDataSourceImpl() }
                com.tailscale.ipn.ui.util.LoadingIndicator.Wrap {
                  UserSwitcherView(
                      userSwitcherNav = remember(entry) { userSwitcherNav(entry) },
                      dataSource = dataSource,
                      loginActions = loginActions,
                  )
                }
              }
              composable<PermissionsRoute> {
                PermissionsView(
                    backTo<SettingsRoute>(),
                    { openPage(TaildropDirRoute) },
                    { openPage(NotificationsRoute) },
                    permissionsViewModel,
                )
              }
              composable<TaildropDirRoute> {
                TaildropDirView(
                    ::popPage,
                    directoryPickerLauncher,
                    permissionsViewModel,
                )
              }
              composable<NotificationsRoute> {
                NotificationsView(::popPage, ::openApplicationSettings)
              }
              composable<IntroRoute> { IntroView(backTo<MainRoute>()) }
              composable<LoginWithAuthKeyRoute> { entry ->
                val dataSource = remember { viewModel.trackedLogin() }
                LoginWithAuthKeyView(
                    customLoginNav = remember(entry) { customLoginNav(entry) },
                    dataSource = dataSource,
                )
              }
              composable<LoginWithCustomControlRoute> { entry ->
                val dataSource = remember { viewModel.trackedLogin() }
                LoginWithCustomControlURLView(
                    customLoginNav = remember(entry) { customLoginNav(entry) },
                    dataSource = dataSource,
                )
              }
            }
          }
          LaunchedEffect(navController, showIntro) {
            if (television && showIntro && needsSetup()) {
              navController.navigate(IntroRoute)
              setIntroScreenViewed(true)
            }
          }
        }
        // Login actions are app wide.  If we are told about a browse-to-url, we should render it
        // over whatever screen we happen to be on.
        loginQRCode.collectAsState().value?.let {
          LoginQRView(
              onDismiss = { loginQRCode.set(null) },
              dataSource = loginQRDataSource,
          )
        }
      }
    }
  }

  init {
    lifecycleScope.launch {
      // Android ignores a screen opened from the background, so wait until the app is in front.
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        Updater.confirmation.filterNotNull().collect { confirm ->
          Updater.confirmation.value = null
          startActivity(confirm)
        }
      }
    }
    lifecycleScope.launch {
      if (useQRCodeLogin()) {
        // The QR view also reads this URL while the dialog is visible.
        Notifier.browseToURL.collect { url ->
          loginQRCode.set(url)
          if (url != null && ::viewModel.isInitialized) viewModel.browserLogin.finish()
        }
      } else {
        lifecycle.collectBrowserLogins(Notifier.browseToURL) { url ->
          viewModel.browserLogin.finish()
          login(url)
        }
      }
    }
  }

  private fun showOtherVPNConflictDialog() {
    AlertDialog.Builder(this)
        .setTitle(R.string.vpn_permission_denied)
        .setMessage(R.string.multiple_vpn_explainer)
        .setPositiveButton(R.string.go_to_settings) { _, _ ->
          // Intent to open the VPN settings
          val intent = Intent(Settings.ACTION_VPN_SETTINGS)
          startActivity(intent)
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
  }

  // Returns true if we should render a QR code instead of launching a browser
  // for login requests
  private fun useQRCodeLogin(): Boolean {
    return AndroidTVUtil.isAndroidTV()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putString(PENDING_DEEP_LINK, pendingDeepLink?.toString())
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (intent.getBooleanExtra(START_AT_ROOT, false)) {
      if (this::navController.isInitialized) {
        val previousEntry = navController.previousBackStackEntry
        TSLog.d("MainActivity", "onNewIntent: previousBackStackEntry = $previousEntry")
        if (previousEntry != null) {
          navController.popBackStack<MainRoute>(inclusive = false)
        }
        // Already at the root? Preserve the setup state and its in-flight animations.
      }
    }
    deepLinkUri(intent)?.let { uri ->
      val nav = deepLinkNavigator
      if (nav != null) {
        pendingDeepLink = null
        if (!nav.handle(uri)) {
          TSLog.d(TAG, "Deep link handler returned false for $uri")
        }
      } else {
        pendingDeepLink = uri
      }
    }
  }

  private fun deepLinkUri(intent: Intent?): Uri? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val uri = intent.data ?: return null
    if (uri.scheme != "waymesh" || uri.host != "navigate") return null
    return uri
  }

  private fun login(urlString: String, admin: Boolean = false) {
    loginReturn?.cancel()
    loginReturn = null
    val url = urlString.toUri()
    if (
        !url.scheme.equals("https", true) && !url.scheme.equals("http", true) ||
            url.host.isNullOrBlank()
    ) {
      viewModel.browserLogin.finish(com.tailscale.ipn.ui.viewModel.LoginStatus.Failed)
      return
    }
    try {
      // Tailscale completes through the engine, without an app redirect URI.
      // Keep the browser's origin and session visible. Never inspect page contents.
      val provider = CustomTabsClient.getPackageName(this, emptyList())
      val tab =
          CustomTabsIntent.Builder()
              .setColorScheme(CustomTabsIntent.COLOR_SCHEME_SYSTEM)
              .setColorSchemeParams(
                  CustomTabsIntent.COLOR_SCHEME_LIGHT,
                  CustomTabColorSchemeParams.Builder().setToolbarColor(0xfff6f7f4.toInt()).build(),
              )
              .setColorSchemeParams(
                  CustomTabsIntent.COLOR_SCHEME_DARK,
                  CustomTabColorSchemeParams.Builder().setToolbarColor(0xff202320.toInt()).build(),
              )
              .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
              .setShowTitle(false)
              .build()
      if (provider != null) tab.intent.setPackage(provider)
      tab.launchUrl(this, url)
    } catch (e: Exception) {
      if (!com.tailscale.ipn.util.BrowserOpener.openInDefaultBrowser(this, url)) {
        App.get().releaseLoginService()
        TSLog.e(TAG, "Login: failed to open browser: ${e.javaClass.simpleName}")
        AlertDialog.Builder(this)
            .setMessage(R.string.login_browser_unavailable)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        return
      }
    }

    // An existing session can still be Running during reauthentication.
    // Its current state is not evidence that the new sign-in succeeded.
    if (Notifier.state.value == Ipn.State.Running) return

    // Survive activity recreation without retaining the old activity.
    val app = App.get()
    loginReturn =
        app.applicationScope.launch {
          kotlinx.coroutines.withTimeoutOrNull(10 * 60_000L) {
            Notifier.state.first {
              it == Ipn.State.Running || (!admin && it == Ipn.State.NeedsMachineAuth)
            }
          } ?: return@launch
          val intent =
              Intent(app, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                putExtra(START_AT_ROOT, true)
              }
          try {
            app.startActivity(intent)
          } catch (e: Exception) {
            TSLog.e(TAG, "Login: failed to start MainActivity: $e")
          }
        }
  }

  override fun onResume() {
    super.onResume()
    // A user returning manually (including cancelling a browser tab) no
    // longer needs a later state change to bring this activity to the front.
    if (loginReturn != null) {
      loginReturn?.cancel()
      loginReturn = null
      App.get().releaseLoginService()
    }
    // Consent can be revoked while this process is cached, even with no service running.
    appViewModel.setVpnPrepared(hasVpnConsent())
    Updater.resumed.value = true
    Updater.onOpen(this)
    val restrictionsManager =
        this.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
    lifecycleScope.launch(Dispatchers.IO) { MDMSettings.update(App.get(), restrictionsManager) }
  }

  override fun onPause() {
    Updater.resumed.value = false
    super.onPause()
  }

  private fun openApplicationSettings() {
    val intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
          putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(intent)
  }

  private fun shouldSkipSetup() =
      MDMSettings.onboardingFlow.flow.value.value == ShowHide.Hide ||
          MDMSettings.authKey.flow.value.value != null

  private fun needsSetup(): Boolean {
    return !getSharedPreferences("introScreen", Context.MODE_PRIVATE).getBoolean("seen", false)
  }

  private fun setIntroScreenViewed(seen: Boolean) {
    getSharedPreferences("introScreen", Context.MODE_PRIVATE).edit { putBoolean("seen", seen) }
  }
}

class VpnPermissionContract : ActivityResultContract<Intent, Boolean>() {
  override fun createIntent(context: Context, input: Intent): Intent {
    return input
  }

  override fun parseResult(resultCode: Int, intent: Intent?): Boolean {
    return resultCode == Activity.RESULT_OK
  }
}
