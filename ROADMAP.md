# Waymesh roadmap

## Shipped in 1.1

- Updates from GitHub inside the app, with checksum verification and Android's confirmation.
- Accounts can be added by server or auth key without replacing the current one, and removed without switching to them.
- An offline screen that explains the wait, less idle work, and fixes across sharing, exit nodes and VPN hand-offs.
- Engine 1.106.7 in version 1.1.1. Ordinary engine releases no longer appear as warnings, and security fixes still do.
- A fix for false offline warnings with Private DNS, notifications for received files, last seen times and SSH, file share and remote desktop links in version 1.1.2.
- NextDNS for one phone, without changing DNS for the whole tailnet, in version 1.1.3.

## Shipped in the 1.0 series

- [GitHub releases](https://github.com/mako-code/waymesh/releases) with a signed universal APK, checksums and manual updates.
- Guided sign-in, approval handling, local device search, Smart DNS lookup and network health.
- Scheduled reconnects, network automation, routing profiles, a home screen widget and optional live status. Places remains experimental.
- Alpine by default, optional device colors and Solstice. Version 1.0.1 also refined settings and device lists.

See the [feature checklist](docs/feature-priorities.md), [verification notes](docs/verification.md) and [initial review](docs/history/android-review.md) for scope and evidence.

## Next up

1. **Connection reliability.** Exercise expired sessions, sign-in return, approval, revoked VPN permissions and account switches. Verify routing and DNS across sleep, Wi-Fi and cellular changes.
2. **Power and motion.** Compare release builds with upstream on the same phone under matched workloads. Track idle current, frame times, memory and direct versus relayed transfers.
3. **Automation safety.** Test Places crossings on hardware, including overlap, reboot, delayed events and permission loss. Verify that manual disconnects remain respected.
4. **Accessibility and recovery.** Check TalkBack, large text, RTL and tablets. Exercise interrupted transfers, revoked folder access and files larger than 4 GiB.

## Later

Validate TV navigation and QR login before advertising TV support.

[Pick a starter issue](https://github.com/mako-code/waymesh/labels/good%20first%20issue) · [Contributing](CONTRIBUTING.md)
