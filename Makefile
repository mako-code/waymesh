# Copyright (c) 2020 Tailscale Inc & AUTHORS All rights reserved.
# Use of this source code is governed by a BSD-style
# license that can be found in the LICENSE file.

# GitHub release builds stay unsigned until signed on the release machine.

# The docker image to use for the build environment.  Changing this
# will force a rebuild of the docker image.  If there is an existing image
# with this name, it will be used.
#
# The convention here is tailscale-android-build-amd64-<date>
DOCKER_IMAGE := waymesh-android-build-amd64-20261213-1

# The integration test image contains the Android emulator, system image, SDK,
# build-tools, NDK, adb, and helper tools needed to run the emulator-backed Go
# integration tests. Bump this tag when docker/Dockerfile.android-integration
# or the required tool versions change, using:
# tailscale-android-integration-amd64-YYYYMMDD-N
ANDROID_INTEGRATION_DOCKER_IMAGE := waymesh-android-integration-amd64-20261213-2
export TS_USE_TOOLCHAIN=1

# If set, additional comma-separated build tags passed to the libtailscale Go
# build to control feature selection.
#
# As of 2026-04-15, we disable netmap caching on Android until we have UI
# affordances for debugging it.
GOMOBILE_BUILD_TAGS := ts_omit_cachenetmap

# GOMOBILE_TARGET is the gomobile bind -target value. The default builds
# libtailscale for all Android ABIs. CI jobs that only run the APK on an
# x86_64 emulator set it to android/amd64, which builds a quarter as much Go
# code.
GOMOBILE_TARGET ?= android

# Pull androidApiLevel from gradle.properties.
ANDROID_API_LEVEL := $(shell grep '^androidApiLevel=' android/gradle.properties | cut -d'=' -f2)
# Pull androidCompileSdkPackage from gradle.properties.
ANDROID_COMPILE_SDK_PACKAGE := $(shell grep '^androidCompileSdkPackage=' android/gradle.properties | cut -d'=' -f2)

ifeq ($(ANDROID_API_LEVEL),)
$(error androidApiLevel missing from android/gradle.properties)
endif

ifeq ($(ANDROID_COMPILE_SDK_PACKAGE),)
$(error androidCompileSdkPackage missing from android/gradle.properties)
endif

ANDROID_BUILD_TOOLS_VERSION := $(shell grep '^androidBuildToolsVersion=' android/gradle.properties | cut -d'=' -f2)

DEBUG_APK := tailscale-debug.apk
RELEASE_AAB := tailscale-release.aab
RELEASE_TV_AAB := tailscale-tv-release.aab

# Use the same version counter in Gradle, CI and manual builds.
VERSION_CODE_BASE ?= $(shell grep '^waymeshVersionCode=' android/gradle.properties | cut -d= -f2)
export VERSION_CODE_BASE

# Define output filenames.
LIBTAILSCALE_AAR := android/libs/libtailscale.aar
UNSTRIPPED_AAR := android/libs/libtailscale_unstripped.aar

# Compute an absolute path for the unstripped AAR.
ABS_UNSTRIPPED_AAR := $(shell pwd)/$(UNSTRIPPED_AAR)

# Android SDK & Tools settings.
ifeq ($(shell uname),Linux)
    ANDROID_TOOLS_URL := "https://dl.google.com/android/repository/commandlinetools-linux-9477386_latest.zip"
    ANDROID_TOOLS_SUM := "bd1aa17c7ef10066949c88dc6c9c8d536be27f992a1f3b5a584f9bd2ba5646a0  commandlinetools-linux-9477386_latest.zip"
else
    ANDROID_TOOLS_URL := "https://dl.google.com/android/repository/commandlinetools-mac-9477386_latest.zip"
    ANDROID_TOOLS_SUM := "2072ffce4f54cdc0e6d2074d2f381e7e579b7d63e915c220b96a7db95b2900ee  commandlinetools-mac-9477386_latest.zip"
endif
ANDROID_NDK_VERSION := $(shell grep '^androidNdkVersion=' android/gradle.properties | cut -d= -f2)
ANDROID_SDK_PACKAGES := 'platforms;android-$(ANDROID_API_LEVEL)' '$(ANDROID_COMPILE_SDK_PACKAGE)' 'extras;android;m2repository' 'ndk;$(ANDROID_NDK_VERSION)' 'platform-tools' 'build-tools;$(ANDROID_BUILD_TOOLS_VERSION)'

