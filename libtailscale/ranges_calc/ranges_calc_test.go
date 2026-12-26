// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package ranges_calc

import (
	"net/netip"
	"slices"
	"testing"
)

func TestCalculate_NoDisallowed(t *testing.T) {
	allowed := []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8")}

	v4, v6, err := Calculate(allowed, nil)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(v6) != 0 {
		t.Fatalf("expected no IPv6 prefixes, got %d", len(v6))
	}
	if !slices.Equal(v4, allowed) {
		t.Fatalf("IPv4 prefixes = %v, want %v", v4, allowed)
	}
}

func TestCalculate_LoopbackIgnored(t *testing.T) {
	allowed := []netip.Prefix{netip.MustParsePrefix("127.0.0.0/8")}
	disallowed := []netip.Prefix{netip.MustParsePrefix("127.0.0.1/32")}

	v4a, v6a, err := Calculate(allowed, nil)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}

	v4b, v6b, err := Calculate(allowed, disallowed)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}

	// Results should be identical because loopback in disallowed is skipped.
	if !slices.Equal(v4a, allowed) || !slices.Equal(v4b, allowed) || len(v6a) != 0 || len(v6b) != 0 {
		t.Fatalf("prefixes before=%v/%v after=%v/%v, want only %v both times", v4a, v6a, v4b, v6b, allowed)
	}
}

func TestCalculate_CapExceeded(t *testing.T) {
	// Use one /32 per /24 so the ranges cannot merge.
	allowed := make([]netip.Prefix, maxCalculatedRoutes+1)
	for i := range allowed {
		addr := netip.AddrFrom4([4]byte{10, byte(i / 256), byte(i), 1})
		allowed[i] = netip.PrefixFrom(addr, 32)
	}

	_, _, err := Calculate(allowed, nil)
	if err == nil {
		t.Fatalf("expected error when exceeding cap (%d), got nil", maxCalculatedRoutes)
	}
}
