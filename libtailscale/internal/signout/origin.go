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
	"sync/atomic"

	"tailscale.com/control/controlclient"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnext"
	"tailscale.com/ipn/store"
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

// ProfileStore preserves the pre-upgrade login server even if Android
// applies policy before the backend has initialized its extension hooks.
type ProfileStore struct {
	store.ExportableStore
	pending atomic.Pointer[migration]
}

type migration struct {
	server   *controlServer
	profiles map[ipn.StateKey]origin
}

func (s *ProfileStore) WriteState(k ipn.StateKey, data []byte) error {
	if m := s.pending.Load(); m != nil && len(data) != 0 {
		if old, ok := m.profiles[k]; ok && old != profileOrigin(data) {
			m.server.mu.Lock()
			defer m.server.mu.Unlock()
			if !m.server.commit() {
				err := errors.New("cannot replace profile before saving its login server")
				return errors.Join(err, s.saveStop(k, old, data))
			}
			s.pending.CompareAndSwap(m, nil)
		}
	}
	return s.ExportableStore.WriteState(k, data)
}

// A rejected policy URL stays in the backend's in-memory preferences.
// A later disconnect must still stop that node after restart. Persist only
// the stop against its original account, leaving all other fields intact.
func (s *ProfileStore) saveStop(k ipn.StateKey, old origin, update []byte) error {
	var edit struct{ WantRunning *bool }
	if json.Unmarshal(update, &edit) != nil || edit.WantRunning == nil || *edit.WantRunning || profileOrigin(update).Node != old.Node {
		return nil
	}
	data, err := s.ReadState(k)
	if err != nil || profileOrigin(data) != old {
		return err
	}
	var prefs map[string]json.RawMessage
	if err := json.Unmarshal(data, &prefs); err != nil {
		return err
	}
	if string(prefs["WantRunning"]) != "true" {
		return nil
	}
	prefs["WantRunning"] = json.RawMessage("false")
	stopped, err := json.Marshal(prefs)
	if err != nil {
		return err
	}
	return s.ExportableStore.WriteState(k, stopped)
}

type controlServer struct {
	policy policyclient.Client
	store  ipn.StateStore
	mu     sync.Mutex
	known  map[ipn.ProfileID]origin
	saved  map[ipn.ProfileID]origin
}

func init() {
	ipnext.RegisterExtension("waymesh-signout", func(_ logger.Logf, b ipnext.SafeBackend) (ipnext.Extension, error) {
		s := &controlServer{policy: b.Sys().PolicyClientOrDefault(), store: b.Sys().StateStore.Get()}
		// Read pre-upgrade profiles before the backend applies Android policy.
		// Never update a binding just because its saved URL has changed.
		if err := s.load(); err != nil {
			return nil, err
		}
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

// Decoding full preferences would require a live Android attestation key.
func profileOrigin(data []byte) origin {
	var prefs struct {
		ControlURL string
		Config     struct{ PrivateNodeKey key.NodePrivate }
	}
	if json.Unmarshal(data, &prefs) != nil || prefs.Config.PrivateNodeKey.IsZero() {
		return origin{}
	}
	saved := ipn.Prefs{ControlURL: prefs.ControlURL}
	return fingerprint(prefs.Config.PrivateNodeKey.Public(), saved.ControlURLOrDefault(policyclient.NoPolicyClient{}))
}

// A transient read error is not an absent account. Retry before permitting
// policy or the next network map to overwrite the only saved copy.
func (s *controlServer) read(k ipn.StateKey) ([]byte, error) {
	data, err := s.store.ReadState(k)
	if err != nil && !errors.Is(err, ipn.ErrStateNotExist) {
		return s.store.ReadState(k)
	}
	return data, err
}

func (s *controlServer) load() error {
	s.saved = nil
	s.known = make(map[ipn.ProfileID]origin)
	data, err := s.read(originsKey)
	if !errors.Is(err, ipn.ErrStateNotExist) {
		var saved map[ipn.ProfileID]origin
		if err == nil && json.Unmarshal(data, &saved) == nil && saved != nil {
			s.known = maps.Clone(saved)
			s.saved = saved
		}
		return err
	}
	data, err = s.read(ipn.KnownProfilesStateKey)
	if errors.Is(err, ipn.ErrStateNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var old map[ipn.ProfileID]struct{ Key ipn.StateKey }
	if err := json.Unmarshal(data, &old); err != nil {
		return err
	}
	for id, p := range old {
		data, err := s.read(p.Key)
		if err != nil && !errors.Is(err, ipn.ErrStateNotExist) {
			return err
		}
		if o := profileOrigin(data); o != (origin{}) {
			s.known[id] = o
		}
	}
	if s.commit() {
		return nil
	}
	if st, ok := s.store.(*ProfileStore); ok {
		// A manual stop can still be saved. Protect just the original
		// identity until its independent copy is durable.
		keys := make(map[ipn.StateKey]origin, len(s.known))
		for id, o := range s.known {
			keys[old[id].Key] = o
		}
		st.pending.Store(&migration{server: s, profiles: keys})
	}
	return nil
}

// Keep the observed and durable bindings separate across a failed write.
// The VPN may already be paused, so logout must also retry pending writes.
func (s *controlServer) commit() bool {
	if maps.Equal(s.known, s.saved) {
		return true
	}
	data, err := json.Marshal(s.known)
	if err != nil || s.store.WriteState(originsKey, data) != nil {
		return false
	}
	s.saved = maps.Clone(s.known)
	return true
}

func (s *controlServer) record(id ipn.ProfileID, candidate origin) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.known[id].Node != candidate.Node {
		s.known[id] = candidate
	}
	s.commit()
}

func (s *controlServer) Init(h ipnext.Host) error {
	h.Hooks().ProfileStateChange.Add(func(ipn.LoginProfileView, ipn.PrefsView, bool) {
		s.mu.Lock()
		defer s.mu.Unlock()
		s.commit()
	})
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
	s.commit()
	wanted := fingerprint(owner.node, owner.control)
	return s.known[owner.profile] == wanted && s.saved[owner.profile] == wanted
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
	for id, prior := range before {
		if s.known[id] == prior {
			delete(s.known, id)
		}
	}
	s.commit()
}
