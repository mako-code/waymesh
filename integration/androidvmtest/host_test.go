// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

func TestSmokeRegistration(t *testing.T) {
	e := androidEnv{pendingLogout: new(atomic.Pointer[logoutExpectation])}
	phone := key.NewNode().Public()
	check := func(req tailcfg.RegisterRequest, want int) {
		t.Helper()
		body, err := json.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(http.MethodPost, "/machine/register", bytes.NewReader(body))
		got, _, _ := e.checkRegistration(r)
		if got != want {
			t.Fatalf("registration status %d, want %d", got, want)
		}
		remaining, err := io.ReadAll(r.Body)
		if err != nil || !bytes.Equal(remaining, body) {
			t.Fatal("testcontrol did not receive the original registration")
		}
	}
	req := tailcfg.RegisterRequest{NodeKey: phone}
	check(req, http.StatusForbidden)
	req.Auth = &tailcfg.RegisterResponseAuth{AuthKey: "wrong"}
	check(req, http.StatusForbidden)
	req.Auth.AuthKey = authKey
	check(req, 0)

	expiry := time.Now().Add(-time.Hour)
	req = tailcfg.RegisterRequest{NodeKey: phone, Expiry: expiry}
	check(req, http.StatusForbidden)
	e.pendingLogout.Store(&logoutExpectation{phone: phone})
	check(tailcfg.RegisterRequest{NodeKey: phone}, http.StatusForbidden)
	check(tailcfg.RegisterRequest{NodeKey: phone, Expiry: time.Now().Add(time.Hour)}, http.StatusForbidden)
	check(tailcfg.RegisterRequest{NodeKey: key.NewNode().Public(), Expiry: expiry}, http.StatusForbidden)
	check(req, 0)
	e.pendingLogout.Store(nil)
	check(req, http.StatusForbidden)
	e.pendingLogout.Store(&logoutExpectation{phone: phone})
	check(req, 0)
	check(req, 0) // The first request can time out before the server replies.
	check(req, http.StatusForbidden)
}

func TestVPNConnected(t *testing.T) {
	for _, tc := range []struct {
		dump string
		want bool
	}{
		{"NetworkAgentInfo{network{104} ni{VPN CONNECTED extra: }}", true},
		{"NetworkAgentInfo{ ni{[type: VPN[], state: CONNECTED/CONNECTED, reason: agentConnect", true},
		{"NetworkAgentInfo{ ni{[type: WIFI[], state: CONNECTED/CONNECTED, reason: (unspecified)", false},
		{"NetworkAgentInfo{ ni{[type: VPN[], state: DISCONNECTED/DISCONNECTED, reason: null", false},
		{"NetworkAgentInfo{network{104} ni{VPN CONNECTING extra: }}", false},
	} {
		if got := vpnConnected(tc.dump); got != tc.want {
			t.Errorf("vpnConnected(%q) = %t, want %t", tc.dump, got, tc.want)
		}
	}
}

func TestEmulatorTarget(t *testing.T) {
	const serial = "emulator-5554"
	for _, tt := range []struct {
		name                string
		suite               androidSuite
		serial, apk, target string
		ok                  bool
	}{
		{"debug smoke", smokeSuite, serial, debugPackage, debugPackage, true},
		{"release smoke", smokeSuite, serial, releasePackage, releasePackage, true},
		{"auth key", authKeySuite, serial, debugPackage, debugPackage, true},
		{"no serial", smokeSuite, "", debugPackage, debugPackage, false},
		{"blank serial", authKeySuite, " ", debugPackage, debugPackage, false},
		{"wrong release opt-in", smokeSuite, serial, debugPackage, releasePackage, false},
		{"missing release opt-in", smokeSuite, serial, releasePackage, debugPackage, false},
		{"unrelated APK", smokeSuite, serial, "example.app", debugPackage, false},
		{"release auth key", authKeySuite, serial, releasePackage, releasePackage, false},
	} {
		if err := tt.suite.checkTarget(tt.serial, tt.apk, tt.target); (err == nil) != tt.ok {
			t.Errorf("%s: checkTarget returned %v, want success=%v", tt.name, err, tt.ok)
		}
	}
}

