// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"maps"
	"strings"
	"sync"

	"tailscale.com/control/controlclient"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnext"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/util/syspolicy/policyclient"
)

// A login server change also rewrites the saved profile, even when login
// is abandoned. Bind the node to its server independently of editable prefs.
// Only fingerprints are stored, in Android's existing encrypted state store.
const originsKey ipn.StateKey = "_waymesh-control-origins-v1"

type origin struct {
	Node, Server [sha256.Size]byte
}

type controlServer struct {
	policy policyclient.Client
	store  ipn.StateStore
	mu     sync.Mutex
	known  map[ipn.ProfileID]origin
}

func init() {
	ipnext.RegisterExtension("waymesh-signout", func(_ logger.Logf, b ipnext.SafeBackend) (ipnext.Extension, error) {
		s := &controlServer{policy: b.Sys().PolicyClientOrDefault(), store: b.Sys().StateStore.Get()}
		// Read pre-upgrade profiles before the backend applies Android policy.
		// Never update a binding just because its saved URL has changed.
		s.load()
		return s, nil
	})
}

func (*controlServer) Name() string    { return "waymesh-signout" }
func (*controlServer) Shutdown() error { return nil }

func serverURL(url string) string {
	// Match controlclient.New, including its treatment of trailing slashes.
	return strings.TrimRight(url, "/")
}

func fingerprint(node key.NodePublic, server string) origin {
	return origin{
		Node:   sha256.Sum256([]byte(node.String())),
		Server: sha256.Sum256([]byte(serverURL(server))),
	}
}

func (s *controlServer) load() {
	s.known = make(map[ipn.ProfileID]origin)
	data, err := s.store.ReadState(originsKey)
	if !errors.Is(err, ipn.ErrStateNotExist) {
		var saved map[ipn.ProfileID]origin
		if err == nil && json.Unmarshal(data, &saved) == nil && saved != nil {
			s.known = saved
		}
		return
	}
	data, err = s.store.ReadState(ipn.KnownProfilesStateKey)
	var old map[ipn.ProfileID]struct{ Key ipn.StateKey }
	if err != nil || json.Unmarshal(data, &old) != nil {
		return
	}
	for id, p := range old {
		data, err := s.store.ReadState(p.Key)
		var prefs ipn.Prefs
		if err != nil || ipn.PrefsFromBytes(data, &prefs) != nil || prefs.Persist == nil {
			continue
		}
		if node, ok := prefs.Persist.PublicNodeKeyOK(); ok {
			s.known[id] = fingerprint(node, prefs.ControlURLOrDefault(policyclient.NoPolicyClient{}))
		}
	}
	s.save(s.known)
}

func (s *controlServer) save(updated map[ipn.ProfileID]origin) {
	data, err := json.Marshal(updated)
	if err == nil && s.store.WriteState(originsKey, data) == nil {
		s.known = updated
	}
}

func (s *controlServer) record(id ipn.ProfileID, candidate origin) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.known[id].Node == candidate.Node {
		return
	}
	// Publish only after the write succeeds. A later map can retry the update.
	updated := maps.Clone(s.known)
	updated[id] = candidate
	s.save(updated)
}

func (s *controlServer) Init(h ipnext.Host) error {
	// Both hooks run under the backend lock. A new client alone is not proof
	// that authentication completed. Wait for its own node on the network map.
	var server string
	h.Hooks().NewControlClient.Add(func(controlclient.Client, ipn.LoginProfileView) func() {
		prefs := h.Profiles().CurrentPrefs()
		server = serverURL(prefs.ControlURLOrDefault(policyclient.NoPolicyClient{}))
		if server != serverURL(prefs.ControlURLOrDefault(s.policy)) {
			server = ""
		}
		return nil
	})
	h.Hooks().OnSelfChange.Add(func(n tailcfg.NodeView) {
		if server == "" || !n.Valid() || n.Key().IsZero() {
			return
		}
		profile, _ := h.Profiles().CurrentProfileState()
		if profile.ID() != "" && profile.NodeID() == n.StableID() {
			s.record(profile.ID(), fingerprint(n.Key(), server))
		}
	})
	return nil
}

func (s *controlServer) matches(owner identity) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.known[owner.profile] == fingerprint(owner.node, owner.control)
}

// A login can finish while the backend lists profiles. Only remove
// bindings that still match the snapshot taken before that call.
func (s *controlServer) prune(listProfiles func() []ipn.LoginProfileView) {
	s.mu.Lock()
	before := maps.Clone(s.known)
	s.mu.Unlock()
	for _, p := range listProfiles() {
		delete(before, p.ID())
	}
	if len(before) == 0 {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	updated := maps.Clone(s.known)
	for id, prior := range before {
		if updated[id] == prior {
			delete(updated, id)
		}
	}
	if len(updated) != len(s.known) {
		s.save(updated)
	}
}
