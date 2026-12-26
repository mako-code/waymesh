// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"bufio"
	"context"
	"crypto/tls"
	_ "embed"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/derp/derpserver"
	_ "tailscale.com/feature/taildrop"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/nettype"
)

//go:embed testdata/NetprobeReceiver.kt
var netprobeReceiverKotlin []byte

//go:embed testdata/ShareFileActivity.kt
var shareFileActivityKotlin []byte

//go:embed testdata/FilesProvider.kt
var filesProviderKotlin []byte

//go:embed testdata/LoginPageActivity.kt
var loginPageActivityKotlin []byte

var (
	adbPath       = flag.String("android.adb", "adb", "path to adb")
	apkPath       = flag.String("android.apk", os.Getenv("TAILSCALE_ANDROID_APK"), "path to Tailscale Android APK")
	adbSerial     = flag.String("android.serial", os.Getenv("ANDROID_SERIAL"), "required adb serial of a disposable emulator")
	androidGOARCH = flag.String("android.goarch", envDefault("TAILSCALE_ANDROID_GOARCH", runtime.GOARCH), "GOARCH for adb-pushed Android test binaries")
	emulatorHost  = flag.String("android.emulator-host", "10.0.2.2", "host address reachable from the Android emulator")
	derpHost      = flag.String("android.derp-host", os.Getenv("TAILSCALE_ANDROID_DERP_HOST"), "DERP/STUN host reachable from both Android and the in-test tsnet peer")
	waitTimeout   = flag.Duration("android.wait", 2*time.Minute, "time to wait for Android to register with testcontrol")
)

const (
	releasePackage = "app.waymesh.android"
	debugPackage   = releasePackage + ".debug"
)

// Clearing the production package requires both an explicit opt-in and a matching APK.
var (
	androidPackage = func() string {
		if os.Getenv("WAYMESH_SMOKE_RELEASE") == "1" {
			return releasePackage
		}
		return debugPackage
	}()
	mainActivity = androidPackage + "/com.tailscale.ipn.MainActivity"
)

const (
	probePackage      = "com.tailscale.ipn.integrationprobe"
	probeReceiver     = probePackage + "/.NetprobeReceiver"
	loginAction       = "app.waymesh.android.integration.LOGIN"
	authKey           = "tskey-integration-android"
	debugKeystorePass = "android"
	wantBody          = "hello-from-tsnet-android-integration"
	peerHostname      = "tsnetpeer"
)

func TestAndroidAuthKeyLogin(t *testing.T) {
	e := newAndroidEnv(t, authKeySuite)
	e.loginWithDebugBroadcast(t)
	e.checkPeerTraffic(t)
}

type androidEnv struct {
	// Optional one-shot handler scoped to a specific navigation flow.
	dismissDialog func(uiScreen) (uiNode, bool)
	adb           adbRunner
	loginMarker   string
	control       *testcontrol.Server
	pendingLogout *atomic.Pointer[logoutExpectation]
	controlURL    string
	peer          *tsnet.Server
	peerIP        netip.Addr
	derpMap       *tailcfg.DERPMap
}

type androidSuite int

const (
	authKeySuite androidSuite = iota
	smokeSuite
)

func (suite androidSuite) checkTarget(serial, apkPackage, expectedPackage string) error {
	if strings.TrimSpace(serial) == "" {
		return fmt.Errorf("set -android.serial or ANDROID_SERIAL to a disposable emulator; the tests clear app data")
	}
	if apkPackage != expectedPackage {
		return fmt.Errorf("APK package %q does not match %q selected by WAYMESH_SMOKE_RELEASE", apkPackage, expectedPackage)
	}
	if suite == authKeySuite && apkPackage != debugPackage {
		return fmt.Errorf("TestAndroidAuthKeyLogin requires a debug APK (%s)", debugPackage)
	}
	return nil
}

var (
	legacyOwner   = regexp.MustCompile(`^Users:\s+UserInfo\{0:.*:[0-9a-f]+\} running$`)
	verboseOwner  = regexp.MustCompile(`^0: id=0, name=.*, flags=[^,]+$`)
	systemProfile = regexp.MustCompile(`^[1-9]\d*: id=[1-9]\d*, name=.*, type=profile\.(COMMUNAL|SUPERVISING), flags=[^,]+$`)
)

