// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "sync"

// ifname is the interface name retrieved from LinkProperties on network change.
// An empty string is used if there is no network available.
type networkState struct {
	ifname        string
	networkHandle int64
	gateway       string
	dnsConfig     string
}

// networkStateNotifier keeps the latest network state and signals the
// consumer when it changes. Notifications can be dropped because the
// consumer always reads the latest state.
type networkStateNotifier struct {
	mu      sync.Mutex
	latest  networkState
	pending chan struct{}
}

func newNetworkStateNotifier() *networkStateNotifier {
	return &networkStateNotifier{pending: make(chan struct{}, 1)}
}

func (m *networkStateNotifier) send(change networkState) {
	m.mu.Lock()
	m.latest = change
	m.mu.Unlock()
	select {
	case m.pending <- struct{}{}:
	default:
	}
}

func (m *networkStateNotifier) peek() networkState {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.latest
}

// appliedNetwork holds the last network state the backend applied.
type appliedNetwork struct {
	mu    sync.RWMutex
	state networkState
}

func (n *appliedNetwork) apply(change networkState) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if change.networkHandle == 0 {
		// Keep the last DNS servers while offline; the new network will replace
		// them when its LinkProperties arrive.
		change.dnsConfig = n.state.dnsConfig
	}
	n.state = change
}

func (n *appliedNetwork) dnsConfig() string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	return n.state.dnsConfig
}

// sendLatest replaces any unread value in ch, which must have a buffer of one,
// with v. It never blocks as long as the caller is the only sender.
func sendLatest[T any](ch chan T, v T) {
	select {
	case <-ch:
	default:
	}
	ch <- v
}
