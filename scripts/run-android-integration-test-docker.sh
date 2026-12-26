#!/usr/bin/env bash
# Copyright (c) Tailscale Inc & AUTHORS
# SPDX-License-Identifier: BSD-3-Clause

set -euo pipefail

AVD="${AVD:-tailscale-integration}"
AVD_IMAGE="${AVD_IMAGE:-system-images;android-33;google_apis;x86_64}"
EMULATOR_PORT=5554
export ANDROID_SERIAL="emulator-$EMULATOR_PORT"
APK="${1:-/workspace/tailscale-debug.apk}"
if (( $# )); then shift; fi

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

# Keep the selected APK and serial fixed and testwrapper's -json visible to go test.
check_test_args() {
    while (( $# )); do
        case "$1" in
            -args|--args|--)
                echo "Pass test flags directly. $1 hides testwrapper's trailing -json from go test." >&2
                exit 1 ;;
            -android.apk|--android.apk|-android.apk=*|--android.apk=*) return 1 ;;
            -android.serial|--android.serial) [[ ${2-} == "$ANDROID_SERIAL" ]] || return 1 ;;
            -android.serial=*|--android.serial=*) [[ ${1#*=} == "$ANDROID_SERIAL" ]] || return 1 ;;
        esac
        shift
    done
}
if ! check_test_args "$@"; then
    echo "Refusing to override -android.apk=$APK or -android.serial=$ANDROID_SERIAL" >&2
    exit 1
fi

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
devices=$(timeout --signal=KILL 10 adb devices)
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

boot_start=$SECONDS
deadline=$((boot_start + 300))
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

boot_state="starting emulator"
boot_error() {
    end_section
    echo "$1 after $((SECONDS - boot_start))s ($ANDROID_SERIAL, $boot_state)" >&2
    exit "${2:-1}"
}

check_boot() {
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
        boot_error "Emulator exited before boot completed"
    fi
    boot_remaining=$((deadline - SECONDS))
    if (( boot_remaining <= 0 )); then
        boot_error "Timed out waiting for emulator boot"
    fi
}

# Share one deadline from discovery through user readiness. Check again after each
# call in case the emulator died or the deadline passed while adb was blocked.
boot_adb() {
    local status=0
    check_boot
    local limit=$((boot_remaining < 5 ? boot_remaining : 5))
    reply=$(timeout --signal=KILL "$limit" adb -s "$ANDROID_SERIAL" "$@" 2>/dev/null) || status=$?
    reply=${reply%$'\r'}
    reply=${reply//$'\r\n'/$'\n'}
    printf -v boot_state '%s, exit %d, reply %q' "$*" "$status" "${reply:0:80}"
    check_boot
    return "$status"
}

wait_for_boot_reply() {
    local expected=$1
    shift
    until boot_adb "$@" && [[ $reply =~ $expected ]]; do
        sleep 1
    done
}

wait_for_boot_reply '^device$' get-state
wait_for_boot_reply '^1$' shell getprop sys.boot_completed
wait_for_boot_reply '^package:/[^[:space:]]+\.apk$' shell pm path android
wait_for_boot_reply '^[0-9]+$' shell cmd activity get-current-user
[[ $reply == 0 ]] || boot_error "Expected Android user 0 for pm clear"
# Wait for user storage without sending keys while System UI is starting.
# The smoke suite wakes the screen and dismisses the keyguard before interacting.
wait_for_boot_reply '^RUNNING_UNLOCKED$' shell cmd activity get-started-user-state 0

boot_adb emu avd name || boot_error "Failed to query emulator AVD name" "$?"
if [[ $reply != "$AVD" && $reply != "$AVD"$'\nOK' ]]; then
    boot_error "Cannot confirm $ANDROID_SERIAL is the $AVD emulator we launched"
fi

end_section

# Preserve the first failure and recording. Rerun stateful tests on a fresh emulator.
TS_TESTWRAPPER_MAX_RETRY_TIME=0s \
./tool/go run tailscale.com/cmd/testwrapper ./integration/androidvmtest \
    -count=1 \
    -v \
    -timeout=30m \
    -android.apk="${APK}" \
    "$@"
