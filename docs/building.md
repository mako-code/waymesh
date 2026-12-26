# Building Waymesh

Run commands from the repository root. The Android Gradle project lives in `android/`. The Go package and Make target names retain the upstream names for compatibility.

## Toolchain

Use macOS or Linux with JDK 21, GNU Make, Git, curl, tar, zip, unzip, Python 3 and the Android SDK with Command-line Tools (latest). The [Go wrapper](../tool/go) downloads the Tailscale Go toolchain named in [go.toolchain.rev](../go.toolchain.rev) on first use and checks it against [go.toolchain.sha256](../go.toolchain.sha256). A system Go installation is not used. For an offline build, set `TOOLCHAINDIR` to an extracted copy of that same toolchain. Set `ANDROID_HOME` and `JAVA_HOME` for your installation. See [gradle.properties](../android/gradle.properties) for SDK versions.

The Makefile targets Android API 36 and compiles against 37.2 with Build Tools 36.0.0. Use the SDK Manager or review `make androidsdk` first. That target accepts SDK licenses and installs the listed packages. The repository pins NDK 27.0.11902837 for Go, native debug symbols and Gradle. Install that revision before building.

## Local build

```sh
./scripts/setup-dev.sh
```

The script checks prerequisites, downloads build dependencies, builds the native library and runs tests. It produces `tailscale-debug.apk` for ARM64 by default. It leaves devices and SDK licenses alone. For a toolchain check only, use `./scripts/setup-dev.sh --check`.

| Target | Command |
| --- | --- |
| x86-64 emulator | `GOMOBILE_TARGET=android/amd64 ./scripts/setup-dev.sh` |
| All four ABIs | `GOMOBILE_TARGET=android ./scripts/setup-dev.sh` |

Install on a test device with `adb install -r tailscale-debug.apk`. Look for **Waymesh Dev** (`app.waymesh.android.debug`). It has separate data and launcher shortcuts. Android permits one active VPN per profile, so connecting either app can disconnect the other. Use a disposable emulator to avoid interrupting your connection.

Rebuild the Go archive when changing targets. The architecture of `libgojni.so` determines where a single-architecture build will work.

For Kotlin iteration, open `android/` in Android Studio after building the native library. From a shell with the native prerequisites in place, run the following.

```sh
make go-test
./scripts/check_license_headers.sh .
(cd android && ./gradlew ktfmtCheck testDebugUnitTest assembleDebug assembleRelease lintVitalRelease)
```

The unsigned release APK is in `android/build/outputs/apk/release/`. Keep private signing material outside the repository. A local development signature is unsuitable for publishing. Android updates require a matching signer.

## GitHub release APK

Run `make update-oss` only when intentionally refreshing the engine. It takes the latest stable Tailscale release and the Go toolchain that release names. See [Bringing over official Tailscale updates](upstream.md) for a specific release and for changes to the official Android app. Regular builds use the recorded pin. The APK check compares each packaged engine’s Go version and module checksum against the checked-out release source, so run it from the matching revision.

For distribution, build outside user home directories. Even with path trimming, gomobile writes the absolute module replacement directory into Go build metadata. On macOS or Linux, start from a clean checkout of the reviewed commit, then use an isolated directory for the build.

```sh
revision=$(git rev-parse HEAD)
builddir=$(mktemp -d /tmp/waymesh.XXXXXXXX)
git clone --no-local --no-tags . "$builddir/source"
cd "$builddir/source"
git checkout --detach "$revision"
make waymesh-release
python3 scripts/check-release-apk.py android/build/outputs/apk/release/android-release-unsigned.apk --revision "$revision" --public
```

Keep the directory until you archive the source and symbols. Prefer a Git clone over GitHub’s automatically generated source archive. The build generates `tailscale.version` from Git metadata. Run `make waymesh-release`. This builds the Go engine for ARM64, ARMv7, x86 and x86-64, runs formatting checks, JVM tests and full release lint, assembles the minified APK and checks native architecture and alignment. The `release` target is an alias. Neither target signs, uploads or creates a Git tag. A local single-ABI build cannot serve as a universal release.

