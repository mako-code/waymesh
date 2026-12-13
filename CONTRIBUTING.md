# Contributing to Waymesh

Welcome! Read our [community guidelines](CODE_OF_CONDUCT.md). For security issues, use [private reporting](SECURITY.md).

## Your first change

1. Pick a [starter issue](https://github.com/mako-code/waymesh/labels/good%20first%20issue) or [describe a problem](https://github.com/mako-code/waymesh/issues/new/choose). Discuss larger changes before implementing them.
2. Fork Waymesh, clone your fork and run `git switch -c fix/short-description` from an up-to-date main. For docs-only changes, preview the Markdown and check links. No Android installation is needed.
3. For code, install the [prerequisites](docs/building.md#toolchain) and run `./scripts/setup-dev.sh`. This builds Waymesh Dev for ARM64. See [other targets](docs/building.md#local-build) for emulators.
4. Commit with `git commit -s`, push your branch to your fork and open a PR against [mako-code/waymesh main](https://github.com/mako-code/waymesh/compare). Include a reproduction, test results and any gaps.
5. Keep the branch current with main. The Android build, Go module tidy and license checks must pass. Resolve review threads and investigate emulator failures before requesting another review.

## Testing and review

Start with the [architecture guide](docs/architecture.md), [roadmap](ROADMAP.md) and [build guide](docs/building.md). Keep a change focused on one user-visible outcome. Isolate engine updates from Android interface changes so upstream fixes remain easy to review.

1. Reproduce the issue and record the Android version, device type and expected behavior. Use a disposable network for screenshots and logs.
2. Add a regression test where possible. Keep location, addresses, private DNS names, authentication links, keys and personal account data out of fixtures and reports.
3. Run the [local checks](docs/building.md#local-build). For UI work, check both themes, large text, accessibility labels and reduced motion. Describe any checks you could not run.
4. Sign off commits with `git commit -s` under the [Developer Certificate of Origin](https://developercertificate.org/). Preserve existing attribution and use the repository’s BSD-3-Clause headers.

For power or performance changes, include the device, build variant, workload, duration and a comparable baseline. A single memory sample or idle screen recording cannot establish battery savings.
