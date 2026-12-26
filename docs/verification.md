# Waymesh verification

## In-place upgrades

26 December 2026 · Android 8 and 17 emulators · local test control server · no exit node

We built 1.0.1 and 1.1.2 from their tags and signed each upgrade pair with the same disposable key. With an active VPN, we sent Waymesh to the background and installed the 1.1.3 candidate over it.

- From 1.1.2, a peer received an authenticated request before we reopened Waymesh.
- From 1.0.1, the VPN stayed off in the background. Opening Waymesh restored the connection without tapping Connect or signing in again.
- When we disconnected in 1.0.1 before updating, the VPN stayed off through installation and first launch. Tapping Connect restored peer traffic under the original account.
- The node identity stayed the same in both cases. Reinstalling the candidate restored an active VPN and respected a manual disconnect, including after relaunch.

## Private DNS with NextDNS

25 December 2026 · Emulators running Android 13 and 16 · strict Private DNS set to dns.nextdns.io · no exit node · local test control server

- Over eight reconnects on a slow connection, the previous build pointed the VPN at its own DNS servers for a moment on every one on Android 16 and rebuilt the tunnel twice each time. The new build did neither. Android 13 never showed this.
- Android tested the VPN during outages of 10, 40, 75 and 75 seconds and reported "Private DNS server cannot be accessed" each time. After the network was back, the previous build kept that message for up to 51 seconds on Android 16 and 19 seconds on Android 13. The new build cleared it within 1.2 seconds.
- Turning Private DNS off restored the VPN's DNS servers.

A physical phone and a real carrier handoff were not tested.

## Engine 1.106.7

23 December 2026 · Tailscale 1.106.7 · ARM64 emulator running Android 16 · local test control server

ktfmt, 315 JVM tests, Go tests and release lint passed. The control server announced a newer engine version to both releases. Waymesh 1.1.0 showed a warning on Home and "Update available" in Network health. 1.1.1 showed neither. Announced as a security update, it appeared in 1.1.1 with a pointer to **Settings → Updates**.

**Not checked.** The false connection warning on networks without IPv6. That fix comes from Tailscale's 1.106.6 and its own tests.

## Bug, battery and polish pass

22 December 2026 · Tailscale 1.106.5 · ARM64 emulators running Android 16 and Android 13 · local test control server

ktfmt, 314 JVM tests, Go tests, release lint, the integration suite and all 18 smoke steps passed. The smoke suite now sends a file name containing `#` and `%`, and leaves the share screen while several files are still waiting. The previous build failed both.

Old and new minified ARM64 builds alternated on one emulator with the same account.

| Measurement | Before | After |
|---|---:|---:|
| Launched offline, 60 s, frames drawn | 3,522 | 0 |
| Launched offline, 60 s, process CPU | 25.7 s | 0.02 s |
| Connected in the background, 180 s, thread wakeups | 1,109 and 1,287 | 202 and 516 |
| Connected with Home open, 120 s, thread wakeups | 1,247 and 1,520 | 522 and 826 |
| Cold start, median of 30 | 273 ms | 264 ms |

Wakeups are voluntary context switches summed over the process threads. The cold start difference is within the spread of the samples. With 400 exit nodes, CPU per network update did not differ measurably. An emulator cannot measure energy use.

**Checked by hand.** Opening Waymesh left another VPN connected. Adding an account on another server kept the first account, and a rejected key showed the server's reason. A removed exit node appeared as unavailable. An update without an exit node reconnected.

**Updater.** Throwaway builds updated themselves from a local stand-in for GitHub. A changed file was rejected before Android saw it, and Android rejected an APK from another signer. The VPN returned after a cancelled download, a dismissed prompt, leaving the prompt and an ended process. It stayed off after a manual disconnect. With an exit node active, installing an APK over the app by hand left it without network access in 6 of 8 rounds. In the same rounds the updater succeeded 8 of 8 times and the VPN reconnected.

