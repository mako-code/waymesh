// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"errors"
	"strings"
	"testing"
)

func appLaunches(t *testing.T, e *androidEnv) {
	t.Helper()
	e.adb.startActivity(t, mainActivity)
	advance := onboarding(t, func(n uiNode) { tap(t, e.adb, n) })
	pollUI(t, e.adb, "sign-in options after VPN consent", func(s uiScreen) bool {
		done, err := advance(s)
		if err != nil {
			t.Fatal(err)
		}
		return done
	})
	t.Log("accepted the VPN consent dialog and reached sign-in options")
}

// Setup reuses the same button position. Consume each prompt once, even if
// several dumps still show the previous label while Android changes windows.
func onboarding(t *testing.T, press func(uiNode)) func(uiScreen) (bool, error) {
	appButton := func(id string) func(uiNode) bool {
		label := withText(appString(t, id))
		return func(n uiNode) bool { return n.Package == androidPackage && n.actionable() && n.holds(label) }
	}
	prompts := []func(uiNode) bool{appButton(strGetStarted), appButton(strSetupConsent), isVPNConsentOK}
	options := appButton(strSetupOther)
	warning := appString(t, strAppName) + " wants to set up a VPN connection"
	return func(s uiScreen) (bool, error) {
		if s.pkg() == androidPackage && s.has(options) {
			if len(prompts) != 0 {
				return false, errors.New("reached sign-in without the VPN consent dialog. Is ACTIVATE_VPN still allowed?")
			}
			return true, nil
		}
		if len(prompts) != 0 {
			if n, ok := s.find(prompts[0]); ok && n.Package == s.pkg() {
				if n.Package == vpnDialogsPackage && !s.has(func(n uiNode) bool {
					return n.Package == vpnDialogsPackage && n.ResourceID == vpnDialogsPackage+":id/warning" &&
						strings.HasPrefix(n.Text, warning)
				}) {
					return false, errors.New("VPN consent does not identify the expected app")
				}
				press(n)
				prompts = prompts[1:]
			}
		}
		return false, nil
	}
}

func TestOnboarding(t *testing.T) {
	button := func(id string) uiNode {
		return uiNode{Package: androidPackage, Text: appString(t, id), Enabled: true, Clickable: true, Bounds: "[30,200][100,250]"}
	}
	start, request, options := button(strGetStarted), button(strSetupConsent), button(strSetupOther)
	vpn := uiNode{Package: vpnDialogsPackage, ResourceID: "android:id/button1", Text: "OK", Enabled: true, Clickable: true, Bounds: "[60,300][120,350]"}
	warning := uiNode{Package: vpnDialogsPackage, ResourceID: vpnDialogsPackage + ":id/warning", Text: appString(t, strAppName) + " wants to set up a VPN connection that allows it to monitor network traffic."}
	disabled, foreign, wrongID := vpn, vpn, vpn
	disabled.Enabled = false
	foreign.Package = androidPackage
	wrongID.ResourceID = "other:id/button1"

	var taps int
	advance := onboarding(t, func(uiNode) { taps++ })
	for _, tt := range []struct {
		root     string
		button   uiNode
		wantTaps int
		done     bool
	}{
		{androidPackage, request, 0, false},
		{vpnDialogsPackage, vpn, 0, false},
		{androidPackage, start, 1, false},
		{androidPackage, start, 1, false},
		{androidPackage, request, 2, false},
		{androidPackage, request, 2, false},
		{androidPackage, vpn, 2, false},
		{vpnDialogsPackage, foreign, 2, false},
		{vpnDialogsPackage, wrongID, 2, false},
		{vpnDialogsPackage, disabled, 2, false},
		{vpnDialogsPackage, vpn, 3, false},
		{vpnDialogsPackage, vpn, 3, false},
		{androidPackage, request, 3, false},
		{vpnDialogsPackage, options, 3, false},
		{androidPackage, options, 3, true},
	} {
		done, err := advance(uiScreen{nodes: []uiNode{{Package: tt.root}, tt.button, warning}})
		if err != nil || done != tt.done || taps != tt.wantTaps {
			t.Fatalf("%q in %s: done=%v, taps=%d, err=%v; want done=%v, taps=%d", tt.button.Text, tt.root, done, taps, err, tt.done, tt.wantTaps)
		}
	}

	taps = 0
	advance = onboarding(t, func(uiNode) { taps++ })
	for _, n := range []uiNode{start, request} {
		if done, err := advance(uiScreen{nodes: []uiNode{n}}); done || err != nil {
			t.Fatalf("unexpected result on %q: done=%v, err=%v", n.Text, done, err)
		}
	}
	wrong := warning
	wrong.Text = appString(t, strAppName) + " Other wants to set up a VPN connection"
	for _, requester := range []uiNode{{}, wrong} {
		if done, err := advance(uiScreen{nodes: []uiNode{vpn, requester}}); err == nil || done || taps != 2 {
			t.Fatalf("unexpected consent for %q: done=%v, taps=%d, err=%v", requester.Text, done, taps, err)
		}
	}
	if done, err := advance(uiScreen{nodes: []uiNode{options}}); done || err == nil {
		t.Fatal("expected failure when sign-in skipped VPN consent")
	}
}