// Android 8 ignores -v. Newer releases identify system profiles by type.
// Check the count too, so a truncated list can't hide another user.
func singleUserEmulator(list string) bool {
	list = strings.ReplaceAll(strings.TrimSpace(list), "\r\n", "\n")
	if legacyOwner.MatchString(list) {
		return true
	}
	header, body, ok := strings.Cut(list, "\n\n")
	users := strings.Split(body, "\n")
	if !ok || header != fmt.Sprintf("%d users:", len(users)) || !verboseOwner.MatchString(users[0]) {
		return false
	}
	for _, row := range users[1:] {
		if !systemProfile.MatchString(row) {
			return false
		}
	}
	return true
}

func newAndroidEnv(t *testing.T, suite androidSuite) *androidEnv {
	t.Helper()
	if runtime.GOOS != "linux" && runtime.GOOS != "darwin" {
		t.Skip("Android integration tests run on Linux and macOS")
	}
	if *apkPath == "" {
		t.Skip("set --android.apk or TAILSCALE_ANDROID_APK to run")
	}
	if _, err := exec.LookPath(*adbPath); err != nil {
		t.Fatalf("adb not found for requested Android test: %v", err)
	}

	// Verify the exact file we install, even if a concurrent build replaces the original.
	apk := filepath.Join(t.TempDir(), "app.apk")
	if err := copyFile(apk, *apkPath, 0600); err != nil {
		t.Fatal(err)
	}
	pkg, err := exec.CommandContext(t.Context(), androidBuildTool(t, "aapt2"), "dump", "packagename", apk).Output()
	if err != nil {
		t.Fatalf("reading package from %s: %v", *apkPath, err)
	}
	adb := adbRunner{path: *adbPath, serial: *adbSerial}
	if err := suite.checkTarget(adb.serial, strings.TrimSpace(string(pkg)), androidPackage); err != nil {
		t.Fatal(err)
	}
	if suite == smokeSuite {
		requireNoDebugPolicies(t, apk)
	}
	adb.run(t, "wait-for-device")
	if !isTestEmulator(t, adb) {
		t.Fatalf("refusing to install or clear apps on %q: not an emulator", adb.serial)
	}
	// Direct go test runs bypass the launcher's readiness checks. pm clear
	// and am start may target different users outside the owner profile.
	if strings.TrimSpace(adb.shellOutput(t, "getprop", "sys.boot_completed")) != "1" ||
		!strings.HasPrefix(adb.shellOutput(t, "pm", "path", "android"), "package:/") {
		t.Fatalf("emulator %q is still booting", adb.serial)
	}
	if user := strings.TrimSpace(adb.shellOutput(t, "cmd", "activity", "get-current-user")); user != "0" {
		t.Fatalf("refusing to install or clear apps on %q: expected user 0, got %q", adb.serial, user)
	}
	if state := strings.TrimSpace(adb.shellOutput(t, "cmd", "activity", "get-started-user-state", "0")); state != "RUNNING_UNLOCKED" {
		t.Fatalf("emulator %q user 0 is not unlocked (state %q)", adb.serial, state)
	}
	// Even a user-scoped replacement updates the APK shared by other users.
	if !singleUserEmulator(adb.shellOutput(t, "cmd", "user", "list", "-v")) {
		t.Fatalf("refusing to install or clear apps on %q: use a disposable single-user emulator (check cmd user list -v)", adb.serial)
	}
	if suite == smokeSuite {
		// A system dialog can recur several UI waits after startup.
		adb.recovery = &anrRecovery{serial: adb.serial}
	}

	advertisedDERPHost := *derpHost
	if advertisedDERPHost == "" {
		advertisedDERPHost = nonLoopbackIPv4(t)
	}
	t.Logf("test DERP/STUN host: %s", advertisedDERPHost)
	derpMap := runDERPAndSTUN(t, advertisedDERPHost)
	control := &testcontrol.Server{
		Logf:      logger.WithPrefix(t.Logf, "testcontrol: "),
		DERPMap:   derpMap,
		AllOnline: true,
		// Taildrop only sends between a user's own devices, so every node gets the same user.
		AllNodesSameUser: true,
		MagicDNSDomain:   magicDNSDomain,
	}
	e := &androidEnv{adb: adb, control: control, derpMap: derpMap}
	if suite == smokeSuite {
		e.pendingLogout = new(atomic.Pointer[logoutExpectation])
		control.MaybeRejectRequest = e.checkRegistration
	} else {
		control.RequireAuthKey = authKey
	}
	// Exercise the emulator-to-host route independently of VPN registration.
	mux := http.NewServeMux()
	mux.HandleFunc("/waymesh-ready", func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprint(w, "ready")
	})
	mux.Handle("/", control)
	controlServer := httptest.NewServer(mux)
	t.Cleanup(controlServer.Close)

	controlURL := rewriteHost(t, controlServer.URL, *emulatorHost)
	if suite == smokeSuite {
		// The smoke test deliberately cuts off the emulator's LAN (10.0.2.2).
		// Keep the long-lived control connection outside that fault domain.
		// Only forward this server. LAN probes and peer traffic stay on Android.
		port := fmt.Sprintf("tcp:%d", controlServer.Listener.Addr().(*net.TCPAddr).Port)
		adb.run(t, "reverse", "--no-rebind", port, port)
		t.Cleanup(func() { adb.runAllowError(t, "reverse", "--remove", port) })
		controlURL = controlServer.URL
	}
	control.ExplicitBaseURL = controlURL
	t.Logf("test control URL for Android: %s", controlURL)

	peer := &tsnet.Server{
		Dir:        t.TempDir(),
		ControlURL: controlServer.URL,
		AuthKey:    authKey,
		Hostname:   peerHostname,
		Ephemeral:  true,
		Logf:       logger.WithPrefix(t.Logf, "tsnet: "),
		Store:      new(mem.Store),
	}
	t.Cleanup(func() { peer.Close() })

	upCtx, cancelUp := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancelUp()
	status, err := peer.Up(upCtx)
	if err != nil {
		t.Fatalf("tsnet peer Up: %v", err)
	}
	if len(status.TailscaleIPs) == 0 {
		t.Fatalf("tsnet peer has no TailscaleIPs")
	}
	peerIP := status.TailscaleIPs[0]
	t.Logf("tsnet peer up at %v", peerIP)

	peerLn, err := peer.Listen("tcp", ":80")
	if err != nil {
		t.Fatalf("tsnet peer Listen :80: %v", err)
	}
	t.Cleanup(func() { peerLn.Close() })
	go http.Serve(peerLn, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, wantBody)
	}))

	probePath := buildAndroidProbe(t)
	probeAPKPath := buildProbeAPK(t, probePath)
	adb.installTestApps(t, apk, probeAPKPath)
	e.controlURL, e.peer, e.peerIP = controlURL, peer, peerIP
	return e
}

