// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package ifaceparse

import (
	"maps"
	"net"
	"slices"
	"testing"

	"tailscale.com/net/netmon"
)

func TestParseInterfacesJSONAsNetmon(t *testing.T) {
	tests := []struct {
		name string
		json string

		wantIfaceName string
		wantPresent   []string
		wantAbsent    []string
		wantStats     ParseStats
	}{
		{
			name: "basic_v4_v6_and_zoned_linklocal",
			json: `[
				{
					"name":"wlan0",
					"index":30,
					"mtu":1500,
					"up":true,
					"broadcast":true,
					"loopback":false,
					"pointToPoint":false,
					"multicast":true,
					"addrs":[
						{"ip":"fe80::2f60:2c82:4163:8389%wlan0","prefixLen":64},
						{"ip":"10.1.10.131","prefixLen":24},
						{"ip":"2601:647:6801:2640:842b:a104:7efe:3f74","prefixLen":64}
					]
				}
			]`,
			wantIfaceName: "wlan0",
			wantPresent: []string{
				"10.1.10.131",
				"10.1.10.131/24",
				"2601:647:6801:2640:842b:a104:7efe:3f74",
				"2601:647:6801:2640:842b:a104:7efe:3f74/64",
				"fe80::2f60:2c82:4163:8389%wlan0",
			},
			wantAbsent: []string{
				"10.1.10.0",
				"2601:647:6801:2640::",
				"2601:647:6801:2640::/64",
			},
			wantStats: ParseStats{IfacesTotal: 1, IfacesParsed: 1, AddrsTotal: 3, AddrsParsed: 3},
		},
		{
			name: "empty_addrs_ok",
			json: `[
				{
					"name":"wlan0",
					"index":30,
					"mtu":1500,
					"up":true,
					"broadcast":true,
					"loopback":false,
					"pointToPoint":false,
					"multicast":true,
					"addrs":[]
				}
			]`,
			wantIfaceName: "wlan0",
			wantAbsent:    []string{"10.1.10.0"},
			wantStats:     ParseStats{IfacesTotal: 1, IfacesParsed: 1},
		},
		{
			name: "skips_bad_ip_but_keeps_good",
			json: `[
				{
					"name":"wlan0",
					"index":30,
					"mtu":1500,
					"up":true,
					"broadcast":true,
					"loopback":false,
					"pointToPoint":false,
					"multicast":true,
					"addrs":[
						{"ip":"not-an-ip","prefixLen":24},
						{"ip":"10.1.10.131","prefixLen":24}
					]
				}
			]`,
			wantIfaceName: "wlan0",
			wantPresent:   []string{"10.1.10.131/24"},
			wantAbsent:    []string{"10.1.10.0"},
			wantStats:     ParseStats{IfacesTotal: 1, IfacesParsed: 1, AddrsTotal: 2, AddrsParsed: 1, AddrsSkipped: 1},
		},
		{
			name: "skips_iface_with_empty_name",
			json: `[
				{"name":"","index":1,"mtu":1500,"up":true,"broadcast":false,"loopback":false,"pointToPoint":false,"multicast":false,"addrs":[{"ip":"10.0.0.1","prefixLen":24}]},
				{"name":"wlan0","index":30,"mtu":1500,"up":true,"broadcast":true,"loopback":false,"pointToPoint":false,"multicast":true,"addrs":[{"ip":"10.1.10.131","prefixLen":24}]}
			]`,
			wantIfaceName: "wlan0",
			wantPresent:   []string{"10.1.10.131/24"},
			// Only addresses on parsed interfaces count.
			wantStats: ParseStats{IfacesTotal: 2, IfacesParsed: 1, IfacesSkipped: 1, AddrsTotal: 1, AddrsParsed: 1},
		},
		{
			name: "non_json_rejected",
			json: "not json",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			ifaces, st, err := ParseInterfacesJSONAsNetmon([]byte(tc.json))

			if tc.name == "non_json_rejected" {
				if err == nil {
					t.Fatalf("expected error, got nil (stats=%+v ifaces=%v)", st, ifaces)
				}
				return
			}

			if err != nil {
				t.Fatalf("parse error: %v", err)
			}

			if len(ifaces) != 1 {
				t.Fatalf("expected 1 parsed interface, got %d (stats=%+v)", len(ifaces), st)
			}
			if ifaces[0].Name != tc.wantIfaceName {
				t.Fatalf("expected interface %q, got %q", tc.wantIfaceName, ifaces[0].Name)
			}

			if st != tc.wantStats {
				t.Fatalf("stats = %+v, want %+v", st, tc.wantStats)
			}

			got := collectAltAddrStrings(t, ifaces[0])

			for _, want := range tc.wantPresent {
				if !got[want] {
					t.Fatalf("missing %q; got=%v", want, slices.Sorted(maps.Keys(got)))
				}
			}
			for _, bad := range tc.wantAbsent {
				if got[bad] {
					t.Fatalf("unexpected %q; got=%v", bad, slices.Sorted(maps.Keys(got)))
				}
			}
		})
	}
}

// collectAltAddrStrings formats AltAddrs into comparable strings.
// Supports both *net.IPNet and *net.IPAddr.
func collectAltAddrStrings(t *testing.T, ifc netmon.Interface) map[string]bool {
	t.Helper()

	out := map[string]bool{}
	for _, a := range ifc.AltAddrs {
		switch v := a.(type) {
		case *net.IPNet:
			out[v.String()] = true // includes /prefix
			out[v.IP.String()] = true
		case *net.IPAddr:
			out[v.IP.String()] = true
			if v.Zone != "" {
				out[v.IP.String()+"%"+v.Zone] = true
			}
		default:
			t.Fatalf("unexpected AltAddrs type: %T", a)
		}
	}
	return out
}
