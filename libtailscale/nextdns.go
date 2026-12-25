// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"io"
	"regexp"
	"strings"

	"tailscale.com/types/dnstype"
)

var nextDNSProfile = regexp.MustCompile(`(dns\.nextdns\.io/)[0-9A-Za-z]+`)

// profileResolver returns the resolver for the NextDNS profile that Kotlin sends
// in place of the network's own servers, or nil if addr is an ordinary server.
// The address stays a URL because an IP form would lose an ID's leading zeros.
func profileResolver(addr string) *dnstype.Resolver {
	if !strings.HasPrefix(addr, "https://") {
		return nil
	}
	return &dnstype.Resolver{Addr: addr}
}

// profileRedactor removes NextDNS profile IDs, which identify an account, from
// logs. The engine logs the address of every DNS server it uses.
type profileRedactor struct{ w io.Writer }

func (r profileRedactor) Write(p []byte) (int, error) {
	if nextDNSProfile.Match(p) {
		if _, err := r.w.Write(nextDNSProfile.ReplaceAll(p, []byte("${1}redacted"))); err != nil {
			return 0, err
		}
		return len(p), nil
	}
	return r.w.Write(p)
}