func (adb adbRunner) installTestApps(t *testing.T, apk, probeAPKPath string) {
	t.Helper()
	adb.run(t, "install", "--user", "0", "-r", "-t", apk)
	adb.run(t, "install", "--user", "0", "-r", "-t", probeAPKPath)
	t.Cleanup(func() { adb.runAllowError(t, "uninstall", "--user", "0", probePackage) })
	t.Cleanup(func() { adb.runAllowError(t, "shell", "am", "force-stop", "--user", "0", androidPackage) })
}

func (adb adbRunner) clearApp(t *testing.T) {
	t.Helper()
	adb.shell(t, "am", "force-stop", "--user", "0", androidPackage)
	adb.shell(t, "pm", "clear", "--user", "0", androidPackage)
}

// startAuthenticatedPeer starts an additional peer on the primary peer's control server.
func (e *androidEnv) startAuthenticatedPeer(t *testing.T, hostname, label string) *tsnet.Server {
	t.Helper()
	s := &tsnet.Server{
		Dir:        t.TempDir(),
		ControlURL: e.peer.ControlURL,
		AuthKey:    authKey,
		Hostname:   hostname,
		Ephemeral:  true,
		Logf:       logger.WithPrefix(t.Logf, strings.ToLower(label)+" tsnet: "),
		Store:      new(mem.Store),
	}
	t.Cleanup(func() { s.Close() })

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := s.Up(ctx); err != nil {
		t.Fatalf("%s tsnet peer Up: %v", label, err)
	}
	return s
}

func (e *androidEnv) loginWithDebugBroadcast(t *testing.T) {
	t.Helper()
	e.adb.clearApp(t)
	// Clear data before granting VPN access. Boot completion alone does not
	// guarantee that the emulator can reach the test server.
	e.adb.shell(t, "appops", "set", androidPackage, "ACTIVATE_VPN", "allow")
	e.waitForProbeBody(t, e.controlURL+"/waymesh-ready", "ready")

	// A reused emulator can still contain a previous login's VPN events.
	e.loginMarker = fmt.Sprintf("login-%d", time.Now().UnixNano())
	if _, err := e.adb.outputWithin(5*time.Second, "shell", "log", "-t", "WaymeshLogin", e.loginMarker); err != nil {
		e.loginMarker = ""
	}
	out := e.adb.shellOutput(t,
		"am", "broadcast",
		"-a", loginAction,
		"-n", androidPackage+"/com.tailscale.ipn.IntegrationLoginReceiver",
		"--include-stopped-packages",
		"--es", "control_url", e.controlURL,
		"--es", "auth_key", authKey,
	)

	if !strings.Contains(out, "Broadcast completed: result=-1") {
		t.Fatalf("debug login worker was not acknowledged: %s", out)
	}
	waitForNodeCount(t, e.control, 2)
}

