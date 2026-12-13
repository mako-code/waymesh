#!/usr/bin/env bash
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-}" in
  ""|--check) ;;
  *) echo "Usage: $0 [--check]" >&2; exit 2 ;;
esac
failed=0
missing() { printf 'Missing %s\n' "$*" >&2; failed=1; }
for cmd in git make curl tar unzip zip python3; do
  command -v "$cmd" >/dev/null || missing "$cmd"
done
git rev-parse --verify HEAD >/dev/null 2>&1 || missing "Git history. Clone the repository instead of downloading a ZIP."
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
  JAVA_HOME=$(/usr/libexec/java_home -v 21 2>/dev/null || true)
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
fi
if ! javac -version 2>&1 | grep -Eq '^javac 21([.]|$)'; then
  missing "JDK 21. Set JAVA_HOME to the JDK root."
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$sdk" ]]; then
  if [[ $(uname) == Darwin ]]; then sdk="$HOME/Library/Android/sdk"; else sdk="$HOME/Android/Sdk"; fi
fi
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk"
property() { sed -n "s/^$1=//p" android/gradle.properties; }
platform=$(property androidCompileSdkPackage)
tools=$(property androidBuildToolsVersion)
ndk=$(property androidNdkVersion)
echo "Checking Android SDK at $sdk"
[[ -f "$sdk/platforms/${platform#*;}/android.jar" ]] || missing "$platform"
[[ -x "$sdk/build-tools/$tools/aapt2" ]] || missing "build-tools;$tools"
[[ -f "$sdk/ndk/$ndk/meta/platforms.json" ]] || missing "ndk;$ndk"
[[ -x "$sdk/platform-tools/adb" ]] || missing "platform-tools"
if (( failed )); then
  echo "See docs/building.md for prerequisites. No packages were installed." >&2
  exit 1
fi
echo "Prerequisites OK"
[[ ${1:-} != --check ]] || exit 0
case "${GOMOBILE_TARGET:-android/arm64}" in
  android|android/arm64|android/arm|android/amd64|android/386) ;;
  *) echo "Invalid GOMOBILE_TARGET. See docs/building.md." >&2; exit 2 ;;
esac
make tailscale-debug GOMOBILE_TARGET="${GOMOBILE_TARGET:-android/arm64}"
echo "Waymesh Dev built at $PWD/tailscale-debug.apk"
