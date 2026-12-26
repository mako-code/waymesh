// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"errors"
	"fmt"
	"reflect"
	"strings"

	"tailscale.com/net/dns"
	"tailscale.com/types/logger"
	"tailscale.com/wgengine/router"
)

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

func (r *vpnRefresh) builder(service IPNService, configPending bool) VPNServiceBuilder {
	switch {
	case configPending || (r != nil && r.policy == nil):
		return service.NewBuilder()
	case r != nil:
		return r.policy.NewBuilderIfNeeded()
	default:
		return nil
	}
}

// vpnConfig tracks one submission from the engine. A new submission can
// retry even the same routes and DNS after a transient failure.
type vpnConfig struct {
	rcfg     *router.Config
	dcfg     *dns.OSConfig
	rejected bool
}

func (c *vpnConfig) install(
	service IPNService, refresh *vpnRefresh,
	lastCfg *router.Config, lastDNSCfg *dns.OSConfig,
	update func(VPNServiceBuilder, *router.Config, *dns.OSConfig) error,
) error {
	// After a rejected update, the mismatch with the live tunnel alone
	// must not force a rebuild. Let Android check the installed policy.
	// Required builds still use the latest routes and DNS.
	pending := lastCfg == nil || !c.rejected &&
		(!reflect.DeepEqual(c.rcfg, lastCfg) || !reflect.DeepEqual(c.dcfg, lastDNSCfg))
	builder := refresh.builder(service, pending)
	if builder == nil {
		return nil
	}
	err := update(builder, c.rcfg, c.dcfg)
	c.rejected = err != nil
	// A failed Builder.establish leaves the previous interface intact.
	// Reporting it down would clear Android's installed policy while Go
	// still uses that tunnel. CloseTUNs reports an actual teardown.
	if lastCfg == nil && err == errMultipleUsers {
		service.UpdateVpnStatus(false)
	}
	return err
}

// errVPNNotPrepared is used when VPNService.Builder.establish returns
// null, either because the VPNService is not yet prepared or because
// VPN status was revoked.
var errVPNNotPrepared = errors.New("VPN service not prepared or was revoked")

// errMultipleUsers is used when we get a "INTERACT_ACROSS_USERS" error, which
// happens due to a bug in Android. See:
//
//	https://github.com/tailscale/tailscale/issues/2180
var errMultipleUsers = errors.New("VPN cannot be created on this device due to an Android bug with multiple users")

func establishVPN(builder VPNServiceBuilder, logf logger.Logf) (ParcelFileDescriptor, error) {
	parcelFD, err := builder.Establish()
	if err != nil {
		if strings.Contains(err.Error(), "INTERACT_ACROSS_USERS") {
			logf("updateTUN: could not establish VPN because %v", err)
			return nil, errMultipleUsers
		}
		return nil, fmt.Errorf("VpnService.Builder.establish: %w", err)
	}
	if parcelFD == nil {
		logf("updateTUN: could not establish VPN because builder.Establish returned a nil ParcelFileDescriptor")
		return nil, errVPNNotPrepared
	}
	return parcelFD, nil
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
