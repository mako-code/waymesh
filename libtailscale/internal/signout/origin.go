// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"bytes"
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

// A retry copy is separate from the last complete record. An entry with
// no server marks a damaged binding that still needs reauthorization.
func pendingKey(id ipn.ProfileID) ipn.StateKey {
	return originsKey + "-pending-" + ipn.StateKey(id)
}

type origin struct {
	Node, Server [sha256.Size]byte
}

func (o origin) bytes() []byte {
	data, _ := json.Marshal(o) // two fixed-size byte arrays
	return data
}

// Decode entries separately so a damaged entry cannot discard a valid
// binding. Unmarshaling into fixed arrays would silently pad short values.
func decodeOrigins(data []byte) (map[ipn.ProfileID]origin, bool) {
	var raw map[ipn.ProfileID]json.RawMessage
	saved := make(map[ipn.ProfileID]origin)
	if json.Unmarshal(data, &raw) != nil || raw == nil {
		return saved, true
	}
	for id, entry := range raw {
		var o struct{ Node, Server []byte }
		if json.Unmarshal(entry, &o) != nil || len(o.Node) != sha256.Size || len(o.Server) != sha256.Size {
			continue
		}
		v := origin{[sha256.Size]byte(o.Node), [sha256.Size]byte(o.Server)}
		if v.Node != ([sha256.Size]byte{}) && v.Server != ([sha256.Size]byte{}) {
			saved[id] = v
		}
	}
	return saved, len(saved) != len(raw)
}

// ProfileStore preserves login servers while their independent copy is
// pending, even before the backend has initialized its extension hooks.
type ProfileStore struct {
	store.ExportableStore
	server atomic.Pointer[controlServer]
}