// Run the real suite's setup in a subprocess so both Fatal and an accidental
// Skip are observable. Only the matching APK may reach the emulator checks.
func TestExplicitAndroidRunRejectsInvalidSetup(t *testing.T) {
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("requires a POSIX shell")
	}
	root := t.TempDir()
	t.Setenv("ANDROID_HOME", root)
	t.Setenv("ANDROID_NDK_HOME", "")
	t.Setenv("ANDROID_CC", "")
	t.Setenv("WAYMESH_SMOKE_RELEASE", "0")
	tools := filepath.Join(root, "build-tools", "34.0.0")
	if err := os.MkdirAll(tools, 0700); err != nil {
		t.Fatal(err)
	}
	const device = `printf '%s\n' "$*" >> "$ANDROID_HOME/adb.log"
case "$*" in
    "-s emulator-5554 wait-for-device") ;;
    "-s emulator-5554 shell getprop ro.boot.qemu"|"-s emulator-5554 shell getprop ro.kernel.qemu") echo "$IS_EMULATOR" ;;
    "-s emulator-5554 shell getprop sys.boot_completed") echo "$BOOTED" ;;
    "-s emulator-5554 shell pm path android") echo "$FRAMEWORK" ;;
    "-s emulator-5554 shell cmd activity get-current-user") echo "$CURRENT_USER" ;;
    "-s emulator-5554 shell cmd activity get-started-user-state 0") echo "$OWNER_STATE" ;;
    "-s emulator-5554 shell cmd user list -v") printf '%s\n' "$USERS" ;;
    *) exit 1 ;;
esac`
	for path, script := range map[string]string{
		filepath.Join(tools, "aapt2"): `cat "$3"`, // The test APK contains just its package name.
		filepath.Join(root, "adb"):    device,
	} {
		if err := os.WriteFile(path, []byte("#!/bin/sh\n"+script+"\n"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	apk := filepath.Join(root, "app.apk")
	run := func(adb, pkg, want string) {
		t.Helper()
		if err := os.WriteFile(apk, []byte(pkg), 0600); err != nil {
			t.Fatal(err)
		}
		cmd := exec.CommandContext(t.Context(), os.Args[0], "-test.run=^TestAndroidAuthKeyLogin$",
			"-android.apk="+apk, "-android.serial=emulator-5554", "-android.adb="+filepath.Join(root, adb))
		if out, err := cmd.CombinedOutput(); err == nil || !strings.Contains(string(out), want) {
			t.Fatalf("%s (%s): expected failure containing %q, got %v\n%s", adb, pkg, want, err, out)
		}
	}
	run("missing-adb", releasePackage, "adb not found")
	run("adb", releasePackage, "does not match")
	log := filepath.Join(root, "adb.log")
	if _, err := os.Stat(log); !os.IsNotExist(err) {
		t.Fatalf("adb ran before setup was validated or log check failed: %v", err)
	}
	t.Setenv("IS_EMULATOR", "0")
	run("adb", debugPackage, `refusing to install or clear apps on "emulator-5554": not an emulator`)
	const checks = `-s emulator-5554 wait-for-device
-s emulator-5554 shell getprop ro.boot.qemu
-s emulator-5554 shell getprop ro.kernel.qemu
`
	if got, err := os.ReadFile(log); err != nil || string(got) != checks {
		t.Fatalf("expected only emulator checks, got %q (err=%v)", got, err)
	}
	t.Setenv("IS_EMULATOR", "1")
	t.Setenv("BOOTED", "0")
	run("adb", debugPackage, "still booting")
	t.Setenv("BOOTED", "1")
	t.Setenv("FRAMEWORK", "Error: package manager is not ready")
	run("adb", debugPackage, "still booting")
	t.Setenv("FRAMEWORK", "package:/system/framework/framework-res.apk")
	t.Setenv("CURRENT_USER", "10")
	run("adb", debugPackage, `expected user 0, got "10"`)
	t.Setenv("CURRENT_USER", "0")
	t.Setenv("OWNER_STATE", "RUNNING_LOCKED")
	run("adb", debugPackage, "user 0 is not unlocked")
	t.Setenv("OWNER_STATE", "RUNNING_UNLOCKED\nError: unavailable")
	run("adb", debugPackage, "user 0 is not unlocked")
	t.Setenv("OWNER_STATE", "RUNNING_UNLOCKED")
	t.Setenv("USERS", "2 users:\n\n"+ownerRow+"\n1: id=10, name=Work, type=profile.MANAGED, flags=MANAGED_PROFILE (parentId=0)")
	run("adb", debugPackage, "single-user emulator")
}

const ownerRow = "0: id=0, name=Owner, type=full.SYSTEM, flags=ADMIN|INITIALIZED|FULL|SYSTEM (running) (current)"

func TestSingleUserEmulator(t *testing.T) {
	const legacy = "Users:\n\tUserInfo{0:Owner:13} running\n"
	const two = "2 users:\n\n" + ownerRow + "\n"
	const communal = "1: id=10, name=null, type=profile.COMMUNAL, flags=INITIALIZED|PROFILE (running)"
	for _, tt := range []struct {
		name, list string
		ok         bool
	}{
		{"Android 8", legacy, true},
		{"Android 8 secondary", legacy + "\tUserInfo{10:Guest:14}\n", false},
		{"Android 12", "1 users:\n\n0: id=0, name=Owner, flags=PRIMARY|ADMIN (running) (current)", true},
		{"Android 13", "1 users:\n\n" + ownerRow + "\n", true},
		{"Android 17 communal", strings.ReplaceAll(two+communal, "\n", "\r\n"), true},
		{"supervising", two + "1: id=12, name=null, type=profile.SUPERVISING, flags=PROFILE", true},
		{"secondary", two + "1: id=10, name=Guest, type=full.SECONDARY, flags=FULL", false},
		{"private", two + "1: id=11, name=Private, type=profile.PRIVATE, flags=PROFILE", false},
		{"misleading name", two + "1: id=10, name=null, type=profile.COMMUNAL, flags=PROFILE, type=profile.MANAGED, flags=PROFILE", false},
		{"truncated", two, false},
		{"no owner", "1 users:\n\n" + communal, false},
		{"unavailable", "Error: couldn't get users", false},
	} {
		if got := singleUserEmulator(tt.list); got != tt.ok {
			t.Errorf("%s: singleUserEmulator = %t, want %t", tt.name, got, tt.ok)
		}
	}
}

func TestEmulatorAppCommandsAreOwnerOnly(t *testing.T) {
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("requires a POSIX shell")
	}
	path := filepath.Join(t.TempDir(), "adb")
	const stub = `#!/bin/sh
printf '%s\n' "$*" >> "$0.log"
`
	if err := os.WriteFile(path, []byte(stub), 0700); err != nil {
		t.Fatal(err)
	}
	adb := adbRunner{path: path, serial: "emulator-5554"}
	t.Run("install and clear", func(t *testing.T) {
		adb.installTestApps(t, "app.apk", "probe.apk")
		adb.clearApp(t)
	})
	want := `-s emulator-5554 install --user 0 -r -t app.apk
-s emulator-5554 install --user 0 -r -t probe.apk
-s emulator-5554 shell am force-stop --user 0 ` + androidPackage + `
-s emulator-5554 shell pm clear --user 0 ` + androidPackage + `
-s emulator-5554 shell am force-stop --user 0 ` + androidPackage + `
-s emulator-5554 uninstall --user 0 ` + probePackage + "\n"
	if got, err := os.ReadFile(path + ".log"); err != nil || string(got) != want {
		t.Errorf("adb commands including cleanup (%v):\n%s\nwant:\n%s", err, got, want)
	}
}

func TestEmulatorProperties(t *testing.T) {
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("requires a POSIX shell")
	}
	// Accept only property reads pinned to the named target. No device is involved.
	path := filepath.Join(t.TempDir(), "properties")
	const stub = `#!/bin/sh
case "$*" in
    "-s emulator-5554 shell getprop ro.boot.qemu") echo "$BOOT_QEMU" ;;
    "-s emulator-5554 shell getprop ro.kernel.qemu") echo "$KERNEL_QEMU" ;;
    *) exit 1 ;;
esac
`
	if err := os.WriteFile(path, []byte(stub), 0700); err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		boot, kernel string
		emulator     bool
	}{
		{"1", "", true},
		{"", "1", true},
		{"", "", false},
		{"0", "0", false},
	} {
		t.Setenv("BOOT_QEMU", tt.boot)
		t.Setenv("KERNEL_QEMU", tt.kernel)
		if got := isTestEmulator(t, adbRunner{path: path, serial: "emulator-5554"}); got != tt.emulator {
			t.Errorf("boot=%q kernel=%q: emulator=%v, want %v", tt.boot, tt.kernel, got, tt.emulator)
		}
	}
}