func (e *androidEnv) resetApp(t *testing.T) {
	t.Helper()
	e.adb.shell(t, "appops", "set", androidPackage, "ACTIVATE_VPN", "default")
	e.adb.clearApp(t)
	if out, err := e.adb.runOutputAllowError("shell", "pm", "revoke", androidPackage, "android.permission.POST_NOTIFICATIONS"); err != nil {
		t.Logf("pm revoke POST_NOTIFICATIONS: %v\n%s", err, out)
	}
	if out := e.adb.shellOutput(t, "dumpsys", "package", androidPackage); strings.Contains(out, "android.permission.POST_NOTIFICATIONS: granted=true") {
		t.Fatalf("%s still has POST_NOTIFICATIONS after pm revoke", androidPackage)
	}
}

func (e *androidEnv) checkPeerTraffic(t *testing.T) {
	t.Helper()
	e.waitForVPN(t)
	got := e.probe(t, fmt.Sprintf("http://%s/", e.peerIP))
	if !strings.Contains(got, "exit=0\n") {
		t.Fatalf("Android probe failed: %q", got)
	}
	if !strings.Contains(got, "status=200\n") {
		t.Fatalf("Android probe status is not OK: %q", got)
	}
	if !strings.Contains(got, "body="+wantBody+"\n") {
		t.Fatalf("Android probe body does not contain %q: %q", wantBody, got)
	}
}

func vpnConnected(dump string) bool {
	// Android 8 prints the detailed NetworkInfo state instead of the short form.
	return strings.Contains(dump, "{VPN CONNECTED ") ||
		strings.Contains(dump, "ni{[type: VPN[], state: CONNECTED/CONNECTED,")
}

// waitForVPN waits until Android has connected the app's tunnel. The app registers with the
// control server first, and connecting the tunnel closes the sockets that other apps have open.
func (e *androidEnv) waitForVPN(t *testing.T) {
	t.Helper()
	var reads, failures int
	var lastErr error
	for deadline := time.Now().Add(*waitTimeout); time.Now().Before(deadline); time.Sleep(500 * time.Millisecond) {
		// A stuck dumpsys must not consume the whole connection deadline.
		out, err := e.adb.outputWithin(min(5*time.Second, time.Until(deadline)), "shell", "dumpsys", "connectivity")
		if err != nil {
			failures++
			lastErr = err
			continue
		}
		reads++
		if vpnConnected(out) {
			return
		}
	}
	if e.loginMarker != "" {
		// Report only fixed markers. Logcat can contain account and server details.
		out, err := e.adb.outputWithin(5*time.Second, "logcat", "-d", "-s", "WaymeshLogin:I", "IntegrationLoginWorker:E", "Vpn:I")
		if _, log, ok := strings.Cut(out, e.loginMarker); err == nil && ok {
			t.Logf("Android login events: login error=%t, start rejected=%t, VPN established=%t",
				strings.Contains(log, "Login failed:"), strings.Contains(log, "VPN start rejected"),
				strings.Contains(log, "Established by "+androidPackage+" on "))
		}
	}
	t.Fatalf("Android did not report a connected VPN within %v (%d connectivity reads, %d errors, last error: %v)", *waitTimeout, reads, failures, lastErr)
}

func (e *androidEnv) probe(t *testing.T, rawURL string) string {
	t.Helper()
	probeResultPath := "files/result"
	e.adb.shell(t, "run-as", probePackage, "mkdir", "-p", "files")

	t.Logf("running Android netprobe against %s", rawURL)
	e.adb.shell(t, "run-as", probePackage, "rm", "-f", probeResultPath)
	// The device shell would treat an IPv6 URL's brackets as a glob.
	e.adb.shell(t,
		"am", "broadcast",
		"-n", probeReceiver,
		"--es", "url", "'"+rawURL+"'",
	)
	return waitForProbeResult(t, e.adb, probeResultPath)
}

