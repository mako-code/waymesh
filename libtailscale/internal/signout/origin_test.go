// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"encoding/json"
	"errors"
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/types/key"
	"tailscale.com/types/persist"
)

func TestUpgradeServerBinding(t *testing.T) {
	store := new(mem.Store)
	node := key.NewNode()
	original := identity{profile: "1234", node: node.Public(), control: "https://first.example"}
	writeProfile := func(url string) {
		t.Helper()
		data, err := json.Marshal(map[ipn.ProfileID]ipn.LoginProfile{original.profile: {ID: original.profile, Key: "profile-1234", ControlURL: url}})
		if err != nil {
			t.Fatal(err)
		}
		prefs := ipn.Prefs{ControlURL: url, Persist: &persist.Persist{PrivateNodeKey: node}}
		if err := store.WriteState("profile-1234", prefs.ToBytes()); err != nil {
			t.Fatal(err)
		}
		if err := store.WriteState(ipn.KnownProfilesStateKey, data); err != nil {
			t.Fatal(err)
		}
	}
	writeProfile(original.control)
	first := &controlServer{store: store}
	first.load()
	if !first.matches(original) {
		t.Fatal("lost a stopped account during upgrade")
	}
	equivalent := original
	equivalent.control += "/"
	if !first.matches(equivalent) {
		t.Error("a trailing slash changed the server")
	}
	different := original
	different.node = key.NewNode().Public()
	if first.matches(different) {
		t.Error("accepted a different node before reauthentication")
	}
	changed := original
	changed.control = "https://second.example"
	writeProfile(changed.control)
	next := &controlServer{store: store}
	next.load()
	next.record(changed.profile, fingerprint(changed.node, changed.control))
	if !next.matches(original) || next.matches(changed) {
		t.Fatal("adopted edited prefs on restart")
	}
	if err := store.WriteState(originsKey, []byte("invalid")); err != nil {
		t.Fatal(err)
	}
	damaged := &controlServer{store: store}
	damaged.load()
	if damaged.matches(original) || damaged.matches(changed) {
		t.Fatal("accepted corrupt storage")
	}
	damaged.record(different.profile, fingerprint(different.node, different.control))
	if !damaged.matches(different) {
		t.Fatal("a new login could not replace invalid storage")
	}
}

type unavailableStore struct{ ipn.StateStore }

func (unavailableStore) WriteState(ipn.StateKey, []byte) error {
	return errors.New("storage unavailable")
}

func TestServerBindingCommit(t *testing.T) {
	store := new(mem.Store)
	s := &controlServer{store: store}
	s.load()
	first := identity{profile: "1", node: key.NewNode().Public(), control: "https://first.example"}
	second := identity{profile: "2", node: key.NewNode().Public(), control: "https://second.example"}
	s.record(first.profile, fingerprint(first.node, first.control))
	s.store = unavailableStore{store}
	s.record(second.profile, fingerprint(second.node, second.control))
	if !s.matches(first) || s.matches(second) {
		t.Fatal("a failed write changed the verified accounts")
	}
	s.store = store
	s.record(second.profile, fingerprint(second.node, second.control))
	s.load()
	if !s.matches(first) || !s.matches(second) {
		t.Fatal("a later update did not persist both logins")
	}

	// Simulate a new login reusing a removed profile ID while the backend
	// returns an earlier, empty profile list.
	reauthenticated := second
	reauthenticated.node = key.NewNode().Public()
	s.prune(func() []ipn.LoginProfileView {
		s.record(second.profile, fingerprint(reauthenticated.node, reauthenticated.control))
		return nil
	})
	s.load()
	if s.matches(first) || s.matches(second) || !s.matches(reauthenticated) {
		t.Fatal("cleanup removed a new registration or kept the old one")
	}
}
