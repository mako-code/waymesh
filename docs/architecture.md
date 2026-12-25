# Finding your way around Waymesh

The Android app uses Jetpack Compose and a Go VPN engine. The Android application ID identifies the installed app. Kotlin and Java keep the upstream namespace `com.tailscale.ipn`, and Go keeps the upstream module path. This makes upstream changes easier to compare.

## Trace a connection

1. [MainActivity](../android/src/main/java/com/tailscale/ipn/MainActivity.kt) hosts the UI. Find destinations in [AppRoutes](../android/src/main/java/com/tailscale/ipn/ui/navigation/AppRoutes.kt) and composables in [ui/view](../android/src/main/java/com/tailscale/ipn/ui/view). Start with SetupView for onboarding or MainView for the device list.
2. [App](../android/src/main/java/com/tailscale/ipn/App.kt) coordinates service requests. [IPNService](../android/src/main/java/com/tailscale/ipn/IPNService.kt) owns Android VPN service lifecycle events. [VPNServiceBuilder](../android/src/main/java/com/tailscale/ipn/VPNServiceBuilder.kt) configures the Android tunnel.
3. [Client](../android/src/main/java/com/tailscale/ipn/ui/localapi/Client.kt) talks to the embedded engine through the [local API bridge](../libtailscale/localapi.go). [backend.go](../libtailscale/backend.go) connects the engine to Android. [tunnelpolicy.go](../libtailscale/tunnelpolicy.go) decides when to install, retain or close a tunnel. Test approval and login states before changing routing.
4. [Notifier](../android/src/main/java/com/tailscale/ipn/ui/notifier/Notifier.kt) publishes engine updates as Kotlin flows. Observe these in the [view models](../android/src/main/java/com/tailscale/ipn/ui/viewModel). A button press requests a change. Wait for observed state before presenting it as connected.

## Choose a starting point

| Change | Read first | Check |
| --- | --- | --- |
| Appearance or motion | [Theme](../android/src/main/java/com/tailscale/ipn/ui/theme) and [shared components](../android/src/main/java/com/tailscale/ipn/ui/components) | Light, dark, large text and reduced motion |
| Pause and network rules | [Everyday.kt](../android/src/main/java/com/tailscale/ipn/Everyday.kt) and [EverydayTest](../android/src/test/kotlin/com/tailscale/ipn/EverydayTest.kt) | Manual stop, stale worker, account switch |
| Routing and Places | [RoutingProfiles](../android/src/main/java/com/tailscale/ipn/RoutingProfiles.kt) and [Places](../android/src/main/java/com/tailscale/ipn/places) | Revoked permissions and unavailable routes |
| Updates | [Updater](../android/src/main/java/com/tailscale/ipn/update/Updater.kt) and [UpdaterTest](../android/src/test/kotlin/com/tailscale/ipn/update/UpdaterTest.kt) | Checksum mismatch, another signer, dismissed prompt and an active exit node |
| Widget and automation | [WaymeshWidget](../android/src/main/java/com/tailscale/ipn/WaymeshWidget.kt) and [IPNReceiver](../android/src/main/java/com/tailscale/ipn/IPNReceiver.java) | VPN consent, disabled automation and duplicate actions |
| Engine or DNS | [libtailscale](../libtailscale) and [SmartDnsTest](../android/src/test/kotlin/com/tailscale/ipn/SmartDnsTest.kt) | Go tests, local name lookup and network transitions |

## Test boundaries

Use [local checks](building.md#local-build) for fast feedback. The [emulator suite](../integration/androidvmtest) uses a test control server and synthetic peers. Integration uses Waymesh Dev and its debug-only login receiver. The smoke workflow drives a minified build through the UI with a temporary signing key. These tests clear app data and change emulator settings. Use a disposable emulator only.

Go changes require a fresh native archive. The Makefile builds it with gomobile and Gradle packages it from android/libs. Keep engine updates separate from UI work. See [official updates](upstream.md) for both and the [build guide](building.md#github-release-apk) for version and ABI checks.