func (e *androidEnv) waitForProbeBody(t *testing.T, rawURL, want string) {
	t.Helper()
	var got string
	for deadline := time.Now().Add(*waitTimeout); time.Now().Before(deadline); time.Sleep(time.Second) {
		if got = e.probe(t, rawURL); strings.Contains(got, "body="+want+"\n") {
			return
		}
	}
	addrs, _ := e.adb.runOutputAllowError("shell", "ip", "addr")
	routes, _ := e.adb.runOutputAllowError("shell", "ip -4 rule; ip -4 route show table all | grep tun; ip -6 route show table all | grep tun")
	t.Fatalf("GET %s never returned %q; last probe result %q; device addresses:\n%s\nrules and VPN routes:\n%s", rawURL, want, got, addrs, routes)
}

func (e *androidEnv) peerClient(t *testing.T) *local.Client {
	t.Helper()
	lc, err := e.peer.LocalClient()
	if err != nil {
		t.Fatalf("tsnet peer LocalClient: %v", err)
	}
	return lc
}

// replyHTTP replies before returning, since netstack drops a routed address once a handler returns.
func replyHTTP(c net.Conn, body string) {
	defer c.Close()
	req, err := http.ReadRequest(bufio.NewReader(c))
	if err != nil {
		return
	}
	res := &http.Response{StatusCode: http.StatusOK, ProtoMajor: 1, ProtoMinor: 1, Request: req, Close: true,
		ContentLength: int64(len(body)), Body: io.NopCloser(strings.NewReader(body))}
	res.Write(c)
}

func buildAndroidProbe(t *testing.T) string {
	t.Helper()
	out := t.TempDir() + "/tailscale-android-netprobe"
	root := repoRoot(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, root+"/tool/go", "build", "-buildvcs=false", "-o", out, "./integration/androidvmtest/testnetprobe")
	cmd.Dir = root
	cmd.Env = append(os.Environ(),
		"GOOS=android",
		"GOARCH="+*androidGOARCH,
		"CGO_ENABLED=1",
		"CC="+androidClang(t, *androidGOARCH),
	)
	buildOut, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("building Android netprobe: %v\n%s", err, buildOut)
	}
	return out
}

