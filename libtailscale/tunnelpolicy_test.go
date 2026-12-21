// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"testing"

	"tailscale.com/ipn"
)

func TestAppRuleRefreshOnlyTargetsCurrentTunnel(t *testing.T) {
	if !canRefreshTunnel("active", "active", true) {
		t.Fatal("a rule change must reach the current builder")
	}
	if canRefreshTunnel("old", "new", true) || canRefreshTunnel("", "", true) || canRefreshTunnel("active", "active", false) {
		t.Fatal("a rule change cannot start or replace an unrelated tunnel")
	}
}

func TestNoTunnelBeforeDeviceApproval(t *testing.T) {
	// Exercise early Android consent, DNS refreshes while waiting, a deferred
	// service start and a second approval request after a profile change.
	for _, tt := range []struct {
		state                          ipn.State
		service, installed, configured bool
		want                           tunnelAction
	}{
		{ipn.NoState, true, false, true, waitForTunnel},
		{ipn.NeedsLogin, true, false, true, waitForTunnel},
		{ipn.NeedsMachineAuth, true, false, true, waitForTunnel},
		{ipn.NeedsMachineAuth, true, true, true, releaseTunnel},
		{ipn.NeedsMachineAuth, true, true, false, releaseTunnel},
		{ipn.Starting, false, false, true, waitForTunnel},
		{ipn.Starting, true, false, false, waitForTunnel},
		{ipn.Starting, true, false, true, installTunnel},
		{ipn.Starting, true, true, true, waitForTunnel},
		{ipn.Running, false, false, true, waitForTunnel},
		{ipn.Running, true, false, false, waitForTunnel},
		{ipn.Running, true, false, true, installTunnel},
		{ipn.Running, true, true, false, releaseTunnel},
		{ipn.Stopped, true, true, true, releaseTunnel},
		{ipn.NeedsLogin, true, true, true, releaseTunnel},
	} {
		if got := nextTunnelAction(tt.state, tt.service, tt.installed, tt.configured); got != tt.want {
			t.Errorf("%+v: got %v", tt, got)
		}
	}
}
