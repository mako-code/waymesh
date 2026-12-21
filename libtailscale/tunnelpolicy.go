// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "tailscale.com/ipn"

type tunnelAction int

const (
	waitForTunnel tunnelAction = iota
	installTunnel
	releaseTunnel
)

func canRefreshTunnel(requestedService, activeService string, installed bool) bool {
	return installed && requestedService != "" && requestedService == activeService
}

// Route, DNS, service and state events can arrive in any order. Having an
// address or a VpnService alone does not mean that an admin approved this node.
// Leave a tunnel that has been Running alone during a transient reconnection.
// Until then, install and update it while Starting, because without a relay only
// traffic through the tunnel can reach a peer and Running. Starting can come
// before the approval check. NeedsMachineAuth then releases the tunnel again.
func nextTunnelAction(state ipn.State, service, installed, hasRun, configured bool) tunnelAction {
	switch {
	case !service:
		return waitForTunnel
	case state == ipn.Starting:
		if configured && !(installed && hasRun) {
			return installTunnel
		}
		return waitForTunnel
	case state != ipn.Running || !configured:
		if installed {
			return releaseTunnel
		}
		return waitForTunnel
	default:
		return installTunnel
	}
}