# Attempt to find an ANDROID_SDK_ROOT / ANDROID_HOME based either from
# preexisting environment or common locations.
export ANDROID_SDK_ROOT ?= $(shell find $$ANDROID_SDK_ROOT $$ANDROID_HOME $$HOME/Library/Android/sdk $$HOME/Android/Sdk $$HOME/AppData/Local/Android/Sdk /usr/lib/android-sdk -maxdepth 1 -type d 2>/dev/null | head -n 1)
ifeq ($(ANDROID_SDK_ROOT),)
    ifeq ($(shell uname),Linux)
        export ANDROID_SDK_ROOT := $(HOME)/Android/Sdk
    else ifeq ($(shell uname),Darwin)
        export ANDROID_SDK_ROOT := $(HOME)/Library/Android/sdk
    else ifneq ($(WINDIR),)
        export ANDROID_SDK_ROOT := $(HOME)/AppData/Local/Android/sdk
    else
        export ANDROID_SDK_ROOT := $(PWD)/android-sdk
    endif
endif
export ANDROID_HOME ?= $(ANDROID_SDK_ROOT)

# Use the same toolchain for gomobile, objcopy and Android Gradle builds.
NDK_ROOT ?= $(ANDROID_HOME)/ndk/$(ANDROID_NDK_VERSION)
export ANDROID_NDK_HOME := $(NDK_ROOT)

HOST_OS := $(shell uname | tr A-Z a-z)
ifeq ($(HOST_OS),linux)
    STRIP_TOOL := $(NDK_ROOT)/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objcopy
else ifeq ($(HOST_OS),darwin)
    STRIP_TOOL := $(NDK_ROOT)/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-objcopy
endif

$(info Using ANDROID_HOME: $(ANDROID_HOME))
$(info Using NDK_ROOT: $(NDK_ROOT))
$(info Using STRIP_TOOL: $(STRIP_TOOL))

# Attempt to find Android Studio for Linux configuration, which does not have a
# predetermined location.
ANDROID_STUDIO_ROOT ?= $(shell find ~/android-studio /usr/local/android-studio /opt/android-studio /Applications/Android\ Studio.app $(PROGRAMFILES)/Android/Android\ Studio -type d -maxdepth 1 2>/dev/null | head -n 1)

# Set JAVA_HOME to the Android Studio bundled JDK.
export JAVA_HOME ?= $(shell find "$(ANDROID_STUDIO_ROOT)/jbr" "$(ANDROID_STUDIO_ROOT)/jre" "$(ANDROID_STUDIO_ROOT)/Contents/jbr/Contents/Home" "$(ANDROID_STUDIO_ROOT)/Contents/jre/Contents/Home" -maxdepth 1 -type d 2>/dev/null | head -n 1)
ifeq ($(JAVA_HOME),)
    unexport JAVA_HOME
else
    export PATH := $(JAVA_HOME)/bin:$(PATH)
endif

AVD_BASE_IMAGE := 'system-images;android-$(ANDROID_API_LEVEL);google_apis;'
export HOST_ARCH := $(shell uname -m)
ifeq ($(HOST_ARCH),aarch64)
    AVD_IMAGE := "$(AVD_BASE_IMAGE)arm64-v8a"
else ifeq ($(HOST_ARCH),arm64)
    AVD_IMAGE := "$(AVD_BASE_IMAGE)arm64-v8a"
else
    AVD_IMAGE := "$(AVD_BASE_IMAGE)x86_64"
endif
AVD ?= tailscale-$(HOST_ARCH)
export AVD_IMAGE
export AVD

# Use our toolchain or the one that is specified, do not perform dynamic toolchain switching.
GOTOOLCHAIN := local
export GOTOOLCHAIN

TOOLCHAINDIR ?=
export TOOLCHAINDIR

GOBIN := $(PWD)/android/build/go/bin
export GOBIN

export PATH := $(PWD)/tool:$(GOBIN):$(ANDROID_HOME)/cmdline-tools/latest/bin:$(ANDROID_HOME)/platform-tools:$(PATH)
export GOROOT := # Unset

# ------------------------------------------------------------------------------
# Android Build Targets
# ------------------------------------------------------------------------------


.PHONY: debug-unstripped
debug-unstripped: build-unstripped-aar
	@echo "Listing contents of $(ABS_UNSTRIPPED_AAR):"
	unzip -l $(ABS_UNSTRIPPED_AAR)

