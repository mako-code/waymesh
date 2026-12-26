// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"flag"
	"net/netip"
	"sync"
	"testing"

	"tailscale.com/tsnet"
)

var quickSmoke = flag.Bool("android.quick", false, "run only startup, login, peer traffic and appearance checks")

func TestAndroidSmoke(t *testing.T) {
	e := newAndroidEnv(t, smokeSuite)
	e.resetApp(t)
	prepareDeviceForUI(t, e.adb)
	pollUI(t, e.adb, "a responsive Android UI before launch", func(s uiScreen) bool {
		return s.pkg() != "" && s.nodes[0].Enabled
	})
	disableBrowser(t, e)

	var launched, loggedIn, magicDNS, usingExitNode, loggedOut bool
	var firstAccount string
	// A filtered-out prerequisite must not turn a requested check into a pass.
	require := func(sub *testing.T, ready bool, name string) {
		sub.Helper()
		if !ready {
			if t.Failed() {
				sub.Skipf("needs %s to pass", name)
			}
			sub.Fatalf("needs %s, run the smoke suite without subtest filters", name)
		}
		recordScreen(sub, e.adb)
	}
	t.Run("App launches", func(t *testing.T) {
		recordScreen(t, e.adb)
		appLaunches(t, e)
		launched = true
	})
	t.Run("Log in to a custom control server", func(t *testing.T) {
		require(t, launched, "App launches")
		logInToCustomControlServer(t, e)
		loggedIn = true
	})
	requireLoginAndRecord := func(t *testing.T) {
		t.Helper()
		require(t, loggedIn, "Log in to a custom control server")
	}
	t.Run("App displays in Light Mode", func(t *testing.T) {
		requireLoginAndRecord(t)
		appDisplaysIn(t, e, lightTheme, darkTheme)
	})
	t.Run("App displays in Dark Mode", func(t *testing.T) {
		requireLoginAndRecord(t)
		appDisplaysIn(t, e, darkTheme, lightTheme)
	})
	if *quickSmoke {
		return
	}
	t.Run("Taildrop Send", func(t *testing.T) {
		requireLoginAndRecord(t)
		taildropSend(t, e)
	})
	t.Run("Taildrop Send Several Files And Leave", func(t *testing.T) {
		requireLoginAndRecord(t)
		taildropSendAndLeave(t, e)
	})
	t.Run("Taildrop receive", func(t *testing.T) {
		requireLoginAndRecord(t)
		taildropReceive(t, e)
	})
	var dnsIP netip.Addr
	var dnsQueries *sync.Map
	if loggedIn {
		dnsIP, dnsQueries = e.startDNSPeer(t)
	}
	t.Run("MagicDNS can add multiple devices", func(t *testing.T) {
		requireLoginAndRecord(t)
		magicDNSCanAddMultipleDevices(t, e)
		magicDNS = true
	})
	t.Run("Magic DNS device reachable via device hostname in browser", func(t *testing.T) {
		require(t, magicDNS, "MagicDNS can add multiple devices")
		e.waitForProbeBody(t, "http://"+dnsPeerHostname+"/", dnsPeerBody)
	})
	t.Run("SplitDNS can be configured", func(t *testing.T) {
		requireLoginAndRecord(t)
		splitDNSCanBeConfigured(t, e, dnsIP, dnsQueries)
	})
	t.Run("Override Global DNS", func(t *testing.T) {
		requireLoginAndRecord(t)
		overrideGlobalDNS(t, e, dnsIP)
	})
	var sp *tsnet.Server
	if loggedIn {
		e.control.SetDNSConfig(nil)
		// The primary peer's exit node handler resets other flows.
		sp = e.startAuthenticatedPeer(t, subnetPeerHostname, "subnet")
	}
	t.Run("4 Via 6", func(t *testing.T) {
		requireLoginAndRecord(t)
		fourViaSix(t, e, sp)
	})
	t.Run("Running as a subnet router", func(t *testing.T) {
		requireLoginAndRecord(t)
		runningAsSubnetRouter(t, e, sp)
	})
	t.Run("Exit node can be enabled", func(t *testing.T) {
		requireLoginAndRecord(t)
		exitNodeCanBeEnabled(t, e)
		usingExitNode = true
	})
	t.Run("Do not allow device access to its local network when routing traffic through an exit node", func(t *testing.T) {
		require(t, usingExitNode, "Exit node can be enabled")
		exitNodeLANAccess(t, e)
	})
	t.Run("Log Out", func(t *testing.T) {
		requireLoginAndRecord(t)
		logOut(t, e)
		loggedOut = true
	})
	var browser *browserTailnet
	if loggedOut {
		browser = e.startBrowserTailnet(t)
	}
	t.Run("Log In", func(t *testing.T) {
		require(t, loggedOut, "Log Out")
		firstAccount = logIn(t, e, browser)
	})
	t.Run("Fast User Switching", func(t *testing.T) {
		require(t, firstAccount != "", "Log In")
		fastUserSwitching(t, e, browser, firstAccount)
	})
}
