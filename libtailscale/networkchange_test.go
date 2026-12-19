// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "testing"

func TestAppliedNetworkDNSConfig(t *testing.T) {
	var n appliedNetwork
	first := networkState{
		ifname:        "wlan0",
		networkHandle: 1,
		gateway:       "192.0.2.1",
		dnsConfig:     "192.0.2.53",
	}
	n.apply(first)
	if got := n.dnsConfig(); got != first.dnsConfig {
		t.Fatalf("applied DNS config = %q, want %q", got, first.dnsConfig)
	}

	n.apply(networkState{}) // Offline retains the last DNS config.
	if got := n.dnsConfig(); got != first.dnsConfig {
		t.Fatalf("offline DNS config = %q, want %q", got, first.dnsConfig)
	}

	second := networkState{
		ifname:        "rmnet_data7",
		networkHandle: 2,
		gateway:       "198.51.100.1",
		dnsConfig:     "198.51.100.53",
	}
	n.apply(second)
	if got := n.dnsConfig(); got != second.dnsConfig {
		t.Fatalf("replacement DNS config = %q, want %q", got, second.dnsConfig)
	}
}