**Known platform limits.** Updating with an exit node active left Waymesh without network access in 4 of 8 updates before this pass and 3 of 8 after it, until a restart. Android kept its per-app VPN filter for an interface that no longer existed. Android also did not restart the VPN after its process was killed, on either build. Always-on VPN covers that case.

**Not checked.** Real battery drain, Android TV, TalkBack speech, managed devices and Mullvad nodes.

## Large text in Settings and Appearance

Manual procedure, not yet run. Use a disposable Android emulator with Waymesh signed out. No VPN connection is needed.

1. In Android Settings, search for **Font size**. Record the Android version and original slider position. Move the slider to its largest setting and leave display size unchanged.
2. Open Waymesh and tap the settings gear. Scroll from the first row to the last. Check that long labels and descriptions wrap without clipping or overlapping icons, values or arrows. Confirm the last row clears the navigation bar.
3. Open **Appearance**. Check that every palette name is readable. Select **Solstice** to reveal **Snowfall**. Turn on **Animate connections**, then toggle **Snowfall**. Verify that both switches are reachable, respond to taps and stay clear of their labels and descriptions.
4. Scroll back to the top, then return to Settings. Verify that the back button and title remain visible and that you can reopen Appearance.
5. Restore the original palette, motion and snowfall choices and the Android font slider position, even if a check fails. Record the Android version, tested font size, result and any clipped or unreachable controls. Keep personal data out of screenshots.

## 1.0.1 screen review

The review covered all 29 destinations in the Android navigation graph. On an Android 17 Pixel 7 Pro we checked signed-out settings, both alternate sign-in forms, folder access, the split tunneling list and all three palettes in both modes. The Smart DNS heading now stays with its explanation. The app list scrolls as separate rounded rows.

An Android 17 emulator rendered the account, device, Mullvad, exit node, network health and managed screens using sample data. This checks layout and contrast without requiring an enterprise account or a Mullvad subscription. The Android debug build passed 219 unit tests, formatting and lint. Go tests passed with and without the race detector.

## 1.0.0 release preparation

13 December 2026 · Tailscale 1.106.5 · Android 17

The production-signed candidate upgraded an existing installation on an ARM64 emulator. Guided setup and retry reached Tailscale sign-in. Two physical phones received the matching app payload under their existing development signing identity.

On a signed-in Pixel 10 Pro XL, twelve complete network samples passed across connected, paused and disconnected states with strict Private DNS. A device lookup returned ten direct ping replies. A saved profile restored the DNS preference. A 15-minute pause resumed automatically within the first six seconds of sampling after the deadline, with the screen awake. Cancelling an hour-long pause removed the scheduled work. A test place registered and was removed. These tests cover the candidate before the launch link and version-code changes.

Short idle samples do not establish battery endurance. Real geofence crossings, carrier handoffs, sustained deep idle and runtime tests on older Android versions remain open. See the [roadmap](../ROADMAP.md).

## Earlier Android checks

12 December 2026 · ARM64 · Android 17 · [Current risks and next checks](../ROADMAP.md)

The sections below describe preview builds. Later builds changed some of the tested screens. Appearance now offers three palettes, and Coral has been retired.

## Appearance and Solstice · 13 December 2026

On Android 17 ARM64, the emulator displayed all seven choices in light and dark on the Appearance and signed-out globe screens. The previous device palette setting survived an update. Coral and dark mode persisted through a second APK replacement. In Solstice, turning motion off kept snow still. Snowfall could also be switched off independently. The final pass restored the original device palette and dark mode. No physical phone was used.

Debug and minified release APKs, the release bundle, formatting, 214 Android unit tests and release-critical lint passed. Palette tests cover the original toggle, unknown settings, pre-Android 12 fallback and text contrast in both modes. Full release lint still reported 19 issues with warnings treated as errors. The local bundle passed structural validation and requested 16 KB page alignment, but the cached preview native engine only supports ARM64. Rebuild the native archive for each shipping architecture and test the delivered splits before distribution.

## Globe logo and device colors · 13 December 2026

