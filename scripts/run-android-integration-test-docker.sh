#!/usr/bin/env bash
# Copyright (c) Tailscale Inc & AUTHORS
# SPDX-License-Identifier: BSD-3-Clause

set -euo pipefail

AVD="${AVD:-tailscale-integration}"
AVD_IMAGE="${AVD_IMAGE:-system-images;android-33;google_apis;x86_64}"
EMULATOR_PORT=5554
export ANDROID_SERIAL="emulator-$EMULATOR_PORT"
KEYCODE_MENU=82
APK="${1:-/workspace/tailscale-debug.apk}"
shift || true

export GOPATH="${GOPATH:-${HOME}/.cache/go}"
export GOMODCACHE="${GOMODCACHE:-${GOPATH}/pkg/mod}"

begin_section() {
    if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
        echo "::group::$1"
    fi
}

end_section() {
    if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
        echo "::endgroup::"
    fi
}

if [[ ! -f "${APK}" ]]; then
    echo "APK not found: ${APK}" >&2
    exit 1
fi

if [[ ! -e /dev/kvm ]]; then
    echo "/dev/kvm is not available. Run this container with --device /dev/kvm." >&2
    exit 1
fi

# Use the APK identity even when a caller renames the test artifact.
package=$("$ANDROID_HOME/build-tools/34.0.0/aapt2" dump packagename "$APK")
case "$package" in
    app.waymesh.android.debug) export WAYMESH_SMOKE_RELEASE=0 ;;
    app.waymesh.android) export WAYMESH_SMOKE_RELEASE=1 ;;
    *) echo "Unexpected Android package: $package" >&2; exit 1 ;;
esac

begin_section "Start emulator"
# A failed launch must not send the tests to an existing emulator on this port.
devices=$(timeout 10 adb devices)
if grep -q "^${ANDROID_SERIAL}[[:space:]]" <<< "$devices"; then
    echo "Refusing to reset an existing emulator: $ANDROID_SERIAL" >&2
    exit 1
fi

# Recent command-line tools and the emulator can choose different default
# AVD directories. Use one explicit home for the registry and device data.
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
touch "$ANDROID_USER_HOME/repositories.cfg"

if [[ ! -s "$ANDROID_AVD_HOME/$AVD.ini" ]]; then
    echo "Creating AVD $AVD ($AVD_IMAGE)"
    avdmanager create avd -n "$AVD" -k "$AVD_IMAGE" --device pixel \
        --path "$ANDROID_AVD_HOME/$AVD.avd" <<< no
fi

# Check the launcher's view, not just avdmanager's exit status.
available=$(emulator -list-avds)
if [[ ! -s "$ANDROID_AVD_HOME/$AVD.ini" ]] || ! grep -Fxq -- "$AVD" <<< "$available"; then
    echo "Missing AVD $AVD in $ANDROID_AVD_HOME. Emulator sees: $available" >&2
    avdmanager list avd >&2 || true
    exit 1
fi

emulator -avd "${AVD}" \
    -port "$EMULATOR_PORT" \
    -no-window \
    -cores 2 \
    -memory 2048 \
    -partition-size 2048 \
    -no-audio \
    -no-snapshot \
    -no-boot-anim \
    -gpu swiftshader_indirect \
    -netdelay none \
    -netspeed full &
emulator_pid=$!

cleanup() {
    if kill -0 "$emulator_pid" 2>/dev/null; then
        # A serial can be reused. Signal only the process we launched.
        kill -TERM "$emulator_pid" 2>/dev/null || true
        for _ in {1..10}; do
            kill -0 "$emulator_pid" 2>/dev/null || break
            sleep 1
        done
        kill -KILL "$emulator_pid" 2>/dev/null || true
    fi
    wait "$emulator_pid" 2>/dev/null || true
}
trap cleanup EXIT

# Bound discovery too. A failed emulator launch used to leave wait-for-device
# hanging before the boot deadline even started.
deadline=$((SECONDS + 180))
while [[ "$(timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]]; do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
        end_section
        echo "Emulator exited before boot completed" >&2
        exit 1
    fi
    if (( SECONDS > deadline )); then
        end_section
        echo "Timed out waiting for emulator boot" >&2
        timeout 5 adb devices -l >&2 || true
        exit 1
    fi
    sleep 2
done

avd_name=$(timeout 10 adb emu avd name | tr -d '\r')
if [[ "${avd_name%%$'\n'*}" != "$AVD" ]] || ! kill -0 "$emulator_pid" 2>/dev/null; then
    echo "Cannot confirm $ANDROID_SERIAL is the $AVD emulator we launched" >&2
    exit 1
fi

adb shell input keyevent "${KEYCODE_MENU}" >/dev/null 2>&1 || true
end_section

./tool/go run tailscale.com/cmd/testwrapper ./integration/androidvmtest \
    -count=1 \
    -v \
    -timeout=30m \
    -android.apk="${APK}" \
    "$@"