.PHONY: apk
apk: $(DEBUG_APK)

.PHONY: tailscale-debug
tailscale-debug: $(DEBUG_APK)

$(DEBUG_APK): libtailscale debug-symbols version gradle-dependencies build-unstripped-aar
	(cd android && ./gradlew test assembleDebug)
	install -C android/build/outputs/apk/debug/android-debug.apk $@

# Keep the optional TV bundle available without sharing keys with Gradle or Docker.
.PHONY: release release-tv
release: waymesh-release
release-tv: $(RELEASE_TV_AAB)

# gradle-dependencies groups together the android sources and libtailscale needed to assemble tests/debug/release builds.
.PHONY: gradle-dependencies
gradle-dependencies: $(shell find android -type f -not -path "android/build/*" -not -path "android/libs/*" -not -path '*/.*') $(LIBTAILSCALE_AAR) tailscale.version

$(RELEASE_AAB): version gradle-dependencies
	@echo "Building release AAB"
	(cd android && ./gradlew test bundleRelease -PVERSION_CODE_BASE=$(VERSION_CODE_BASE))
	install -C ./android/build/outputs/bundle/release/android-release.aab $@

# PLATFORM=tv signals to Gradle that we should build for AndroidTV. Gradle
# reserves the last digit of VERSION_CODE_BASE for the platform, so phone/tablet
# builds use ...0 and TV builds use ...1.
$(RELEASE_TV_AAB): version gradle-dependencies
	@echo "Building TV release AAB"
	(cd android && ./gradlew test bundleRelease -PVERSION_CODE_BASE=$(VERSION_CODE_BASE) -PPLATFORM=tv)
	install -C ./android/build/outputs/bundle/release/android-release.aab $@

tailscale-test.apk: version gradle-dependencies
	(cd android && ./gradlew assembleDebugAndroidTest)
	install -C ./android/build/outputs/apk/androidTest/debug/android-debug-androidTest.apk $@

# Command that (re)generates tailscale.version from the current git HEAD and
# go.mod state. VERSION_LONG's trailing -g<hash> is this repo's HEAD, so this
# must be re-run after any commit that should be reflected in the version (see
# docs/building.md).
MKVERSION := ./tool/go run tailscale.com/cmd/mkversion

# Branch commits update the branch ref without necessarily touching .git/HEAD.
# Exported source archives can instead ship a matching tailscale.version.
ifneq ($(wildcard .git),)
.PHONY: refresh-version
tailscale.version: refresh-version go.mod go.sum go.toolchain.rev
	@set -e; temp=$$(mktemp ./tailscale.version.XXXXXX); trap 'rm -f "$$temp"' EXIT; \
		$(MKVERSION) > "$$temp"; cmp -s "$$temp" "$@" || mv "$$temp" "$@"
else
# Archive extraction timestamps don't describe the Git revision. Use the exported stamps.
tailscale.version:
	@echo "Source archive is missing tailscale.version. Generate it in the source checkout." >&2; exit 1
endif

.PHONY: version
version: tailscale.version
	@cat tailscale.version

# ------------------------------------------------------------------------------
# Go Build Targets (Unstripped AAR, Debug Symbols, Stripped SO, Packaging)
# ------------------------------------------------------------------------------

android/libs:
	mkdir -p android/libs

$(GOBIN):
	mkdir -p $(GOBIN)

$(GOBIN)/gomobile: $(GOBIN)/gobind go.mod go.sum go.toolchain.rev | $(GOBIN)
	./tool/go install golang.org/x/mobile/cmd/gomobile

$(GOBIN)/gobind: go.mod go.sum go.toolchain.rev
	./tool/go install golang.org/x/mobile/cmd/gobind

