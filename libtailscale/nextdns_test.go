// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"bytes"
	"testing"
)

func TestProfileResolver(t *testing.T) {
	const url = "https://dns.nextdns.io/00a1b2" // The leading zeros are part of the ID.
	if r := profileResolver(url); r == nil || r.Addr != url {
		t.Errorf("profileResolver(%q) = %v, want the same address", url, r)
	}
	for _, addr := range []string{"192.0.2.53", "2001:db8::53", ""} {
		if r := profileResolver(addr); r != nil {
			t.Errorf("profileResolver(%q) = %v, want nil", addr, r)
		}
	}
}

func TestProfileRedactor(t *testing.T) {
	for in, want := range map[string]string{
		"dns: {Routes:{.:[https://dns.nextdns.io/00a1b2]}}\n": "dns: {Routes:{.:[https://dns.nextdns.io/redacted]}}\n",
		"plain line\n": "plain line\n",
	} {
		var out bytes.Buffer
		n, err := profileRedactor{&out}.Write([]byte(in))
		if err != nil || n != len(in) {
			t.Errorf("Write(%q) = %d, %v; want %d, nil", in, n, err, len(in))
		}
		if out.String() != want {
			t.Errorf("wrote %q, want %q", out.String(), want)
		}
	}
}