Keep `app.waymesh.android`. Set `waymeshVersionName` and increment `waymeshVersionCode` in [gradle.properties](../android/gradle.properties) for each release. Use multiples of ten to leave room for the TV variant. The engine revision is tracked separately in `go.mod` and `tailscale.version`. Have a second copy of the original production key and a separately recoverable password before publication.

Use the SDK Build Tools on the signing machine. Point `KEYSTORE` at the private keystore, set `KEY_ALIAS` and `APK`, and enter the password at the prompt. Never pass the production password in a command argument or put the key in CI.

```sh
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" --v4-signing-enabled false \
  --out "$APK" android/build/outputs/apk/release/android-release-unsigned.apk
apksigner verify --verbose --print-certs "$APK"
zipalign -c -P 16 4 "$APK"
python3 scripts/check-release-apk.py "$APK" --revision "$(git rev-parse HEAD)" --public
shasum -a 256 "$APK"
```

Check the certificate SHA-256 against the independently recorded signing identity. Archive the matching `android/build/outputs/mapping/release/`, `android/build/waymesh-symbols/` and source revision privately. Verify a clean install and a same-signer upgrade on test devices. Keep development installs intact unless their owners have agreed to a reinstall. A different signing certificate prevents in-place upgrades.

## Prepare a release

Use the Waymesh version for the tag, for example `v1.0.0`. Keep the Tailscale module and Java package names intact for upstream compatibility. The optional `--revision` check compares the clean Git SHA in every engine with the supplied commit. Before creating a release, check the source tree is clean, verify the signing certificate, then repeat the checks on the signed APK.

Prepare the signed APK, SHA256SUMS, LICENSE, PATENTS, PRIVACY.txt, THIRD-PARTY-NOTICES.txt and any linked tour alongside the release notes. PRIVACY.txt is a copy of [waymesh_privacy.txt](../android/src/main/res/raw/waymesh_privacy.txt). No target generates THIRD-PARTY-NOTICES.txt. Update the previous release's file from the Go modules that `./tool/go version -m` lists for `libgojni.so` in the engine archive, the output of `./gradlew dependencies --configuration releaseRuntimeClasspath` in `android/`, and their license texts. Generate checksums after signing. Keep keys, debug copies, symbol archives and raw device logs out of the public assets. Confirm links in the README and test that the previous official APK upgrades in place. GitHub Actions uses only unsigned builds and disposable test keys.

## Profiled release installs