func buildProbeAPK(t *testing.T, probePath string) string {
	t.Helper()
	root := repoRoot(t)
	dir := t.TempDir()
	manifest := filepath.Join(dir, "AndroidManifest.xml")
	if err := os.WriteFile(manifest, fmt.Appendf(nil, `<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.tailscale.ipn.integrationprobe">
    <uses-permission android:name="android.permission.INTERNET"/>
    <application android:debuggable="true" android:extractNativeLibs="true" android:label="Tailscale Integration Probe">
        <receiver android:name=".NetprobeReceiver" android:exported="true"/>
        <activity android:name=".ShareFileActivity" android:exported="true"/>
        <activity android:name=".LoginPageActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.VIEW"/>
                <category android:name="android.intent.category.DEFAULT"/>
                <category android:name="android.intent.category.BROWSABLE"/>
                <data android:scheme="http" android:host="%s"/>
            </intent-filter>
        </activity>
        <provider android:name=".FilesProvider" android:authorities="com.tailscale.ipn.integrationprobe.files" android:exported="false" android:grantUriPermissions="true"/>
    </application>
</manifest>
`, *emulatorHost), 0644); err != nil {
		t.Fatal(err)
	}
	unsignedAPK := filepath.Join(dir, "probe-unsigned.apk")
	alignedAPK := filepath.Join(dir, "probe-aligned.apk")
	signedAPK := filepath.Join(dir, "probe.apk")
	keystore := filepath.Join(dir, "debug.keystore")
	kotlinSrcDir := filepath.Join(dir, "kotlin", "com", "tailscale", "ipn", "integrationprobe")
	classesDir := filepath.Join(dir, "classes")
	dexDir := filepath.Join(dir, "dex")
	libDir := filepath.Join(dir, "apkroot", "lib", androidABI(t, *androidGOARCH))
	for _, path := range []string{kotlinSrcDir, classesDir, dexDir, libDir} {
		if err := os.MkdirAll(path, 0755); err != nil {
			t.Fatal(err)
		}
	}
	if err := copyFile(filepath.Join(libDir, "libnetprobe.so"), probePath, 0755); err != nil {
		t.Fatal(err)
	}
	var kotlinSrcs []string
	for _, src := range []struct {
		name string
		data []byte
	}{
		{"NetprobeReceiver.kt", netprobeReceiverKotlin},
		{"ShareFileActivity.kt", shareFileActivityKotlin},
		{"FilesProvider.kt", filesProviderKotlin},
		{"LoginPageActivity.kt", loginPageActivityKotlin},
	} {
		path := filepath.Join(kotlinSrcDir, src.name)
		if err := os.WriteFile(path, src.data, 0644); err != nil {
			t.Fatal(err)
		}
		kotlinSrcs = append(kotlinSrcs, path)
	}

	runCmd(t, root, "keytool",
		"-genkeypair",
		"-keystore", keystore,
		"-storepass", debugKeystorePass,
		"-keypass", debugKeystorePass,
		"-storetype", "PKCS12",
		"-alias", "androiddebugkey",
		"-keyalg", "RSA",
		"-keysize", "2048",
		"-validity", "10000",
		"-dname", "CN=Android Debug,O=Android,C=US",
	)
	runCmd(t, root, androidBuildTool(t, "aapt2"),
		"link",
		"--manifest", manifest,
		"-I", androidJar(t),
		"--rename-manifest-package", probePackage,
		"--min-sdk-version", "24",
		"--target-sdk-version", "34",
		"-o", unsignedAPK,
	)
	kotlincArgs := append([]string{
		"-jvm-target", "1.8",
		"-no-reflect",
		"-classpath", androidJar(t),
		"-d", classesDir,
	}, kotlinSrcs...)
	runCmd(t, root, kotlinCompiler(t), kotlincArgs...)
	d8Inputs := append(classFiles(t, classesDir), kotlinStdlibJar(t))
	d8Args := append([]string{"--min-api", "24", "--lib", androidJar(t), "--output", dexDir}, d8Inputs...)
	runCmd(t, root, androidBuildTool(t, "d8"), d8Args...)
	runCmd(t, root, "zip", "-j", unsignedAPK, filepath.Join(dexDir, "classes.dex"))
	runCmd(t, filepath.Join(dir, "apkroot"), "zip", "-r", unsignedAPK, "lib")
	runCmd(t, root, androidBuildTool(t, "zipalign"), "-f", "4", unsignedAPK, alignedAPK)
	runCmd(t, root, androidBuildTool(t, "apksigner"),
		"sign",
		"--ks", keystore,
		"--ks-pass", "pass:"+debugKeystorePass,
		"--key-pass", "pass:"+debugKeystorePass,
		"--out", signedAPK,
		alignedAPK,
	)
	return signedAPK
}

func runCmd(t *testing.T, dir, name string, args ...string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Dir = dir
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("%s %v failed: %v\n%s", name, args, err, out)
	}
}

func waitForProbeResult(t *testing.T, adb adbRunner, resultPath string) string {
	t.Helper()
	deadline := time.Now().Add(*waitTimeout)
	for time.Now().Before(deadline) {
		got, err := adb.runOutputAllowError("shell", "run-as", probePackage, "cat", resultPath)
		if err == nil && got != "" {
			t.Logf("Android probe result:\n%s", got)
			return got
		}
		time.Sleep(500 * time.Millisecond)
	}
	log, _ := adb.runOutputAllowError("logcat", "-d", "-s", "NetprobeReceiver:E")
	t.Fatalf("timed out after %v waiting for Android probe result\n%s", *waitTimeout, log)
	return ""
}

func classFiles(t *testing.T, root string) []string {
	t.Helper()
	var files []string
	if err := filepath.WalkDir(root, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if !d.IsDir() && strings.HasSuffix(path, ".class") {
			files = append(files, path)
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if len(files) == 0 {
		t.Fatalf("no .class files found under %s", root)
	}
	return files
}

func copyFile(dst, src string, perm os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, perm)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

func androidABI(t *testing.T, goarch string) string {
	t.Helper()
	switch goarch {
	case "amd64":
		return "x86_64"
	case "arm64":
		return "arm64-v8a"
	case "386":
		return "x86"
	case "arm":
		return "armeabi-v7a"
	default:
		t.Fatalf("unsupported Android GOARCH %q", goarch)
		return ""
	}
}

func repoRoot(t *testing.T) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(dir + "/tool/go"); err == nil {
			if _, err := os.Stat(dir + "/go.mod"); err == nil {
				return dir
			}
		}
		parent := dir[:strings.LastIndex(dir, "/")]
		if parent == "" {
			t.Fatal("could not find repo root containing tool/go and go.mod")
		}
		dir = parent
	}
}

