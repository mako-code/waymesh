# Waymesh feature priorities

13 December 2026 · Written for the development preview before 1.0.0 · [Current release work](../ROADMAP.md)

Estimates cover one Android developer implementing a first version, unit tests and focused phone checks. Allow extra time for multi-day battery measurements, device-specific failures and any changes to the underlying network engine. Ranking weighs everyday usefulness, recovery from lost connectivity, implementation risk and ongoing battery cost.

| Rank | Feature | User benefit | Effort |
|---:|---|---|---:|
| 1 | Guided connection recovery | Identify a DNS lookup failure, pending approval or unavailable exit node and offer the relevant fix. | 4–6 days |
| 2 | Device bookmarks | Open a saved NAS dashboard or home server from its device details. | 2–4 days |
| 3 | Timed VPN pause | Pause for 15 minutes or an hour and see when Waymesh will try to reconnect. | 3–5 days |
| 4 | Favorite exit nodes | Switch between frequently used routes from Home and see which one is active. | 2–3 days |
| 5 | Network rules | Connect on cellular or unfamiliar Wi-Fi and see which rule triggered the change. | 7–12 days |
| 6 | Home screen widget | See connection status and toggle the VPN without opening Waymesh. | 3–5 days |
| 7 | Connection history | Find out when the VPN disconnected or a Places rule ran, using a short local history. | 3–5 days |
| 8 | Routing profiles | Switch exit node, DNS and app selections together after review. | 8–14 days |
| 9 | Taildrop retries | Retry individual failed files without resending the ones that arrived. | 5–8 days |
| 10 | Battery diagnostics | See connection counts, ping paths and app traffic when investigating battery drain. | 5–9 days |

## Preview checks

The ten items above have first implementations. Estimates describe the original scope. Hardware validation is pending for this build.

- **Recovery and bookmarks.** In Network health, try offline, filtered sign-in DNS, approval and an offline exit node. Check that the advice changes after recovery. On a device page, add and open a dashboard URL, switch accounts and confirm isolation. Bookmarks are saved in private app storage. Never put secrets into URLs.
- **Pause, widget and rules.** Check both pause intervals, early manual reconnect, cancellation, reboot, a changed account, always-on and restricted background starts. Check widget status after each change. Test both transports with and without Wi-Fi name access. Changing a rule should leave the current connection alone. Network rules run only while the process observes network changes. They cannot guarantee continuous protection.
- **Routing.** On an unmanaged phone, favorite a live exit, switch from Home and verify the actual route. Save two profiles with different DNS and app choices. Test offline exits, removed apps, failed writes and account changes. App selection is global. Changes spanning the backend and Android storage are separate writes. Confirm recovery after interruption. A saved preference alone does not establish tunnel reachability.
- **Taildrop.** Fail one file in a batch, retry that file and confirm the successful file arrives only once. Revoke the original URI grant and choose the original file again. Retry state is confined to the current share. Reselection checks the file name and declared size when known.
- **History and battery.** Check history rollover, clearing and the absence of addresses and device names. Counters distinguish observed connections and ping paths since process start from Android app traffic since boot. Check battery use in a separate unplugged test. No continuous ping loop or widget refresh timer is required.

## Original sequencing

Start with recovery and bookmarks. Reuse the current login and health signals, show one next action, and offer a retry that checks the result. Distinguish a failed DNS lookup from proof of filtering. Bookmarks should be user-entered links scoped to one account and device. Avoid probing peers or storing credentials.

Next, add timed pause and favorite exits. A pause must survive process restarts, respect managed and always-on restrictions and never restore the wrong account. Show an overdue retry if Android delays it. Confirm the selected route before showing it as active.

## Scope and dependencies

- **Network rules.** Extend Places with network change events and a manual override. Start with connection actions. A Wi-Fi name alone should never authorize disconnection. Show when the rule cannot run. See the [Android Wi-Fi automation request](https://github.com/tailscale/tailscale/issues/18730).
- **Widget and history.** Reuse existing connection actions. Refresh on state changes. Keep history optional, bounded and local. Omit addresses, coordinates and hostnames.
- **Profiles.** Preview the changes, apply one profile at a time and restore the previous settings if a write fails. The [per-exit app request](https://github.com/tailscale/tailscale/issues/19901) also asks for simultaneous routing through several exits. That would need separate engine work and is outside this estimate.
- **Taildrop.** Start with outgoing files still available to the app. Ask for the file again if access expired. Byte-level resume is outside this estimate.
- **Battery diagnostics.** Reuse events and existing counters. Avoid background polling. Report activity without estimating battery percentages. Measure actual energy independently before and after each release.