func TestPollUIRechecksANRFocus(t *testing.T) {
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("requires a POSIX shell")
	}
	// Android can dismiss a dialog after uiautomator has captured its buttons.
	// Only the third dump still has a focused ANR. Accept its Close app tap
	// and only then return a screen to the ordinary UI callback.
	path := filepath.Join(t.TempDir(), "adb")
	t.Setenv("SYSTEM_UI", systemUIANRDump)
	t.Setenv("LAUNCHER", strings.Replace(systemUIANRDump, "System UI", "Pixel Launcher", 1))
	const stub = `#!/bin/sh
case "$*" in
    "-s emulator-5554 shell rm -f "*) ;;
    "-s emulator-5554 shell uiautomator dump "*) echo "UI hierchary dumped to: test" ;;
    "-s emulator-5554 exec-out cat "*)
        if [ -f "$0.closed" ]; then
            echo '<hierarchy><node package="com.android.vpndialogs"/></hierarchy>'
        elif [ -f "$0.waymesh" ]; then
            echo "$LAUNCHER"
        else
            echo "$SYSTEM_UI"
        fi ;;
    "-s emulator-5554 shell getprop ro.boot.qemu") echo 1 ;;
    "-s emulator-5554 shell dumpsys window")
        echo "WINDOW MANAGER LAST ANR (dumpsys window lastanr)"
        echo "  mCurrentFocus=Window{203 u0 Application Not Responding: com.google.android.apps.nexuslauncher}"
        echo "WINDOW MANAGER POLICY STATE (dumpsys window policy)"
        if [ ! -f "$0.waymesh" ]; then
            touch "$0.waymesh"
            echo "  mCurrentFocus=Window{102 u0 app.waymesh.android/com.tailscale.ipn.MainActivity}"
        elif [ ! -f "$0.consent" ]; then
            touch "$0.consent"
            echo "  mCurrentFocus=Window{304 u0 com.android.vpndialogs/.ConfirmDialog}"
        else
            touch "$0.focused"
            echo "  mCurrentFocus=Window{405 u0 Application Not Responding: com.google.android.apps.nexuslauncher}"
        fi ;;
    "-s emulator-5554 shell input tap 540 965") [ -f "$0.focused" ] && touch "$0.closed" ;;
    *) exit 1 ;;
esac
`
	if err := os.WriteFile(path, []byte(stub), 0700); err != nil {
		t.Fatal(err)
	}
	const serial = "emulator-5554"
	r := &anrRecovery{serial: serial}
	pollUIFor(t, adbRunner{path: path, serial: serial, recovery: r}, "VPN consent", 5*time.Second, func(s uiScreen) bool {
		if s.pkg() != vpnDialogsPackage {
			t.Fatalf("ordinary UI action on stale %q dump", s.pkg())
		}
		return true
	})
	if r.systemUI != 0 || !r.launcherClosed {
		t.Fatalf("expected only a launcher recovery: %+v", r)
	}
}

