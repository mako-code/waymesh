# Reporting a security issue

If a bug could expose traffic, account data, keys or files, please [report it privately to Waymesh](https://github.com/mako-code/waymesh/security/advisories/new). The maintainers can discuss the issue with you before publishing a fix. Keep security reports out of public issues and pull requests.

Include your Waymesh version, Android version, expected behavior, observed impact and the shortest reproduction you can provide on a test network. Use invented device names. Omit credentials, login URLs, addresses, report IDs, location data and raw logs. If a secret has been exposed, revoke it through its provider.

For an issue in the upstream Tailscale service or engine, follow [Tailscale’s security reporting process](https://github.com/tailscale/tailscale/security/policy).

## Supported builds

Fixes target the latest stable APK on [Waymesh Releases](https://github.com/mako-code/waymesh/releases/latest). Earlier and locally modified builds may help reproduce an issue. They do not have a separate patch track. Download updates manually.

## Verify the signer

The application ID is `app.waymesh.android`. The SHA-256 fingerprint of the **production signing certificate** is

```text
83:53:3B:C9:E3:09:A7:8E:EE:50:24:5D:C2:33:E2:C4:FB:19:8D:DD:A5:52:BE:C1:02:19:7F:9B:30:50:EA:C1
```

With Android SDK Build Tools installed, run `apksigner verify --verbose --print-certs Waymesh-1.0.1.apk`. Ignore case and separators when comparing the signer certificate SHA-256. Stop if verification fails or the signer differs. Each release has its own file digest in `SHA256SUMS`. The signing key stays outside the repository and CI.