On the Android 17 ARM64 emulator, the signed-out header and the Appearance preview followed the device palette in both app themes. Turning **Use device colors** off restored the Alpine colors. Turning it back on restored the device palette. The app drawer showed the regular adaptive icon. A separate install connected to four test peers, where Home, the status chip and its expanded notification showed the updated icon. The signed-in Home screenshots use this isolated network.

Both builds, formatting, release-critical lint, APK verification and 211 unit tests passed. Launcher-specific themed icon rendering and Android 8–11 fallback behavior still need device checks. The palette studies use the 2025 Material Color Utilities Expressive scheme at standard contrast. They are illustrative samples.

## Home search, sorting and status bar chip · 13 December 2026

Android 17 ARM64 emulator with a separate test application ID, a local test control server and live tsnet peers. The server supplied explicit presence changes for the mixed list. No personal account or physical phone was used.

- Both alphabetical directions, online-first ordering and the online-only filter were checked on Home. With 12 devices and four marked offline, the filter left eight. Searching for an offline device and choosing **Include offline devices** retained the query and showed its address.
- With Gboard open the field stayed at the same height as four results narrowed to one and then zero. Back hid the keyboard and a second Back closed search. IP and Smart DNS queries, clearing, scrolling and returning from device details were checked.
- The opt-in **VPN ON** chip appeared beside the launcher clock. Tapping it exposed the connection status and both actions. **Turn off chip** kept one Android VPN network and the same timer start. **Disconnect** removed the network and chip. Reconnecting started a new timer.
- Logout originally left a promoted foreground notification after the tunnel closed. Two retests after the fix ended with zero VPN networks, no Waymesh foreground service and no connected notification.
- 211 host tests passed, along with formatting, release lint, APK signing verification and alignment checks. Both build variants compiled. The normal preview installed as an update with its baseline profile and launched signed out. Android 16, other manufacturers' Live Update behavior and physical-device performance still need checks.

## Guided setup and connection status · 13 December 2026

Android 17 ARM64 emulator, light and dark themes. Fresh installs used a separate test application ID to preserve the installed preview. The standard preview APK was also installed as an update and checked for guided setup, login, cancellation and clean startup. The profile install reported `speed-profile` and `install-dm`.

- The real Tailscale page opened in a Custom Tab with provider buttons and a passkey option. No identity-provider credentials were submitted. Closing the tab stopped the temporary foreground service, and retrying opened the page again. VPN consent denial, relaunch, skipping setup and returning via **Guided setup** were checked.
- The alternate sign-in path used an isolated control server with a browser confirmation and device approval. There were zero Android VPN networks before approval, one after approval, and zero after disconnect. A test peer returned ten direct ping replies. Incorrect server schemes were rejected. After abandoning a custom login, choosing Tailscale returned to the public provider.
- The connection timer was off on a clean install. Refusing notifications allowed setup to finish. Granting permission later, turning the timer off and back on, disconnecting from the notification, relaunching and reconnecting were checked. The same session retained its start time. A new session got a fresh time. After Home settled, the app frame count stayed at 1,383 across a 12-second sample with the timer enabled.
- Both Android builds, formatting, release lint, 204 unit tests and selected Go integration helper tests passed. The full automated VM suite was not run. Verify external identity-provider redirects, managed devices, high-refresh pacing and power use on physical hardware.

## Smart DNS · 13 December 2026

On Android 17 ARM64, strict NextDNS stayed configured throughout the test. A separate Android app resolved four public names and received HTTP 200 over HTTPS from example.org and test.nextdns.io before connecting, while connected, after manual disconnect, after reconnect and after logout. NextDNS reported `ok` and `DOT` each time. The test used Wi-Fi, no exit node and both positions of the Tailscale DNS switch. The VPN advertised zero DNS servers. The underlying Wi-Fi network retained active strict DNS.

In Waymesh, a short name and a full name matched the same isolated test peer. Uppercase, a final dot and a port worked. An unrelated suffix returned no results. Opening the match and pinging produced ten direct replies. Disconnecting removed the lookup action.