func androidClang(t *testing.T, goarch string) string {
	t.Helper()
	if cc := os.Getenv("ANDROID_CC"); cc != "" {
		return cc
	}
	var triple string
	switch goarch {
	case "amd64":
		triple = "x86_64-linux-android"
	case "arm64":
		triple = "aarch64-linux-android"
	case "386":
		triple = "i686-linux-android"
	case "arm":
		triple = "armv7a-linux-androideabi"
	default:
		t.Fatalf("unsupported Android GOARCH %q", goarch)
	}
	androidHome := androidHome(t)
	ndkRoot := os.Getenv("ANDROID_NDK_HOME")
	if ndkRoot == "" {
		entries, err := os.ReadDir(androidHome + "/ndk")
		if err != nil {
			t.Fatalf("finding Android NDK under %s/ndk: %v", androidHome, err)
		}
		for i := len(entries) - 1; i >= 0; i-- {
			if entries[i].IsDir() {
				ndkRoot = androidHome + "/ndk/" + entries[i].Name()
				break
			}
		}
	}
	if ndkRoot == "" {
		t.Fatalf("no Android NDK found under %s/ndk", androidHome)
	}
	// The NDK keeps the x86_64 name for its universal macOS tools.
	cc := ndkRoot + "/toolchains/llvm/prebuilt/" + runtime.GOOS + "-x86_64/bin/" + triple + "24-clang"
	if _, err := os.Stat(cc); err != nil {
		t.Fatalf("Android clang not found at %s: %v", cc, err)
	}
	return cc
}

func androidJar(t *testing.T) string {
	t.Helper()
	return androidHome(t) + "/platforms/android-34/android.jar"
}

func androidBuildTool(t *testing.T, name string) string {
	t.Helper()
	path := androidHome(t) + "/build-tools/34.0.0/" + name
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("Android build tool %s not found at %s: %v", name, path, err)
	}
	return path
}

func kotlinCompiler(t *testing.T) string {
	t.Helper()
	if p := os.Getenv("KOTLINC"); p != "" {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("KOTLINC points to %s: %v", p, err)
		}
		return p
	}
	p, err := exec.LookPath("kotlinc")
	if err != nil {
		t.Fatal("kotlinc not found; set KOTLINC or put kotlinc on PATH")
	}
	return p
}

func kotlinStdlibJar(t *testing.T) string {
	t.Helper()
	if p := os.Getenv("KOTLIN_STDLIB_JAR"); p != "" {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("KOTLIN_STDLIB_JAR points to %s: %v", p, err)
		}
		return p
	}
	if home := os.Getenv("KOTLIN_HOME"); home != "" {
		p := filepath.Join(home, "lib", "kotlin-stdlib.jar")
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("KOTLIN_HOME does not contain lib/kotlin-stdlib.jar at %s: %v", p, err)
		}
		return p
	}
	kotlinc, err := filepath.EvalSymlinks(kotlinCompiler(t))
	if err != nil {
		t.Fatalf("resolving kotlinc path: %v", err)
	}
	p := filepath.Join(filepath.Dir(filepath.Dir(kotlinc)), "lib", "kotlin-stdlib.jar")
	if _, err := os.Stat(p); err != nil {
		t.Fatalf("could not infer Kotlin stdlib path from kotlinc at %s; set KOTLIN_HOME or KOTLIN_STDLIB_JAR: %v", kotlinc, err)
	}
	return p
}

func androidHome(t *testing.T) string {
	t.Helper()
	androidHome := os.Getenv("ANDROID_HOME")
	if androidHome == "" {
		androidHome = os.Getenv("ANDROID_SDK_ROOT")
	}
	if androidHome == "" {
		t.Fatal("ANDROID_HOME or ANDROID_SDK_ROOT must be set")
	}
	return androidHome
}

func waitForNodeCount(t *testing.T, control *testcontrol.Server, want int) {
	t.Helper()
	deadline := time.Now().Add(*waitTimeout)
	for time.Now().Before(deadline) {
		if nodes := control.AllNodes(); len(nodes) == want {
			var names []string
			for _, node := range nodes {
				names = append(names, node.ComputedName)
			}
			t.Logf("registered nodes: %v", names)
			return
		}
		time.Sleep(500 * time.Millisecond)
	}
	t.Fatalf("timed out after %v waiting for %d nodes; testcontrol has %d nodes", *waitTimeout, want, control.NumNodes())
}

type adbRunner struct {
	path     string
	serial   string
	recovery *anrRecovery
}