The APK includes a [Baseline Profile](../android/src/main/baseline-prof.txt) for the globe, navigation and common screens. The Android Gradle plugin combines it with library profiles. To [apply the profile at install time](https://developer.android.com/topic/performance/baselineprofiles/manually-create-measure), use the matching dex metadata from the same build. Check `output-metadata.json` in the release directory for the correct API range.

For an ARM64 install on Android 12 or later, put the signed APK and the matching `.dm` file in the same directory and run the following there.

```sh
adb install-multiple -r Waymesh-arm64.apk Waymesh-arm64.dm
adb shell dumpsys package app.waymesh.android | grep 'status='
```

The Pixel reported `speed-profile` with `install-dm`. A regular APK install worked on its own and initially reported `verify`. Record the compilation status when comparing runs.

## Check animation pacing

Use the minified release build. Record the device, display mode, compilation status, power mode and animation settings. Open the starting screen, let it settle and reset the app counters before each short interaction.

```sh
adb shell dumpsys gfxinfo app.waymesh.android reset >/dev/null
# Perform one transition, then capture its frame statistics.
adb shell dumpsys gfxinfo app.waymesh.android framestats > settings-open.txt
python3 scripts/frame-pacing.py settings-open.txt
```

Pass multiple capture files to summarize a route. Each capture must cover one interaction. The parser keeps app Vsync gaps separate from presentation gaps and never bridges two files. Android keeps a limited frame history. For long animations or input-to-display latency, use a system trace. See the [signed-in Pixel results](verification.md#signed-in-motion-on-pixel-7-pro).

To check for replayed animations, take a second reading of the total frame counter five seconds after returning home. Leave the counter running between readings. Keep these longer samples separate from the pacing captures to avoid counting the same frames twice.

## Check idle work

Open the app and leave the screen unchanged until its animations settle. Run `WAYMESH_PACKAGE=app.waymesh.android ./scripts/check-idle.sh 60` for the release or `./scripts/check-idle.sh 60` for Waymesh Dev with one Android target connected, or set `ANDROID_SERIAL` to choose a target. Repeat on the same screen with the same connection state and brightness. Record the Android version, network, peer count and whether Battery Saver is on.

The script reports additional frames, frames Android marked janky, cumulative process CPU time at both ends of the interval and a final memory sample. It uses read-only ADB diagnostics and leaves existing frame counters intact. Device rotation, locking or a process restart can invalidate a sample. A quiet screen can still use power for networking. Measure energy separately on an unplugged handset.

## Other workflows

- `make docker-shell` provides the containerized toolchain. Docker helper targets retain a local Android directory across runs.
- `nix develop` provides the Nix toolchain with an SDK under `./android-sdk`. Install the SDK components before the first build.
- `make android-smoke-test` and `make android-integration-test` build a debug APK and run the Docker emulator suites. Use each suite as the only Make goal. The suites share an emulator and results directory, and another target can overwrite the APK. Pass Go test flags directly, without `-args` or `--`. Append `-run` to either target to use an existing APK. Set `DEBUG_APK` to a checkout-relative filename to override `tailscale-debug.apk`. The CI smoke workflow builds a minified x86-64 APK from the checkout with a disposable key. The current [verification report](verification.md) distinguishes manual tests from these suites.
- `cd android && ./gradlew lintDebug` runs full lint for the debug variant.

### Run the emulator tests directly

Use a disposable emulator with user 0 unlocked and no other user accounts or work profiles. The tests clear Waymesh app data and change device settings. Supply its serial with `-android.serial` or `ANDROID_SERIAL`. Before installing either app, the harness checks the emulator, users and APK package. Installing for user 0 still replaces the device-wide APK.

Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` to the SDK directory. In addition to the packages from `make androidsdk`, the test probe needs `sdkmanager 'build-tools;34.0.0' 'platforms;android-34'`. Put `kotlinc`, `keytool`, `zip` and `adb` on your PATH, or supply the path to `adb` with `-android.adb`.

On an Apple silicon Mac with a running ARM64 emulator, replace `emulator-5554` with its serial and run the smoke suite against the debug APK.

```sh
./tool/go test ./integration/androidvmtest -count=1 -v -timeout=40m -run '^TestAndroidSmoke$' \
    -android.serial=emulator-5554 -android.goarch=arm64 -android.apk="$PWD/tailscale-debug.apk"
```

To smoke-test a signed release APK, set `WAYMESH_SMOKE_RELEASE=1` for that command and pass its absolute path to `-android.apk`. `TestAndroidAuthKeyLogin` requires a debug APK.

## CI coverage and caching

The required build runs Go tests, Kotlin formatting, JVM tests, release lint, package identity checks and universal APK verification for every PR. In parallel, a separate job builds just the x86-64 engine for the emulator suites from the same commit. Smoke tests use the minified release variant. Full runs also build the debug variant for integration tests. These one-day artifacts use disposable signatures. Install public builds from GitHub Releases.

Each suite starts a fresh Android 13 emulator on a hosted Linux runner. [SDK setup](../scripts/ci-emulator-sdk.sh) uses the runner’s Android SDK directly and verifies the required files. Keep the probe tools and system image aligned with the [local Docker environment](../docker/Dockerfile.android-integration).

| Change | Emulator coverage |
| --- | --- |
| Documentation only | No emulator |
| Selected artwork, themes and repository maintenance | Startup, VPN consent, custom sign-in, notifications, peer traffic and light/dark mode |
| Networking, app logic, dependencies, tests, build files or unknown paths | Full smoke and integration suites |
| Push to main, a release branch or a v-prefixed tag, or manual run on current source | Full smoke and integration suites |

The [selector](../scripts/ci-scope.py) uses the PR merge commit's first parent. A missing comparison falls back to full coverage. Run `python3 scripts/test_ci_scope.py` when changing the rules. For a short local Docker run use `make android-smoke-test SMOKE_SCOPE=quick`. Omit the option for full coverage.

Only pushes to main save shared Gradle, Go and Docker layer caches. Pull requests restore these caches and always build APKs from their own revision. Cache misses use the same build commands. To compare performance, record cache hits and compare the time from workflow start to the last job finishing for the same coverage level. The first run after changing the toolchain can be slower.