.PHONY: build-unstripped-aar
build-unstripped-aar: tailscale.version $(GOBIN)/gomobile
	@echo "Running gomobile bind to generate unstripped AAR..."
	@echo "Output file: $(ABS_UNSTRIPPED_AAR)"
	mkdir -p $(dir $(ABS_UNSTRIPPED_AAR))
	rm -f $(ABS_UNSTRIPPED_AAR)
	# Align all ELF LOAD segments for Android devices with 16 KB pages.
	$(GOBIN)/gomobile bind -trimpath -target $(GOMOBILE_TARGET) -androidapi 26 \
		-tags "$$(./build-tags.sh) $(GOMOBILE_BUILD_TAGS)" \
		-ldflags "-linkmode=external -extldflags=-Wl,-z,max-page-size=16384 $$(./version-ldflags.sh)" \
		-o $(ABS_UNSTRIPPED_AAR) ./libtailscale || { echo "gomobile bind failed"; exit 1; }
	@if [ ! -f $(ABS_UNSTRIPPED_AAR) ]; then \
	    echo "Error: $(ABS_UNSTRIPPED_AAR) was not created"; exit 1; \
	fi
	@echo "Generated unstripped AAR: $(ABS_UNSTRIPPED_AAR)"

$(UNSTRIPPED_AAR): build-unstripped-aar
	@test -s "$@"

$(LIBTAILSCALE_AAR): $(UNSTRIPPED_AAR) scripts/package-engine.sh
	./scripts/package-engine.sh "$<" "$@" "$(STRIP_TOOL)"

.PHONY: libtailscale debug-symbols
libtailscale debug-symbols: $(LIBTAILSCALE_AAR)

.PHONY: waymesh-release
waymesh-release: override GOMOBILE_TARGET := android
waymesh-release: gradle-dependencies
	@grep -qx 'VERSION_TRACK="stable"' tailscale.version || { echo "Waymesh releases require a stable Tailscale engine"; exit 1; }
	@version=$$(./tool/go list -m -f '{{.Version}}' tailscale.com) && \
		grep -Fxq "VERSION_SHORT=\"$${version#v}\"" tailscale.version || { echo "Engine version stamp does not match go.mod"; exit 1; }
	(cd android && ./gradlew --max-workers=4 ktfmtCheck test lintRelease assembleRelease $(EXTRA_GRADLE_TASKS))
	python3 scripts/check-release-apk.py android/build/outputs/apk/release/android-release-unsigned.apk
	"$(ANDROID_HOME)/build-tools/$(ANDROID_BUILD_TOOLS_VERSION)/zipalign" -c -P 16 4 android/build/outputs/apk/release/android-release-unsigned.apk

# ------------------------------------------------------------------------------
# Utility Targets
# ------------------------------------------------------------------------------

.PHONY: env
env:
	@echo "PATH=$(PATH)"
	@echo "ANDROID_SDK_ROOT=$(ANDROID_SDK_ROOT)"
	@echo "ANDROID_HOME=$(ANDROID_HOME)"
	@echo "ANDROID_STUDIO_ROOT=$(ANDROID_STUDIO_ROOT)"
	@echo "JAVA_HOME=$(JAVA_HOME)"
	@echo "TOOLCHAINDIR=$(TOOLCHAINDIR)"
	@echo "AVD_IMAGE=$(AVD_IMAGE)"

.PHONY: androidpath
androidpath:
	@echo "export ANDROID_HOME=$(ANDROID_HOME)"
	@echo "export ANDROID_SDK_ROOT=$(ANDROID_SDK_ROOT)"
	@echo 'export PATH=$(ANDROID_HOME)/cmdline-tools/latest/bin:$(ANDROID_HOME)/platform-tools:$$PATH'

# Resolve a release tag, then take the compiler revision from that exact module.
# Never mix the development branch toolchain with the stable engine.
.PHONY: update-oss
update-oss: ## Refresh the Tailscale engine and matching toolchain from the stable track
	@set -e; \
		version=$$(./tool/go list -m -f '{{.Version}}' tailscale.com@latest); \
		echo "$$version" | grep -Eq '^v[0-9]+[.][0-9]*[02468][.][0-9]+$$' || exit 1; \
		echo "Updating tailscale.com to $$version"; \
		dir=$$(./tool/go mod download -json "tailscale.com@$$version" | \
			python3 -c 'import json,sys; print(json.load(sys.stdin)["Dir"])'); \
		grep -Eq '^[0-9a-f]{40}$$' "$$dir/go.toolchain.rev"; \
		./tool/go get "tailscale.com@$$version"; \
		cmp -s "$$dir/go.toolchain.rev" go.toolchain.rev || cp "$$dir/go.toolchain.rev" go.toolchain.rev
	./tool/go mod tidy

