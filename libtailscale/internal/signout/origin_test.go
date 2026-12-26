// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"bytes"
	"encoding/json"
	"errors"
	"path/filepath"
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/ipn/store"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/persist"
)

func loadServer(t *testing.T, st ipn.StateStore) *controlServer {
	t.Helper()
	s := &controlServer{store: st}
	if err := s.load(); err != nil {
		t.Fatal(err)
	}
	return s
}

func TestUpgradeServerBinding(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state")
	openStore := func() store.ExportableStore {
		t.Helper()
		st, err := store.NewFileStore(logger.Discard, path)
		if err != nil {
			t.Fatal(err)
		}
		return st.(store.ExportableStore)
	}
	disk := &migrationStore{ExportableStore: openStore()}
	st := &ProfileStore{ExportableStore: disk}
	node := key.NewNode()
	original := identity{profile: "1234", node: node.Public(), control: "https://first.example"}
	changed := original
	changed.control = "https://second.example"
	const profileKey = "profile-1234"
	writeProfile := func(url string, running bool) error {
		t.Helper()
		data, err := json.Marshal(map[ipn.ProfileID]ipn.LoginProfile{original.profile: {ID: original.profile, Key: profileKey, ControlURL: url}})
		if err != nil {
			t.Fatal(err)
		}
		// Android persists the attestation key as a Keystore ID. Migration must
		// not require loading that key or initializing its platform interface.
		prefs, err := json.Marshal(map[string]any{"ControlURL": url, "WantRunning": running, "Config": map[string]any{
			"PrivateNodeKey": node, "AttestationKey": "test-keystore-id",
		}})
		if err != nil {
			t.Fatal(err)
		}
		if err := st.WriteState(ipn.KnownProfilesStateKey, data); err != nil {
			t.Fatal(err)
		}
		return st.WriteState(profileKey, prefs)
	}
	if err := writeProfile(original.control, false); err != nil {
		t.Fatal(err)
	}
	disk.blocked = true
	first := loadServer(t, st)
	if first.matches(original) {
		t.Fatal("accepted a binding before its migration was saved")
	}
	// Android can apply policy before extension callbacks are initialized.
	// Keep the old URL on disk while allowing manual stop and unrelated writes.
	if err := st.WriteState("unrelated", []byte("ok")); err != nil {
		t.Fatal(err)
	}
	if err := writeProfile(original.control, true); err != nil {
		t.Fatal(err)
	}
	if err := writeProfile(original.control, false); err != nil {
		t.Fatalf("failed to save a manual stop: %v", err)
	}
	before, err := st.ReadState(profileKey)
	if err != nil || !bytes.Contains(before, []byte(`"WantRunning":false`)) {
		t.Fatal("manual stop did not persist")
	}
	if err := writeProfile(changed.control, false); err == nil {
		t.Fatal("rewrote the profile before preserving its server")
	}
	if after, err := openStore().ReadState(profileKey); err != nil || !bytes.Equal(before, after) {
		t.Fatal("lost the original profile during the failed migration")
	}
	// The profile manager keeps a rejected policy URL in memory. A later
	// manual stop will include that URL even though it failed to persist.
	if err := writeProfile(original.control, true); err != nil {
		t.Fatal(err)
	}
	if err := writeProfile(changed.control, true); err == nil {
		t.Fatal("accepted a control server change during a failed migration")
	}
	// A replacement login cannot change the old account's running state.
	running, err := st.ReadState(profileKey)
	if err != nil {
		t.Fatal(err)
	}
	other := &ipn.Prefs{ControlURL: changed.control, Persist: &persist.Persist{PrivateNodeKey: key.NewNode()}}
	if err := st.WriteState(profileKey, other.ToBytes()); err == nil {
		t.Fatal("accepted a different login during a failed migration")
	}
	if after, err := openStore().ReadState(profileKey); err != nil || !bytes.Equal(running, after) {
		t.Fatal("another login modified the original profile")
	}
	if err := writeProfile(changed.control, false); err == nil {
		t.Fatal("reported success while the managed URL still could not be saved")
	}
	stopped, err := openStore().ReadState(profileKey)
	if err != nil || !bytes.Equal(stopped, before) {
		t.Fatal("restarting lost a manual stop following a managed URL change")
	}
	disk.blocked = false
	if err := writeProfile(changed.control, false); err != nil {
		t.Fatal(err)
	}
	next := loadServer(t, openStore())
	next.record(changed.profile, fingerprint(changed.node, changed.control))
	if !next.matches(original) || next.matches(changed) {
		t.Fatal("adopted edited prefs on restart")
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
	if err := st.WriteState(originsKey, []byte("invalid")); err != nil {
		t.Fatal(err)
	}
	damaged := loadServer(t, st)
	if damaged.matches(original) || damaged.matches(changed) {
		t.Fatal("accepted corrupt storage")
	}
	damaged.record(different.profile, fingerprint(different.node, different.control))
	if !damaged.matches(different) {
		t.Fatal("a new login could not replace invalid storage")
	}
}

type migrationStore struct {
	store.ExportableStore
	blocked bool
}

func (s *migrationStore) WriteState(k ipn.StateKey, data []byte) error {
	if s.blocked && k == originsKey {
		return errors.New("cannot save migration")
	}
	return s.ExportableStore.WriteState(k, data)
}

type unavailableStore struct{ ipn.StateStore }

func (unavailableStore) WriteState(ipn.StateKey, []byte) error {
	return errors.New("storage unavailable")
}

func TestServerBindingCommit(t *testing.T) {
	store := new(mem.Store)
	s := loadServer(t, store)
	first := identity{profile: "1", node: key.NewNode().Public(), control: "https://first.example"}
	second := identity{profile: "2", node: key.NewNode().Public(), control: "https://second.example"}
	s.record(first.profile, fingerprint(first.node, first.control))
	s.store = unavailableStore{store}
	s.record(second.profile, fingerprint(second.node, second.control))
	if !s.matches(first) || s.matches(second) {
		t.Fatal("a failed write changed the verified accounts")
	}
	s.store = store
	if !s.matches(second) {
		t.Fatal("logout could not retry the write after control paused")
	}
	s = loadServer(t, store)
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
	s = loadServer(t, store)
	if s.matches(first) || s.matches(second) || !s.matches(reauthenticated) {
		t.Fatal("cleanup removed a new registration or kept the old one")
	}
}

type failedRead struct {
	ipn.StateStore
	key      ipn.StateKey
	failures int
}

func (s *failedRead) ReadState(k ipn.StateKey) ([]byte, error) {
	if k == s.key && s.failures > 0 {
		s.failures--
		return nil, errors.New("state cannot be read")
	}
	return s.StateStore.ReadState(k)
}

func TestServerBindingRead(t *testing.T) {
	st := new(mem.Store)
	if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`)); err != nil {
		t.Fatal(err)
	}
	account := func(id ipn.ProfileID, url string) identity {
		t.Helper()
		node := key.NewNode()
		p := &ipn.Prefs{ControlURL: url, Persist: &persist.Persist{PrivateNodeKey: node}}
		if err := st.WriteState("profile-"+ipn.StateKey(id), p.ToBytes()); err != nil {
			t.Fatal(err)
		}
		return identity{profile: id, node: node.Public(), control: url}
	}
	first := account("1", "https://first.example")
	second := account("2", "https://second.example")

	// Never publish a partial migration if one profile remains unreadable.
	unreadable := &controlServer{store: &failedRead{st, "profile-2", 2}}
	if err := unreadable.load(); err == nil {
		t.Fatal("startup allowed a partial migration")
	}
	if _, err := st.ReadState(originsKey); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("a partial migration was saved")
	}
	if !loadServer(t, &failedRead{st, "profile-2", 1}).matches(second) {
		t.Fatal("migration skipped the stopped account after one read failure")
	}
	// A later startup can fail to read the bindings themselves. A map
	// update from the active account must not erase the stopped account.
	active := loadServer(t, &failedRead{st, originsKey, 1})
	first.node = key.NewNode().Public()
	active.record(first.profile, fingerprint(first.node, first.control))
	reopened := loadServer(t, st)
	if !reopened.matches(first) || !reopened.matches(second) {
		t.Fatal("lost a login server after a temporary read failure")
	}
}
