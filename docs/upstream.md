# Bringing over official Tailscale updates

Waymesh takes two things from Tailscale. They move separately, so update them in separate pull requests.

| | Engine | Android app |
| --- | --- | --- |
| Source | [tailscale/tailscale](https://github.com/tailscale/tailscale) stable releases | [tailscale/tailscale-android](https://github.com/tailscale/tailscale-android) main branch |
| Brings | Networking, DNS, security fixes | Interface, Android service and test changes |
| How | Move the pinned version | Port or skip each commit |

Run `make upstream` to see what is new in both. A [daily check](../.github/workflows/upstream.yml) keeps the same list in an open issue labeled `upstream`, comments when something new arrives and closes the issue when nothing is left.

## Update the engine

```sh
make update-oss                  # latest stable release
make update-oss ENGINE=v1.106.7  # a specific one
```

The latest release is the newest one on Tailscale's [releases page](https://github.com/tailscale/tailscale/releases). A version tag can appear days earlier, and some tags are test candidates that are never released. You can still name one with `ENGINE`, but the command says that it is unreleased.

This changes `go.mod`, `go.sum`, `go.toolchain.rev` and `go.toolchain.sha256`, and checks that the Go toolchain is the one the release names. Review the diff, run `make version` and look for `VERSION_TRACK="stable"`. Then run the [local build](building.md#local-build), because an engine release can change APIs that `libtailscale` uses.

## Port app changes

Waymesh has its own interface, so most official commits touch code that looks different here. Handle them one at a time instead of merging the branch. `make upstream` lists each commit with the files that would conflict and the number of places in each.

Read the commit and check whether Waymesh has the same problem. Then do one of the following.

```sh
python3 scripts/upstream.py port 8219dc7ab4
python3 scripts/upstream.py skip 8219dc7ab4 "Why Waymesh does not need it."
```

`port` cherry-picks the commit with its author and origin. If it stops on a conflict, the middle section of each conflict shows the official code before the change, so apply only the difference between the middle and the last section. Then `git add` the files and run `git cherry-pick --continue`. Keep the `cherry picked from commit` line in the message. The list uses it to tell that the commit was ported, so don't squash it away.

`skip` adds the commit and your reason to the list below. Commit that change with the related work. Commits that only move the official app's engine pin are left out automatically, because that app follows development versions.

## Skipped commits

- `738389a9e1` android: key peer details view model on nodeId (#992). Waymesh opens every device in its own navigation entry, so a view model never outlives one device.
- `c9db6520e1` android: cache EncryptedSharedPreferences instead of rebuilding (#993). `App.kt` already keeps one preferences instance.
- `8219dc7ab4` android: fix Taildrop sending the previously shared file (#997). `ShareRequestViewModel` clears the previous files before it loads new ones, so equal names and sizes still replace them.
- `e2465cc6d2` android: fix back button animation to match nav button (#1001). Waymesh already uses its own transitions for the Back gesture.
- `dd04bf3f17` android: nested graphs for settings and exit-nodes (#994). It splits the navigation setup into separate files without changing behavior, and Waymesh has its own pages and transitions there.
