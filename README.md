<picture>
  <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/waymesh.png">
  <img src="docs/images/network.svg" width="100%" alt="Waymesh. Your devices, one network.">
</picture>

# Waymesh for Android

Find your home server, ping your laptop or switch to a travel route from your phone. Waymesh is an independent Android client for your existing [Tailscale](https://tailscale.com/) network.

[![Download Waymesh 1.1.3 APK](https://img.shields.io/badge/Download_APK-1.1.3-00694F?style=for-the-badge)](https://github.com/mako-code/waymesh/releases/download/v1.1.3/Waymesh-1.1.3.apk)
[![Android 8 or later](https://img.shields.io/badge/Android-8%2B-073F37?style=for-the-badge)](#install-and-update)
[![License BSD 3 Clause](https://img.shields.io/badge/License-BSD--3--Clause-073F37?style=for-the-badge)](LICENSE)
[![GitHub release downloads](https://img.shields.io/github/downloads/mako-code/waymesh/total?label=Downloads&style=for-the-badge&color=073F37)](https://github.com/mako-code/waymesh/releases)

[Watch the 32-second tour](https://github.com/mako-code/waymesh/releases/download/v1.1.3/Waymesh-tour.mp4) · [Release notes and checksums](https://github.com/mako-code/waymesh/releases/latest) · [Help](docs/faq.md) · [Privacy](android/src/main/res/raw/waymesh_privacy.txt) · [Security](SECURITY.md)

<p align="center">
  <img src="metadata/en-US/images/phoneScreenshots/1.png" width="31%" alt="Light home screen with device labels on a dotted globe">
  <img src="metadata/en-US/images/phoneScreenshots/2.png" width="31%" alt="Dark mode with a pinned home server highlighted">
  <img src="metadata/en-US/images/phoneScreenshots/4.png" width="31%" alt="Ten direct ping replies plotted over time">
</p>

## Why Waymesh?

Waymesh uses the Tailscale network engine and works with your existing tailnet. The [official Android client](https://tailscale.com/docs/install/android) is maintained by Tailscale. Waymesh has its own interface, support channel and signed GitHub releases.

| What you want to do | How it works in Waymesh |
| --- | --- |
| Get connected | Open sign-in in a browser tab, retry a failed handoff and keep the VPN off while waiting for device approval. |
| Find a machine | Rotate the globe, tap a label or search by name, owner or IP without leaving Home. Pin favorites and save web, SSH or file-share shortcuts. |
| Switch between home and travel | Apply a saved combination of exit node, network DNS preference and split tunneling rules. |
| Take a break | Pause for 15 minutes or an hour on Android 10 and later. A manual disconnect suspends automatic connections until you opt back in. |
| Check a connection | View ping times and direct or relayed replies. Open Network health for a suggested next step. |
| Keep an eye on the VPN | Add a home screen widget or request an optional status bar chip on Android 16 and later. |

Globe positions are illustrative. They do not reveal where your devices are.

## Install and update

1. Download **Waymesh-1.1.3.apk** from [GitHub Releases](https://github.com/mako-code/waymesh/releases/latest). One APK covers ARM64, ARMv7, x86 and x86-64 on Android 8 or newer.
2. Compare the APK’s SHA-256 digest with the release’s **SHA256SUMS**. See [Verify the signer](SECURITY.md#verify-the-signer) for the production certificate.
3. Open the APK and follow Android’s installer prompts. If you grant your browser or file manager permission to install apps, you can revoke it afterward.
4. Choose **Get Started → Allow VPN access → Sign in with Tailscale**. Finish in the browser and return to Waymesh. For a different server or an auth key choose **Other sign-in options**.

**Updates.** Since 1.1.0, Waymesh asks GitHub for a new release when you open it, at most once a day. Install one from **Settings → Updates**. Waymesh checks the published checksum and Android asks you to confirm. You can turn the check off, or install a newer signed APK over the existing public copy yourself. If you do, turn off your exit node first ([why](docs/faq.md#what-if-android-refuses-the-update)). Your data stays. If the VPN was on, it reconnects automatically when updating from 1.1.0 or later. When updating from 1.0.x, open Waymesh once to reconnect. Waymesh Dev installs separately. [Older debug builds](docs/faq.md#what-if-android-refuses-the-update) may still share the release package name.

The app ID is `app.waymesh.android`. You can keep the official client installed. Android allows one active VPN per profile, so connecting may replace your current VPN. If sign-in stalls or the network requires approval, see [sign-in help](docs/faq.md#sign-in-never-opens).

## Make it yours

Waymesh starts in **Alpine**. Open **Settings → Appearance** to change the palette, choose light or dark mode, or follow the system. **Solstice** adds cranberry, pine and gold with optional snowfall. **Device colors** follows your Android palette on Android 12 and newer.

<p align="center">
  <img src="docs/images/themes/Alpine-light.png" width="31%" alt="Alpine in light mode">
  <img src="docs/images/themes/Solstice-light.png" width="31%" alt="Solstice in light mode">
  <img src="docs/images/themes/Device-light.png" width="31%" alt="Android device colors in light mode">
  <br>
  <img src="docs/images/themes/Alpine-dark.png" width="31%" alt="Alpine in dark mode">
  <img src="docs/images/themes/Solstice-dark.png" width="31%" alt="Solstice in dark mode">
  <img src="docs/images/themes/Device-dark.png" width="31%" alt="Android device colors in dark mode">
</p>

## Connection controls

<a href="https://github.com/mako-code/waymesh/releases/download/v1.1.3/Waymesh-tour.mp4">
  <picture>
    <source media="(prefers-reduced-motion: reduce)" srcset="metadata/en-US/images/featureGraphic.png">
    <img src="docs/images/controls.webp" width="100%" alt="Watch the product tour. Waymesh shows VPN status, applies a travel profile, connects on cellular and pauses for 15 minutes.">
  </picture>
</a>

Open **Settings → Connection controls** to manage profiles, network rules and pauses. App selection applies across accounts. Network rules respond to changes while Waymesh runs. Android may hide a Wi-Fi name or delay a reconnect. Disconnecting manually or switching to another VPN pauses both network rules and Places.

**Private DNS.** With a named provider and an unmanaged split connection, Android continues to handle public lookups. Waymesh resolves visible devices locally by short name or full MagicDNS name. Copy the IP for other apps. This lookup stays inside Waymesh. Exit nodes and managed policies can change DNS behavior.

**NextDNS on one phone.** Add your NextDNS profile under **Settings → DNS settings** to filter this phone while Waymesh is connected, without changing DNS for your tailnet. Set Android's Private DNS to Automatic to use it.

**Places is experimental.** Choose **Settings → Places** to search for a landmark, enter coordinates or use your current location. Choose an arrival or departure action and a radius. Disconnect actions need Android 10 or later. Monitoring needs Google Play services and precise background location access. Android’s geocoder may send your search to its provider. Crossings can be delayed or missed. Keep the VPN on manually if interruptions would put traffic at risk.

**Privacy and automation.** Remote client logging starts off on unmanaged installations. Control by external apps starts off too. Enabling it allows other apps on your phone to request VPN or exit-node changes. Read the [privacy notice](android/src/main/res/raw/waymesh_privacy.txt) before enabling optional features.

## Contribute

[Find a first issue](https://github.com/mako-code/waymesh/labels/good%20first%20issue) · [Contributor guide](CONTRIBUTING.md) · [Architecture](docs/architecture.md) · [Community guidelines](CODE_OF_CONDUCT.md)

With the [prerequisites](docs/building.md#toolchain) installed, run `./scripts/setup-dev.sh` to build Waymesh Dev for ARM64. Documentation changes need no Android setup.

## Project

[Build locally](docs/building.md) · [Test results](docs/verification.md) · [Roadmap](ROADMAP.md) · [Press kit](docs/brand/README.md) · [License](LICENSE) · [Patents](PATENTS)

Waymesh builds on [tailscale/tailscale-android](https://github.com/tailscale/tailscale-android). Tailscale Inc. does not publish or support Waymesh. WireGuard is a registered trademark of Jason A. Donenfeld.