These checks cover in-app lookup and public DNS transport. Per-profile filtering, physical device network changes and exit-node routing need separate checks. Formatting, release lint, both builds and 198 host tests passed.

## Connection controls preview · 13 December 2026

The [feature checklist](feature-priorities.md#preview-checks) describes the remaining cases. The Android 17 ARM64 emulator used isolated control servers, live tsnet peers and a separate Android test app for DNS and HTTPS. No personal account was used. The final build passed 194 host tests, formatting and release lint.

- The launcher widget connected, disconnected, showed a pause and resumed early. A 15-minute pause survived an APK update. Android still had the job queued a minute after the deadline. Running the eligible job with JobScheduler's satisfied-constraints option reconnected in the background. This checks execution, not punctual delivery. Canceling an hour-long pause removed the job.
- A manual stop held across network changes. Resuming rules skipped a matching Wi-Fi network and connected on cellular. Direct, exit and local profiles changed exit, DNS and app exclusions. Check egress on a real exit node before relying on routing.
- An offline check recovered after connectivity returned. A device bookmark opened a local dashboard. Ten direct ping replies appeared in activity. Clearing history and disabling logging removed the entries.
- A read-only test receiver returned HTTP 500. The updated share sheet offered a single-file retry, which delivered one copy with the expected SHA-256. A host test covers same-name files and double taps.
- An admin test profile opened the console sign-in page in a Custom Tab. Back returned to Settings. Authenticated account management was not exercised.
- With a named NextDNS provider, no exit and Tailscale DNS off, the emulator passed before and after the patch. Enabling MagicDNS reproduced six failed lookups. After the patch both preference states passed, with NextDNS reporting DNS-over-TLS and two HTTPS responses returning 200. Switching Private DNS to Automatic restored the VPN DNS servers. The physical phone's original failure remains unconfirmed.

Repeat on physical hardware with a real carrier handoff, sleep and battery restrictions, reboot, an hour-long unattended pause, restricted Wi-Fi name access, Places crossings, managed VPNs and an actual exit node. Battery counters are not power measurements. All physical-device figures below predate these changes.

## Navigation follow-up

Both pages stay full size and in place during the [in-app crossfade shown in the Android Compose guide](https://developer.android.com/develop/ui/compose/system/predictive-back-setup). Only the device icon travels between Home and the detail header. The two icons match by stable device ID. With no matching row, the page fades without moving the icon. Waymesh uses a 180 ms page fade and a 220 ms icon transition. Navigation Compose handles gesture progress and cancellation. Waymesh skips transitions when motion is disabled.

The slowest Settings return in the saved traces spent 22 ms between `PerformTraversalsStart` and `DrawStart`. The updated build prepares the two device filters and pinned IDs on a worker thread. Settings loads panels as they come into view. Device details uses a single scrolling column for the usual three or fewer addresses on phones. TV and longer address lists keep lazy scrolling.

**Hardware verification pending.** All phone measurements below predate these changes. Repeat the signed-in route, including fast swipes from both edges, a cancelled gesture, Back during entry, and returning to a filtered device list. Check that the icon lands on the correct row without horizontal page movement. Remove the target from the visible list and check the fade fallback. Check for a single pop, preserved scroll position and a responsive next tap. Compare frame timing with identical install profiles.

## Signed-in motion on Pixel 7 Pro

The phone ran Waymesh on Android 17 at 120 Hz with motion enabled, system scales at 1× and Battery Saver off. A temporary local account connected to 12 live `tsnet` peers through a test control server. Both Waymesh builds used [profiled release installs](building.md#profiled-release-installs). Android reported `speed-profile` for both. The earlier build was the previous Waymesh preview.

**Returning home.** Restoring the selected device used to replay several seconds of globe animation. Now only a new interaction or connection starts that motion. From the Back action through about five seconds afterward, Android counted 3,536 frames before and 290 after across six returns. This is 92% less rendering in those windows. The figure describes work avoided and cannot predict battery life.

| Return to Home, twice each | Frames before | Frames after |
|---|---:|---:|
| Settings toolbar | 1,165 | 83 |
| Device details edge gesture | 1,203 | 122 |
| Search toolbar with keyboard open | 1,168 | 85 |

**Frame pacing.** After warming the app, repeat this sequence twice. Open Settings and return, open a device row and swipe Back from the left, open and close Search, fling the device list down and up, rotate the globe and double-tap to reset. [Reset and capture counters](building.md#check-animation-pacing) for each action. The 20 short captures below exclude the additional waits used to count settled frames above.

| Signed-in route | Earlier | Updated |
|---|---:|---:|
| Android janky frames | 27 / 1,658 (1.63%) | 20 / 1,362 (1.47%) |
| Median time between presentations | 8.33 ms | 8.33 ms |
| Presentation gap p95 / p99 | 8.37 / 16.68 ms | 8.36 / 16.65 ms |
| App Vsync gap p95 / p99 | 8.38 / 24.96 ms | 8.38 / 25.00 ms |
| Vsync to SyncQueued over one frame interval | 28 / 1,631 | 26 / 1,331 |
| Worst Vsync to SyncQueued | 33.90 ms | 35.70 ms |

Most frames kept pace, with occasional hitches in the first layout of a screen. The slowest updated frame occurred while returning from Settings. The small change in jank rate and similar p99 timings do not establish a sustained improvement in frame rate. The [parser](../scripts/frame-pacing.py) found 1,492 usable adjacent presentation pairs before and 1,189 after. Flagged or incomplete timestamps can hide slow intervals.

The longest presentation gaps were 166.74 ms before and 225.04 ms after. All app gaps above 80 ms occurred at the end of opening Search or between the first two samples while closing it. The field can redraw while waiting for input. These captures cannot distinguish idle time from input delay. Excluding both Search actions in both runs, the longest observed presentation gap fell from 41.63 to 25.00 ms.

**Interaction checks.** Selected a globe label and reopened it to view details. A direct ping received ten replies. Right-edge Back from a filtered result preserved the query and result, with zero Android jank flags across 104 frames. Returning from a different device row drew 58 frames and stayed at 58 over the next 4.7 seconds.

**Connected idle.** Both [35-second samples](building.md#check-idle-work) recorded zero extra frames. Process CPU time advanced by 0.43 seconds before and 0.21 seconds after. Final PSS was 194,320 and 195,582 KiB respectively. Longer unplugged measurements are needed to compare energy use. The temporary account was signed out, both USB port forwards were removed and the local server was stopped. Android showed no connected VPN.

## 120 Hz animation pass

The Pixel 7 Pro ran the minified ARM64 build signed with a local development key. Android initially reported that animators were disabled. With permission, all three system scales were set to 1× and left there. App motion was on, Battery Saver was off and the phone stayed signed out.

Each configuration ran the same 12 transitions twice. From the sign-in screen, open Settings and visit DNS, Places, Appearance, Permissions and Network health, returning to Settings each time. Finally return to sign-in. The [frame capture procedure](building.md#check-animation-pacing) used separate counters for each tap. The next tap could happen while a decorative wave was still moving.

| Install | Android janky frames | App Vsync p95 | App Vsync p99 | Longest app gap | Worst Vsync to SyncQueued |
|---|---:|---:|---:|---:|---:|
| Motion control | 26 / 1,863 | 8.35 ms | 33.33 ms | 83.33 ms | 79.54 ms |
| Intermediate APK | 31 / 1,877 | 8.35 ms | 25.00 ms | 58.35 ms | 63.99 ms |
| Intermediate APK with install profile | 20 / 1,931 | 8.36 ms | 16.71 ms | 41.72 ms | 28.91 ms |
| Final APK | 29 / 1,940 | 8.35 ms | 25.00 ms | 58.35 ms | 59.05 ms |
| Final APK with install profile | 18 / 1,861 | 8.35 ms | 16.68 ms | 49.99 ms | 30.97 ms |

The control already had globe optimizations and a temporary animation override for timing. Android rejected reinstalling the older APK over it. The override was removed for all subsequent builds. The intermediate APK had library profiles. The final APK added [app-specific profile rules](../android/src/main/baseline-prof.txt) and further layout changes. The final two rows use identical APK bytes. Android reported `verify` after the regular install and `speed-profile` after [installing with dex metadata](building.md#profiled-release-installs). The largest difference was between install methods. These short sequential runs cannot isolate the effect of the additional rules.

The median app interval was 8.33 ms throughout. App gaps measure consecutive unflagged Vsync timestamps. RenderThread can draw between app frames. Android's jank counter uses its own deadlines. Across 1,617 valid adjacent presentation timestamps on the final profiled install, the median gap was 8.33 ms, p95 was 8.37 ms and the longest was 25.00 ms. The [parser](../scripts/frame-pacing.py) skips flagged, incomplete and stale rows for presentation gaps, so some slow intervals may be absent. Occasional stalls remain, especially when first showing a page.

On the profiled build, checked globe fling and double-tap reset, rapid double-tap on Settings, Back from both edges, and switching to Light and back to System. The fling showed 85 frames with zero Android jank flags, though the first five gaps were about 16.7 ms. The first light theme reveal had three flagged frames. Back from a settled Places screen had a 41.64 ms app gap. After returning to sign-in, a 45-second idle check found zero additional frames, 0.13 seconds of process CPU time and 169,773 KiB final PSS. Sustained battery drain and other display modes still need measurements on hardware.

## Reliability and interaction pass

The Pixel 7 Pro stayed signed out. A separate Android 17 emulator used four local test peers and a temporary approval server. These checks cover the release candidates from this pass. The last rebuild shared DNS state between screens and made the whole switch row tappable.

- **Navigation.** On the Pixel, double-tapping Settings opened a single destination. Both edge gestures returned to the expected screen. Opened DNS, app exclusions, subnet routes, Tailnet Lock, Taildrop, Places, Appearance, Permissions and Network health. Checked the fields in the connection summary and cancelled before writing to the clipboard.
- **Connection.** The emulator had zero Android VPN networks while waiting for device approval and one after approval. Applied and restored a Calendar exclusion. Both writes refreshed the tunnel without an intervening backend stop or service rebind. Cancelled a discard prompt and checked the selected-apps filter. Returning from the exit-node picker restored Settings.
- **Daily use.** Switched light and dark themes and restored the original theme. Searched for a peer and opened details. Stopped a direct ping at five replies, waited, then restarted and received ten. Dismissing the bottom sheet and going Back preserved the search. On the final build, selected a globe label, tapped it again to open the corresponding details and returned. Accounts opened from home and returned there.
- **Rapid input.** On the final build, tapped the DNS label and immediately used edge Back. The overview and reopened details both showed DNS off. Restored DNS with the switch and checked the overview again. Disconnect removed the VPN. A double tap on Connect restored one VPN and four peers.
- **Automated regression coverage.** Includes late profile reads, duplicate account actions, failed switches, cancellation of pending writes, slow ping replies, stale peer patches, health warning cleanup, overlapping place actions and repeated Taildrop deliveries. The revised notification tap path and real multi-account switching still need end-to-end testing.

## Login and connectivity

**Pixel 7 Pro, release build.** After **Get Started → Connect**, Android showed the VPN consent prompt. Approving it opened `login.tailscale.com` in the browser with the Tailscale device sign-in page and provider buttons. Reopening Waymesh showed the sign-in screen without opening a new tab automatically. Tapping **Log in** opened the same host again. No personal account was authenticated. On the updated build, **Log in** again opened the Tailscale sign-in page with four provider buttons. Testing stopped before the identity provider callback.

The original failure involved a browser request arriving while the Android activity could not present it. The app now retains the pending request until resume and consumes it once. The sign-in action blocks duplicate requests and offers a retry after failure or timeout. When reproducing, also send the app to Home immediately after tapping **Log in**, wait for the link and return. Confirm that the browser opens once and stays closed after cancellation.

**Isolated network, Android emulator.** The app used a temporary control server and four local `tsnet` peers. Verified connection, pinning, full-hostname search, theme switching, exit-node picker, direct ping with ten replies and DNS preference changes. App exclusions persisted, and editing while disconnected did not reconnect the VPN. Manual reconnection restored the four peers. No public account, personal location or production network appears in the demo assets.

**Approval regression.** With device approval required by the local test server, the previous build registered an Android VPN while the backend was in `NeedsMachineAuth`. The updated build showed the approval screen with zero active VPN networks. Chrome could load the admin sign-in page while approval was pending. The server used a custom URL, so this check opened the public admin page separately. After test approval the backend reached `Running` and Android registered one VPN. Disconnecting removed it.

**DNS diagnostics.** A reported failure showed a DNS filter rejecting both address families for `controlplane.tailscale.com`. Tests exercise missing and unusable results, successful responses, custom servers, retry and timeout. The app does not change resolver settings. A DNS failure alone cannot identify a filter or its provider.

## Places

- Verified the precise-location prompt, background permission link and disabled-location state. Saving with **Use current location** requests one location fix. Picking an address uses the selected coordinates instead. The rule is persisted only after geofence registration succeeds.
- On the emulator, Google Play services returned status 1000. On the Pixel, two attempts with a 1 km radius failed to obtain a usable fix. Neither saved a place. Restored the device-wide switch to off and verified coarse, fine and background permission grants were all false. Google Location Accuracy was left unchanged.
- The follow-up build separates a missing fix from a low-accuracy fix, allows up to 35 seconds on an explicit save, scrolls errors into view and exposes a permission-management link. These changes compiled and passed unit checks. No further live location request was made.
- On the emulator, searching for Brandenburg Gate Berlin returned Pariser Platz. Selecting it opened the rule editor with coordinates. The release build matched a full street address on the emulator and the Pixel 7 Pro. The Pixel had no location grant. These searches used public landmarks and did not store a rule. Unit tests cover duplicate suggestions, invalid coordinates, cancellation, provider failure and timeout.
- The rule test covers disabled and duplicate boundary events. Successful registration, real arrivals, departures and reboot recovery still need a field test. [Android can delay geofence events](https://developer.android.com/develop/sensors-and-location/location/geofencing). Do not rely on Places for continuous protection.

## Globe gestures

On the signed-out Pixel 7 Pro, a horizontal drag and a diagonal drag each changed the rendered globe. A vertical swipe left its orientation unchanged. Comparing the pixels in the globe region confirmed that opening Settings and returning preserved the rotated view, and double-tapping the surface restored the original view. The [signed-in measurements](#signed-in-motion-on-pixel-7-pro) include rotation and reset with the device labels visible.

## Performance

The earlier ARM64 build was minified and signed with a local development key. With the phone signed out, opened **Settings → Appearance**, returned, opened **Places**, then returned to the connection screen. After warming those screens and resetting the app frame counters, Android reported 212 frames with six janky frames (2.83%). Median frame time was 5 ms, p90 was 10 ms and p95 was 21 ms. The frame count stayed at 212 for the next 100 seconds.

Process proportional set size (PSS) was 179.7 MiB immediately after navigation and 170.1 MiB at the final idle sample, including 95.9 MiB attributed to graphics. A short signed-out trace cannot establish a leak, rule one out or measure VPN battery use. A prior emulator build showed significant animation jank. Emulator timing is unsuitable as a phone baseline.

The updated UI loads a latitude mask off the main thread and rotates globe samples in eight reusable drawing batches. Connection pulses follow curved paths. Edge gestures preview the previous screen without replaying its entrance choreography. Decorative motion stops after a short interval, honors system motion settings and pauses during Battery Saver. Peer discovery responds to events. No periodic location poll runs in Waymesh.

**Updated build.** Reviewed the emulator recording through the press and release of the upper-right device label in dark mode. The press effect stayed within the pill. Verified Back from both edges on the emulator and a left-edge gesture from Places on the Pixel 7 Pro. On the Pixel, a signed-out Settings, Appearance and Places run counted only 20 frames, seven flagged as janky. A fresh launch recorded only four frames. The app motion toggle was on and Battery Saver was off. The system animation scale could not be confirmed, so these short samples do not establish animated frame pacing. No system settings were changed for this check.

### Earlier release measurements with unconfirmed system motion

The signed-out Pixel route was **Settings → DNS → Places → Appearance → Permissions → Network health**, returning to Settings between screens and ending on the sign-in screen. Each run started with fresh Android frame counters and ended after the screen settled. The original comparison build was Waymesh before this pass. There was no matching warm run for that build.

| Pixel 7 Pro run | Frames | Janky | Median | p90 | p95 |
|---|---:|---:|---:|---:|---:|
| Before this pass | 74 | 13 | 7 ms | 42 ms | 46 ms |
| Final APK, first run | 41 | 13 | 13 ms | 53 ms | 57 ms |
| Final APK, repeat | 41 | 12 | 11 ms | 32 ms | 34 ms |

All five screens opened and returned successfully. The final build rendered fewer frames, but first-run latency rose. Individual transitions still need profiling. The small samples and unconfirmed system animation scale cannot establish a smoothness improvement. Intermediate release candidates also varied, with 73–78 frames and 11–15 janky frames across the same route.

On the signed-out Pixel the [60-second idle check](building.md#check-idle-work) reported zero additional frames, 0.22 seconds of process CPU time and 149,302 KiB of final PSS (about 146 MiB). The earlier build also stopped rendering when idle. Its 150,204 KiB idle reading was close enough that this comparison cannot establish a memory saving.

On the connected emulator, the frame count stayed at 1,131 during 30 seconds of idle time with four local peers. Android `top` showed the process CPU counter advancing from 39.30 to 39.32 seconds. PSS at the end was about 90 MiB. During interaction Android flagged 810 of those 1,131 frames as janky. Rendering performance on this emulator was poor.

### Work skipped in this pass

- The Android observer requests per-field peer changes. For one synthetic online-status change, serializing the pinned engine's `ipn.Notify` with Go's `encoding/json` produced 345 bytes with `PeersChanged` and 179 bytes with `PeerChangedPatch`. The test node used ID 1, stable ID `test-1`, name `studio-mac.waymesh.test.`, one IPv4 prefix and online status. The patch contained the ID and online status. This measures the local Go-to-Android boundary. It says nothing about network data charges or battery life.
- Ping uses the route in each reply, removing up to ten separate peer-status requests per run. Slow replies cannot pile up. Leaving the sheet or stopping the run cancels future requests. Signal-only capability updates and unchanged policy refreshes no longer repeat the routing or policy work. The DNS overview and details share one observer.

**Next measurement.** Compare identical signed-in workloads against upstream on the same handset, OS, network and brightness. Repeat screen-off idle, peer-list scrolling, direct and relayed transfers, Wi-Fi to cellular changes and an overnight run. Record energy, wakeups, delivery latency, PSS and frame timing. Repeat with Places off and on. No comparative battery claim has been verified.

## Build and regression checks

- Passed debug and release assembly, 191 Android unit tests, Kotlin formatting, release-critical lint, Go host tests, license headers and APK signature and alignment checks.
- Go's race detector passed the host tests for tunnel policy, multiple tunnel descriptors and file streams. This check covers the exercised paths only. Android lifecycle and native bridge timing require separate device tests.
- Full `lintDebug` still fails under warnings as errors. Findings dropped from 82 to 21. Thirteen concern dependency and build-tool updates. The remaining eight cover Quick Settings compatibility, manifest attributes, service and receiver declarations, and resource qualifiers. No lint baseline was added.
- Full Docker device suites, provider sign-in, fleet-managed devices, television, real multi-gigabyte transfers and long-running power tests remain unverified. A Go fixture covers large-file metadata.