func TestThemeChangeWaitsForActivityRecreation(t *testing.T) {
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("requires a POSIX shell")
	}
	// The system window can be gone by the time a BACK key reaches Android.
	// Reject all input, and show the same labels first in Android, then in the app.
	path := filepath.Join(t.TempDir(), "adb")
	t.Setenv("TARGET_PACKAGE", androidPackage)
	const stub = `#!/bin/sh
case "$*" in
    "-s emulator-5554 shell rm -f "*) ;;
    "-s emulator-5554 shell uiautomator dump "*) echo "UI hierchary dumped to: test" ;;
    "-s emulator-5554 exec-out cat "*)
        pkg=android
        if [ -f "$0.seen" ]; then pkg=$TARGET_PACKAGE; fi
        echo "$pkg" > "$0.seen"
        printf '<hierarchy><node package="%s" text="Devices" bounds="[0,0][1,1]"/><node text="Connected" bounds="[1,0][2,1]"/></hierarchy>' "$pkg" ;;
    "-s emulator-5554 exec-out screencap -p")
        cat "$0.seen" >> "$0.shots"
        cat "$0.png" ;;
    *) exit 1 ;;
esac
`
	if err := os.WriteFile(path, []byte(stub), 0700); err != nil {
		t.Fatal(err)
	}
	img := image.NewNRGBA(image.Rect(0, 0, 2, 1))
	img.SetNRGBA(0, 0, darkTheme.background)
	img.SetNRGBA(1, 0, darkTheme.surface)
	var data bytes.Buffer
	if err := png.Encode(&data, img); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path+".png", data.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	e := &androidEnv{adb: adbRunner{path: path, serial: "emulator-5554"}}
	waitForThemeColors(t, e, "main", withText("Devices"), withText("Connected"), darkTheme)
	if got, err := os.ReadFile(path + ".shots"); err != nil || string(got) != androidPackage+"\n" {
		t.Fatalf("screens sampled: %q, %v", got, err)
	}
}