func (a adbRunner) args(args ...string) []string {
	return append([]string{"-s", a.serial}, args...)
}

func (a adbRunner) run(t *testing.T, args ...string) {
	t.Helper()
	out := a.runOutput(t, args...)
	t.Logf("adb %v:\n%s", args, out)
}

func (a adbRunner) runOutput(t *testing.T, args ...string) string {
	t.Helper()
	out, err := a.runOutputAllowError(args...)
	if err != nil {
		t.Fatalf("adb %v failed: %v\n%s", args, err, out)
	}
	return out
}

func (a adbRunner) shell(t *testing.T, args ...string) {
	t.Helper()
	a.run(t, append([]string{"shell"}, args...)...)
}

func (a adbRunner) shellOutput(t *testing.T, args ...string) string {
	t.Helper()
	return a.runOutput(t, append([]string{"shell"}, args...)...)
}

func (a adbRunner) startActivity(t *testing.T, component string, args ...string) {
	t.Helper()
	out := a.shellOutput(t, append([]string{"am", "start", "-W", "-n", component}, args...)...)
	t.Logf("adb shell am start -W -n %s:\n%s", component, out)
}

func (a adbRunner) runOutputAllowError(args ...string) (string, error) {
	return a.outputWithin(2*time.Minute, args...)
}

func (a adbRunner) outputWithin(limit time.Duration, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), limit)
	defer cancel()
	out, err := exec.CommandContext(ctx, a.path, a.args(args...)...).CombinedOutput()
	if err != nil && ctx.Err() != nil {
		return string(out), ctx.Err()
	}
	return string(out), err
}

func (a adbRunner) runAllowError(t *testing.T, args ...string) {
	t.Helper()
	out, err := a.outputWithin(30*time.Second, args...)
	if err != nil {
		t.Logf("adb %v failed during cleanup: %v\n%s", args, err, out)
	}
}

func rewriteHost(t *testing.T, rawURL, host string) string {
	t.Helper()
	u, err := url.Parse(rawURL)
	if err != nil {
		t.Fatal(err)
	}
	_, port, err := net.SplitHostPort(u.Host)
	if err != nil {
		t.Fatal(err)
	}
	u.Host = net.JoinHostPort(host, port)
	return u.String()
}

func nonLoopbackIPv4(t *testing.T) string {
	t.Helper()
	ifaces, err := net.Interfaces()
	if err != nil {
		t.Fatal(err)
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			t.Fatal(err)
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip4 := ip.To4(); ip4 != nil {
				return ip4.String()
			}
		}
	}
	t.Fatal("no non-loopback IPv4 address found; set -android.derp-host")
	return ""
}

func runDERPAndSTUN(t testing.TB, advertisedHost string) *tailcfg.DERPMap {
	t.Helper()

	d := derpserver.New(key.NewNode(), logger.WithPrefix(t.Logf, "derp: "))
	ln, err := net.Listen("tcp", ":0")
	if err != nil {
		t.Fatal(err)
	}

	handler := derpserver.AddWebSocketSupport(d, derpserver.Handler(d))
	httpsrv := httptest.NewUnstartedServer(handler)
	if err := httpsrv.Listener.Close(); err != nil {
		t.Fatal(err)
	}
	httpsrv.Listener = ln
	httpsrv.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	httpsrv.StartTLS()

	stunAddr, stunCleanup := stuntest.ServeWithPacketListener(t, nettype.Std{})

	t.Cleanup(func() {
		httpsrv.CloseClientConnections()
		httpsrv.Close()
		d.Close()
		stunCleanup()
	})

	return &tailcfg.DERPMap{
		Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			1: {
				RegionID:   1,
				RegionCode: "test",
				Nodes: []*tailcfg.DERPNode{
					{
						Name:             "t1",
						RegionID:         1,
						HostName:         advertisedHost,
						IPv4:             advertisedHost,
						IPv6:             "none",
						STUNPort:         stunAddr.Port,
						DERPPort:         httpsrv.Listener.Addr().(*net.TCPAddr).Port,
						InsecureForTests: true,
						STUNTestIP:       advertisedHost,
					},
				},
			},
		},
	}
}

func TestRewriteHost(t *testing.T) {
	got := rewriteHost(t, "http://127.0.0.1:12345", "10.0.2.2")
	if want := "http://10.0.2.2:12345"; got != want {
		t.Fatalf("rewriteHost = %q; want %q", got, want)
	}
}

func envDefault(name, def string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return def
}
