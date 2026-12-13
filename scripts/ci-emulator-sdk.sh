#!/usr/bin/env bash
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause

# Use the hosted runner's SDK in place. Keep the emulator and probe toolchain
# in sync with docker/Dockerfile.android-integration for local reproduction.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME_21_X64:?}"
export PATH="$JAVA_HOME/bin:${ANDROID_HOME:?}/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
ndk=27.2.12479018
image='system-images;android-33;google_apis;x86_64'
sdkmanager --sdk_root="$ANDROID_HOME" --install 'build-tools;34.0.0' 'platforms;android-34' \
    "ndk;$ndk" emulator platform-tools "$image"

# sdkmanager can exit successfully after an incomplete installation.
for file in build-tools/34.0.0/aapt2 platforms/android-34/android.jar \
    "ndk/$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android24-clang" \
    emulator/emulator platform-tools/adb "$(tr ';' '/' <<< "$image")/system.img"; do
    test -s "$ANDROID_HOME/$file" || { echo "Missing Android SDK component: $file" >&2; exit 1; }
done

compiler="$RUNNER_TEMP/kotlin-compiler.zip"
curl -fsSL --retry 3 -o "$compiler" \
    https://github.com/JetBrains/kotlin/releases/download/v2.2.10/kotlin-compiler-2.2.10.zip
echo "302d1d8e671e5c3207e6ed62ff11fb555462a628e22a1158254dcaaf7e7394bc  $compiler" | sha256sum -c -
unzip -q "$compiler" -d "$RUNNER_TEMP"
{
    echo "JAVA_HOME=$JAVA_HOME"
    echo "ANDROID_NDK_HOME=$ANDROID_HOME/ndk/$ndk"
    echo "KOTLIN_HOME=$RUNNER_TEMP/kotlinc"
    echo "KOTLINC=$RUNNER_TEMP/kotlinc/bin/kotlinc"
    echo "AVD_IMAGE=$image"
} >> "$GITHUB_ENV"
printf '%s\n' "$JAVA_HOME/bin" "$ANDROID_HOME/cmdline-tools/latest/bin" \
    "$ANDROID_HOME/emulator" "$ANDROID_HOME/platform-tools" >> "$GITHUB_PATH"