func TestTaildropActivities(t *testing.T) {
	record := func(component, state string) string {
		return fmt.Sprintf(`  * Hist  #0: ActivityRecord{abcd u0 %s t123}
      Intent { cmp=%s }
      state=%s stopped=false finishing=false
`, component, component, state)
	}
	home := record("example/.Home", "RESUMED")
	share := record(shareActivity, "RESUMED")
	for _, tt := range []struct {
		name, dump, front string
		shareOpen         bool
	}{
		{"API 33 share", strings.Replace(share, shareActivity+" t123", shareActivity+"} t123", 1), "Intent { cmp=" + shareActivity + " }", true},
		{"different component", record(shareActivity+"Other", "STOPPED"), "", false},
		{"still sharing", share, "Intent { cmp=" + shareActivity + " }", true},
		{"only stopped", home + record(shareActivity, "STOPPED"), "Intent { cmp=example/.Home }", true},
		{"exited", home, "Intent { cmp=example/.Home }", false},
		{"transition", record(shareActivity, "PAUSING"), "", true},
		{"no history", "Intent { cmp=example/.Home }\nstate=RESUMED stopped=false", "", false},
	} {
		front, open := taildropActivities(tt.dump)
		if front != tt.front || open != tt.shareOpen {
			t.Errorf("%s: got (%q, %v), want (%q, %v)", tt.name, front, open, tt.front, tt.shareOpen)
		}
	}
}

func TestOpenedTaildropTarget(t *testing.T) {
	const name = "taildrop-receive-123.bin"
	const dir = "content://com.android.externalstorage.documents/tree/primary%3ADocuments/document/primary%3ADocuments"
	const file = "Intent { act=android.intent.action.VIEW dat=" + dir + "%2F" + name + " typ=application/octet-stream cmp=viewer/.Open }"
	const folder = "Intent { act=android.intent.action.VIEW dat=" + dir + " typ=vnd.android.document/directory cmp=com.android.documentsui/.files.FilesActivity }"
	for _, tt := range []struct {
		intent string
		want   bool
	}{
		{file, true},
		{folder, true},
		{strings.Replace(folder, "/document/primary%3ADocuments", "", 1), true},
		{strings.Replace(file, name, name+".other", 1), false},
		{strings.ReplaceAll(file, "Documents", "Download"), false},
		{strings.ReplaceAll(folder, "Documents", "Download"), false},
		{strings.Replace(folder, "vnd.android.document/directory", "application/octet-stream", 1), false},
		{strings.Replace(file, "VIEW", "SEND", 1), false},
		{strings.Replace(file, "viewer/.Open", "android/.ResolverActivity", 1), false},
		{strings.Replace(file, "viewer/.Open", mainActivity, 1), false},
		{"", false},
	} {
		if got := openedTaildropTarget(tt.intent, name); got != tt.want {
			t.Errorf("openedTaildropTarget(%q) = %v, want %v", tt.intent, got, tt.want)
		}
	}
}
