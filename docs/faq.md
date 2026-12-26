# Waymesh help

[Install and update](../README.md#install-and-update) · [Report a bug](https://github.com/mako-code/waymesh/issues/new/choose) · [Private security reports](../SECURITY.md)

## Can I use my existing Tailscale account?

Yes. Install Waymesh alongside the official client and sign in to your existing network. Android allows one active VPN per profile. Starting Waymesh can replace another VPN. Your administrator may see a new device that needs approval. Keep the existing device registered until the new one works.

## What if Android refuses the update?

Check the [signer](../SECURITY.md#verify-the-signer) and version first. Update the public build in place with a newer official Waymesh APK. The VPN drops during the update. If it was on, Waymesh can reconnect in the background when updating from 1.1.0 or later. The 1.0.x releases didn't save whether the VPN was on. If you were connected before upgrading from 1.0.x, open Waymesh once to reconnect. A manual disconnect stays in effect. Turn off your exit node before installing an APK yourself. With one active, Android can block Waymesh from the network after the update until you restart the phone. **Settings → Updates** disconnects the VPN for you while it installs. With always-on VPN, turn the exit node off yourself. Waymesh Dev installs alongside the public app and starts with its own data. Older debug builds shared the public package name and used a different key. Switching from one of those requires a reinstall, which removes local settings, places and account state. Record any rules you need first and expect to sign in again. Avoid uninstalling a working version to resolve an unexpected signature mismatch.

## Sign-in never opens

1. Confirm a browser is installed in the same Android profile and your internet works outside Waymesh.
2. Check Network health and your DNS filter for blocked requests to the hostname shown by Waymesh. For Tailscale, check controlplane.tailscale.com and login.tailscale.com. For a different server, check its own hostname.
3. Return to Waymesh and retry. Close the browser tab after signing in if it stays open. Never share a sign-in URL.

## Why am I waiting for approval?

Your administrator needs to authorize this device. Waymesh waits before routing traffic. Follow the admin console link if you have permission, or ask your administrator. If Android blocks all traffic outside an always-on VPN, contact whoever manages that policy.

## Why does an address work when a name does not?

With a named Android Private DNS provider and a normal split connection, search in Waymesh for the short name or full MagicDNS name. This looks up visible devices locally. Copy the IP for apps that cannot resolve the name. An exit node or a managed policy can change DNS behavior.

## Why does Android say that the Private DNS server cannot be accessed?

With a named provider such as NextDNS, Android tests the provider through the VPN as well. While your phone is offline that test fails, and Android may say so. The message should go away within a few seconds of being back online. If it stays, check the provider's address in Android's Private DNS setting and report it with your Android version.

On the Android 18 beta the message stays for as long as Waymesh is connected without an exit node, even though websites still load. To avoid it with NextDNS, let Waymesh handle NextDNS instead:

1. Open **Settings → DNS settings → NextDNS on this phone** and enter your profile ID or paste your Private DNS address.
2. In Android's network settings, set **Private DNS** to **Automatic**.

This changes only this phone, not your tailnet. NextDNS filters only while Waymesh is connected, and an exit node or DNS servers set for your whole tailnet take its place.

## How do I use the home screen widget?

Touch and hold an empty spot on your home screen, choose **Widgets**, then find **Waymesh** and drag the widget into place.

Tap the name or status to open Waymesh. Tap **Connect** to start the VPN or resume a pause. If you're signed out or Android still needs VPN permission, Waymesh opens so you can finish setup. Tap **Disconnect** to stop the VPN. If your administrator requires the VPN to stay on, the button says **Open** instead.

## How do I keep the VPN off?

Disconnect using the Home switch. During a timed pause choose **Stay disconnected**. This suspends network rules and Places across accounts. Connect manually to re-enable them or use **Settings → Connection controls → Resume rules** to wait for the next event. Android can delay scheduled resumes.

## How do I control Waymesh from Tasker or another app?

Turn on **Settings → Connection controls → Allow control from other apps**. Waymesh ignores requests from other apps while it is off. Managed devices can block them. Send an intent with the package set to `app.waymesh.android`.

| Action | Target | Extras |
| --- | --- | --- |
| `app.waymesh.android.CONNECT_VPN` | Activity `com.tailscale.ipn.AutomationActivity` or broadcast receiver `com.tailscale.ipn.IPNReceiver` | None |
| `app.waymesh.android.DISCONNECT_VPN` | Activity `com.tailscale.ipn.AutomationActivity` or broadcast receiver `com.tailscale.ipn.IPNReceiver` | None |
| `app.waymesh.android.USE_EXIT_NODE` | Broadcast receiver `com.tailscale.ipn.IPNReceiver` | `exitNode` (string): the exit node's device name. Leave it out to stop using an exit node. `allowLanAccess` (boolean, default false) |

Prefer the activity for connecting, because it still works after Android has stopped Waymesh in the background. The official client uses `com.tailscale.ipn` action names, so update profiles copied from it. Waymesh Dev uses `app.waymesh.android.debug` in place of `app.waymesh.android` for both the package and the action names.

## Why did a place or Wi-Fi rule miss a change?

Places needs Google Play services, system location and precise background access. A saved place reacts to future boundary crossings. Saving a place does not immediately switch the VPN. Network rules run while Waymesh is running. Android can withhold Wi-Fi names, so a named exception may not match. Check manual hold before relying on automation. Keep the VPN on manually when continuity matters.

## Where is the VPN indicator?

Android controls notification visibility. Enable notifications and request the status bar chip in **Settings → Notifications** on Android 16 or newer. The optional timer is separate. Some devices show only a regular notification.

## What should I include in a report?

Use the [bug form](https://github.com/mako-code/waymesh/issues/new/choose) for Waymesh problems. Include the versions and steps to reproduce on a test network. Remove names, IPs, locations, keys, DNS profiles, sign-in links and support IDs from screenshots. Send security issues through [private reporting](../SECURITY.md).
