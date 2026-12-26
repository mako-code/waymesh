// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

var (
	// The VPN commands have no receiver if the backend fails to start.
	backendFailed = make(chan struct{})

	// onVPNRequested receives global IPNService references when
	// a VPN connection is requested.
	onVPNRequested = make(chan IPNService)
	// onRefreshVPN requests a new builder for changes to Android app rules.
	onRefreshVPN = make(chan vpnRefresh)
	// onDisconnect receives global IPNService references when
	// disconnecting.
	onDisconnect = make(chan IPNService)

	// networkStates retains the most recent Android network update until the
	// backend can process it. The channel is only a wake-up signal.
	networkStates = newNetworkStateNotifier()

	// onLog receives Android logs to be sent to the logger
	onLog = make(chan string, 10)

	// Kotlin may publish the helper before or after Taildrop starts. The
	// androidFileOps shared with Taildrop already stores it atomically.
	sharedFileOps = newAndroidFileOps(nil)
)

type vpnRefresh struct {
	serviceID string
	policy    VPNPolicyCheck // nil for an unconditional refresh
}

func (r *vpnRefresh) builder(service IPNService, configChanged bool) VPNServiceBuilder {
	switch {
	case configChanged || (r != nil && r.policy == nil):
		return service.NewBuilder()
	case r != nil:
		return r.policy.NewBuilderIfNeeded()
	default:
		return nil
	}
}

// OnAndroidNetworkChanged receives the latest Android network configuration.
func OnAndroidNetworkChanged(ifname string, networkHandle int64, gateway, dnsConfig string) {
	networkStates.send(networkState{
		ifname:        ifname,
		networkHandle: networkHandle,
		gateway:       gateway,
		dnsConfig:     dnsConfig,
	})
}