# Get the commandline tools package, this provides (among other things) the sdkmanager binary.
$(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager:
	mkdir -p $(ANDROID_HOME)/tmp
	mkdir -p $(ANDROID_HOME)/cmdline-tools
	(cd $(ANDROID_HOME)/tmp && \
		curl --silent -O -L $(ANDROID_TOOLS_URL) && \
		echo $(ANDROID_TOOLS_SUM) | shasum -c - && \
		unzip $(shell basename $(ANDROID_TOOLS_URL)))
	mv $(ANDROID_HOME)/tmp/cmdline-tools $(ANDROID_HOME)/cmdline-tools/latest
	rm -rf $(ANDROID_HOME)/tmp

.PHONY: androidsdk
androidsdk: $(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager ## Install the set of Android SDK packages we need.
	yes | $(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager --licenses > /dev/null
	$(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager --update
	$(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager $(ANDROID_SDK_PACKAGES)

# Normally in make you would simply take a dependency on the task that provides
# the binaries, however users may have a decision to make as to whether they
# want to install an SDK or use the one from an Android Studio installation.
.PHONY: checkandroidsdk
checkandroidsdk: ## Check that Android SDK is installed
	@$(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager --list_installed | grep -q 'ndk' || (\
		echo -e "\n\tERROR: Android SDK not installed.\n\
		\tANDROID_HOME=$(ANDROID_HOME)\n\
		\tANDROID_SDK_ROOT=$(ANDROID_SDK_ROOT)\n\n\
		See README.md for instructions on how to install the prerequisites.\n"; exit 1)

.PHONY: go-test
go-test: ## Run the Go tests (excludes packages requiring Android NDK)
	./tool/go test $$(./tool/go list ./... | grep -v '^github.com/tailscale/tailscale-android/libtailscale$$')
	./tool/go test ./libtailscale/tunnelpolicy.go ./libtailscale/tunnelpolicy_test.go
	./tool/go test ./libtailscale/multitun.go ./libtailscale/multitun_test.go
	./tool/go test ./libtailscale/filestreams.go ./libtailscale/streamutil.go ./libtailscale/fileops.go ./libtailscale/fileops_test.go ./libtailscale/streamutil_test.go
	./tool/go test ./libtailscale/networkstatenotifier.go ./libtailscale/networkstatenotifier_test.go ./libtailscale/networkchange_test.go
	@# The libtailscale package needs the NDK, so its tests run as file sets above.
	@for f in libtailscale/*_test.go; do \
		grep -q "\./$$f" $(firstword $(MAKEFILE_LIST)) || { echo "go-test does not run $$f"; exit 1; }; \
	done

.PHONY: test
test: gradle-dependencies ## Run the Android tests
	(cd android && ./gradlew test)

.PHONY: release-lint
release-lint: gradle-dependencies ## Run release lint checks
	(cd android && ./gradlew --no-daemon lintVitalRelease)

.PHONY: fmt
fmt: gradle-dependencies ## Format the Android code
	(cd android && ./gradlew ktfmtFormat)

.PHONY: fmt-check
fmt-check: gradle-dependencies ## Check the Android code is formatted
	(cd android && ./gradlew ktfmtCheck)

.PHONY: emulator
emulator: ## Start an android emulator instance
	@echo "Checking installed SDK packages..."
	@if ! $(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager --list_installed | grep -q "$(AVD_IMAGE)"; then \
		echo "$(AVD_IMAGE) not found, installing..."; \
		$(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager "$(AVD_IMAGE)"; \
	fi
	@echo "Checking if AVD exists..."
	@if ! $(ANDROID_HOME)/cmdline-tools/latest/bin/avdmanager list avd | grep -q "$(AVD)"; then \
		echo "AVD $(AVD) not found, creating..."; \
		$(ANDROID_HOME)/cmdline-tools/latest/bin/avdmanager create avd -n "$(AVD)" -k "$(AVD_IMAGE)"; \
	fi
	@echo "Starting emulator..."
	@$(ANDROID_HOME)/emulator/emulator -avd "$(AVD)" -logcat-output /dev/stdout -netdelay none -netspeed full

.PHONY: install
install: $(DEBUG_APK) ## Install the debug APK on a connected device
	adb install -r $<

.PHONY: run
run: install ## Run the debug APK on a connected device
	adb shell am start -n app.waymesh.android.debug/com.tailscale.ipn.MainActivity

.PHONY: docker-build-image
docker-build-image: ## Builds the docker image for the android build environment if it does not exist
	@echo "Checking if docker image $(DOCKER_IMAGE) already exists..."
	@if ! docker images $(DOCKER_IMAGE) -q | grep -q . ; then \
		echo "Image does not exist. Building..."; \
		docker build -f docker/DockerFile.amd64-build -t $(DOCKER_IMAGE) .; \
	fi

.PHONY: docker-build-android-integration-image
docker-build-android-integration-image: ## Build the Docker image used to run Android integration tests
	@echo "Checking if docker image $(ANDROID_INTEGRATION_DOCKER_IMAGE) already exists..."
	@if ! docker images $(ANDROID_INTEGRATION_DOCKER_IMAGE) -q | grep -q . ; then \
		echo "Image does not exist. Building..."; \
		docker build -f docker/Dockerfile.android-integration -t $(ANDROID_INTEGRATION_DOCKER_IMAGE) .; \
	fi

# DOCKER_ANDROID_DIR is bind-mounted as /root/.android inside the container
# so the Gradle-generated debug keystore (and anything else under ~/.android)
# persists across docker runs. Without this, every docker-based debug build
# gets a fresh debug.keystore and a different signing cert, so `adb install -r`
# can't update a prior install. Mount target is /root/.android because the
# JVM's user.home resolves to /root for the container's root user, regardless
# of the Dockerfile's HOME=/build env.
DOCKER_ANDROID_DIR := $(CURDIR)/.android-docker
DOCKER_ANDROID_INTEGRATION_DIR := $(CURDIR)/.android-integration-docker
DOCKER_GRADLE_DIR := $(CURDIR)/.gradle-docker
DOCKER_GO_CACHE_DIR := $(CURDIR)/.cache-docker
ANDROID_INTEGRATION_ARTIFACTS_DIR := integration-artifacts
ANDROID_TEST_SUMMARY := android-test-summary.md
ANDROID_TEST_RESULTS := android-test-results.json

.PHONY: docker-android-dir
docker-android-dir:
	@mkdir -p $(DOCKER_ANDROID_DIR) $(DOCKER_GRADLE_DIR) $(DOCKER_GO_CACHE_DIR)

.PHONY: docker-android-integration-dir
docker-android-integration-dir:
	@mkdir -p $(DOCKER_ANDROID_INTEGRATION_DIR) $(DOCKER_GO_CACHE_DIR) $(ANDROID_INTEGRATION_ARTIFACTS_DIR)

DOCKER_RUN_VOLS := -v $(CURDIR):/build/tailscale-android -v $(DOCKER_ANDROID_DIR):/root/.android -v $(DOCKER_GRADLE_DIR):/build/.gradle -v $(DOCKER_GO_CACHE_DIR):/build/.cache --env GOPATH=/build/.cache/go --env GOMODCACHE=/build/.cache/go/pkg/mod

.PHONY: docker-run-build
docker-run-build: docker-build-image docker-android-dir ## Build unsigned universal APK
	@docker run --rm $(DOCKER_RUN_VOLS) $(DOCKER_IMAGE)

.PHONY: docker-tailscale-debug
docker-tailscale-debug: docker-build-image docker-android-dir ## Build tailscale-debug.apk inside the docker env (stable signer across runs)
	@docker run --rm $(DOCKER_RUN_VOLS) $(DOCKER_IMAGE) make tailscale-debug GOMOBILE_TARGET=$(GOMOBILE_TARGET)

# Exercise the release code from this checkout, using a disposable test identity.
.PHONY: docker-waymesh-smoke waymesh-smoke
docker-waymesh-smoke: docker-build-image docker-android-dir
	@docker run --rm $(DOCKER_RUN_VOLS) $(DOCKER_IMAGE) make waymesh-smoke GOMOBILE_TARGET=android/amd64

waymesh-smoke: gradle-dependencies
	(cd android && ./gradlew --max-workers=4 assembleRelease $(EXTRA_GRADLE_TASKS))
	$(MAKE) sign-smoke

# CI reuses the already verified release build, with a disposable signing key.
.PHONY: sign-smoke
sign-smoke:
	@set -e; temp=$$(mktemp -d); trap 'rm -rf "$$temp"' EXIT; \
		keytool -genkeypair -storetype PKCS12 -keystore "$$temp/test.p12" -storepass android \
			-alias smoke -dname 'CN=Waymesh CI' -keyalg RSA -keysize 2048 -validity 2; \
		"$(ANDROID_HOME)/build-tools/$(ANDROID_BUILD_TOOLS_VERSION)/apksigner" sign \
			--ks "$$temp/test.p12" --ks-pass pass:android --v4-signing-enabled false \
			--out waymesh-smoke.apk android/build/outputs/apk/release/android-release-unsigned.apk

define run-androidvmtest
	@rm -f $(ANDROID_TEST_SUMMARY) $(ANDROID_TEST_RESULTS)
	@docker run --rm --device /dev/kvm \
		-v $(CURDIR):/workspace \
		-v $(DOCKER_ANDROID_INTEGRATION_DIR):/root/.android \
		-v $(DOCKER_GO_CACHE_DIR):/root/.cache \
		--env GOPATH=/root/.cache/go \
		--env GOMODCACHE=/root/.cache/go/pkg/mod \
		--env GITHUB_ACTIONS \
		--env GITHUB_REPOSITORY \
		--env GITHUB_STEP_SUMMARY=/workspace/$(ANDROID_TEST_SUMMARY) \
		--env TS_TESTWRAPPER_RESULTS_JSON=/workspace/$(ANDROID_TEST_RESULTS) \
		--env TS_TESTWRAPPER_RESULTS_SUMMARY \
		$(2) \
		-w /workspace \
		$(ANDROID_INTEGRATION_DOCKER_IMAGE) \
		/usr/local/bin/run-android-integration-test /workspace/$(DEBUG_APK) -artifacts -outputdir=/workspace/$(ANDROID_INTEGRATION_ARTIFACTS_DIR) $(1)
endef

.PHONY: android-integration-test
android-integration-test: docker-tailscale-debug android-integration-test-run ## Build APK and run adb-backed Android integration tests in Docker

.PHONY: android-integration-test-run
android-integration-test-run: docker-build-android-integration-image docker-android-integration-dir ## Run adb-backed Android integration tests in Docker using existing APK
	$(call run-androidvmtest,-run '^TestAndroid' -skip '^TestAndroidSmoke$$')

.PHONY: android-smoke-test
android-smoke-test: docker-tailscale-debug android-smoke-test-run ## Build APK and run the Android UI smoke test in Docker

.PHONY: android-smoke-test-run
android-smoke-test-run: docker-build-android-integration-image docker-android-integration-dir ## Run the Android UI smoke test in Docker using existing APK
	# The wrapper caps automatic retries at five minutes. This stateful suite
	# takes longer even on success. Preserve the first failure and recording;
	# rerun the full job on a fresh emulator with the normal 30-minute limit.
	$(call run-androidvmtest,-run '^TestAndroidSmoke$$' $(if $(filter quick,$(SMOKE_SCOPE)),-android.quick),--env TS_TESTWRAPPER_MAX_RETRY_TIME=0s)

.PHONY: docker-remove-build-image
docker-remove-build-image: ## Removes the current docker build image
	docker rmi --force $(DOCKER_IMAGE)

.PHONY: docker-all ## Makes a fresh docker environment, builds docker and cleans up. For CI.
docker-all: docker-build-image docker-run-build $(DOCKER_IMAGE)

.PHONY: docker-shell
docker-shell: docker-build-image docker-android-dir ## Builds a docker image with the android build env and opens a shell
	docker run --rm $(DOCKER_RUN_VOLS) -it $(DOCKER_IMAGE) /bin/bash

.PHONY: docker-remove-shell-image
docker-remove-shell-image: ## Removes all docker shell image
	@echo "docker-remove-shell-image retained for backward compatibility, but is a no-op; docker-shell now uses build image"

.PHONY: clean
clean: ## Remove build artifacts. Does not purge docker build envs. Use dockerRemoveEnv for that.
	@echo "Cleaning up old build artifacts"
	-rm -rf android/build $(DEBUG_APK) $(RELEASE_AAB) $(RELEASE_TV_AAB) $(LIBTAILSCALE_AAR) android/libs *.apk *.aab
	@echo "Cleaning cached toolchain"
	-rm -rf $(HOME)/.cache/tailscale-go{,.extracted}
	-pkill -f gradle
	-rm tailscale.version

.PHONY: help
help: ## Show this help
	@echo "\nSpecify a command. The choices are:\n"
	@grep -hE '^[0-9a-zA-Z_-]+:.*?## .*$$' ${MAKEFILE_LIST} | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[0;36m%-20s\033[m %s\n", $$1, $$2}'
	@echo ""

.DEFAULT_GOAL := help