func (s *ProfileStore) WriteState(k ipn.StateKey, data []byte) error {
	// Always allow explicit deletions so a broken account can be removed.
	if c := s.server.Load(); c != nil && data != nil {
		c.mu.Lock()
		defer c.mu.Unlock()
		block := func(old origin) error {
			return errors.Join(errors.New("cannot replace profile before saving its login server"), s.saveStop(k, old, data))
		}
		if id, ok := c.pending[k]; ok && !c.commit() {
			old := c.known[id]
			if old == (origin{}) {
				// The retry record alone may be unreadable. A stop that
				// preserves the saved identity is still safe.
				before, err := s.ReadState(k)
				old = profileOrigin(before)
				if err != nil || old == (origin{}) {
					return errors.Join(errors.New("cannot read original profile"), err)
				}
			}
			if old != profileOrigin(data) {
				return block(old)
			}
		}
		// Before the first map the saved profile is the only copy of the
		// login server. A new node can replace it, a policy edit cannot.
		for _, original := range c.unverified {
			if original.key == k && original.Server != ([sha256.Size]byte{}) {
				if next := profileOrigin(data); next.Node == original.Node && next != original.origin {
					return block(original.origin)
				}
				break
			}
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

	// A pending profile with a zero origin has not been read yet. Never
	// let an update fill in its server before reading the original.
	pending map[ipn.StateKey]ipn.ProfileID
	// A login interrupted before its first map must still confirm the
	// original server. A zero server means only a new node can repair it.
	unverified map[ipn.ProfileID]unconfirmedProfile
	damaged    bool
}

type unconfirmedProfile struct {
	key ipn.StateKey
	origin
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
	o, _ := decodeProfileOrigin(data)
	return o
}

func decodeProfileOrigin(data []byte) (origin, error) {
	var prefs struct {
		ControlURL string
		Config     struct{ PrivateNodeKey key.NodePrivate }
	}
	if err := json.Unmarshal(data, &prefs); err != nil || prefs.Config.PrivateNodeKey.IsZero() {
		return origin{}, err
	}
	saved := ipn.Prefs{ControlURL: prefs.ControlURL}
	return fingerprint(prefs.Config.PrivateNodeKey.Public(), saved.ControlURLOrDefault(policyclient.NoPolicyClient{})), nil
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
	s.saved, s.damaged = nil, false
	s.known = make(map[ipn.ProfileID]origin)
	s.pending = make(map[ipn.StateKey]ipn.ProfileID)
	s.unverified = make(map[ipn.ProfileID]unconfirmedProfile)
	data, err := s.read(originsKey)
	if err == nil {
		// A corrupt record is not a first upgrade. Only a missing
		// originsKey leaves saved nil and permits migration from prefs.
		s.saved, s.damaged = decodeOrigins(data)
		s.known = maps.Clone(s.saved)
	} else if !errors.Is(err, ipn.ErrStateNotExist) {
		return err
	}
	var old map[ipn.ProfileID]struct{ Key ipn.StateKey }
	data, err = s.read(ipn.KnownProfilesStateKey)
	if err == nil {
		if err := json.Unmarshal(data, &old); err != nil {
			return err
		}
	} else if !errors.Is(err, ipn.ErrStateNotExist) {
		return err
	}
	for id, p := range old {
		s.pending[p.Key] = id
		s.known[id] = origin{}
	}
	st, _ := s.store.(*ProfileStore)
	if st != nil {
		// Origin writes already hold mu and must bypass the profile guard.
		s.store = st.ExportableStore
	}
	s.commit()
	if st != nil {
		st.server.Store(s)
	}
	return nil
}

// Only import editable preferences on the first upgrade. Once an origins
// record exists, a missing entry needs a matching retry copy or a map
// from the login's own server.
func (s *controlServer) readProfile(id ipn.ProfileID, k ipn.StateKey) (origin, error) {
	previous, known := s.saved[id]
	var retry []byte
	if s.saved != nil {
		var err error
		retry, err = s.read(pendingKey(id))
		if errors.Is(err, ipn.ErrStateNotExist) {
			if known {
				return previous, nil
			}
		} else if err != nil {
			return origin{}, err
		}
	}
	data, err := s.read(k)
	if errors.Is(err, ipn.ErrStateNotExist) {
		return previous, nil
	}
	if err != nil {
		return origin{}, err
	}
	o, err := decodeProfileOrigin(data)
	if err != nil || s.saved == nil {
		return o, err
	}
	if o == (origin{}) || previous.Node == o.Node {
		return previous, nil
	}
	if bytes.Equal(retry, o.bytes()) {
		return o, nil
	}
	if s.damaged || retry != nil {
		o.Server = [sha256.Size]byte{}
		// Once another login repairs originsKey, this profile must not
		// look like a new login interrupted before its first map.
		if retry == nil {
			if err := s.store.WriteState(pendingKey(id), o.bytes()); err != nil {
				return origin{}, err
			}
		}
	}
	s.unverified[id] = unconfirmedProfile{k, o}
	return previous, nil
}

// Keep the observed and durable bindings separate across a failed write.
// The VPN may already be paused, so logout must also retry pending writes.
func (s *controlServer) commit() bool {
	for k, id := range s.pending {
		if old, ok := s.known[id]; !ok {
			// A user can remove an unreadable profile.
			delete(s.pending, k)
			if s.saved != nil {
				_ = s.store.WriteState(pendingKey(id), nil)
			}
		} else if old == (origin{}) {
			o, err := s.readProfile(id, k)
			if err != nil {
				continue
			}
			if o == (origin{}) {
				delete(s.known, id)
			} else {
				s.known[id] = o
			}
			if o == s.saved[id] {
				delete(s.pending, k)
			}
		}
	}
	if !maps.Equal(s.known, s.saved) {
		// Never publish a partial migration, even if a damaged profile
		// index named the same storage key twice.
		for _, o := range s.known {
			if o == (origin{}) {
				return false
			}
		}
		data, err := json.Marshal(s.known)
		if err != nil || s.store.WriteState(originsKey, data) != nil {
			return false
		}
		if s.saved != nil {
			for _, id := range s.pending {
				_ = s.store.WriteState(pendingKey(id), nil)
			}
		}
		s.saved = maps.Clone(s.known)
	}
	clear(s.pending)
	return true
}

func (s *controlServer) record(profile ipn.LoginProfileView, candidate origin) {
	s.mu.Lock()
	defer s.mu.Unlock()
	id := profile.ID()
	if old, ok := s.known[id]; ok && old == (origin{}) {
		// Check the original before treating a map as reauthorization.
		s.commit()
		if old, ok := s.known[id]; ok && old == (origin{}) {
			return
		}
	}
	old := s.known[id]
	unverified := s.unverified[id].origin
	if old.Node == candidate.Node || (unverified.Node == candidate.Node && unverified != candidate) {
		s.commit()
		return
	}
	// A map can arrive even if writing the login preferences failed.
	// Never publish a binding for a node that isn't saved in this profile.
	data, err := s.read(profile.Key())
	if err != nil || profileOrigin(data).Node != candidate.Node {
		s.commit()
		return
	}
	delete(s.unverified, id)
	s.known[id] = candidate
	if !s.commit() {
		s.pending[profile.Key()] = id
		if s.saved != nil {
			_ = s.store.WriteState(pendingKey(id), candidate.bytes())
		}
	} else if unverified != (origin{}) {
		_ = s.store.WriteState(pendingKey(id), nil)
	}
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
			s.record(profile, fingerprint(n.Key(), server))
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
	for id := range s.unverified {
		before[id] = s.known[id]
	}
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
			if _, ok := s.unverified[id]; ok {
				delete(s.unverified, id)
				_ = s.store.WriteState(pendingKey(id), nil)
			}
		}
	}
	s.commit()
}
