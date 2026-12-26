// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"bytes"
	"encoding/json"
	"errors"
	"iter"
	"path/filepath"
	"sync"
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/ipn/store"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/persist"
)

func (a identity) loginProfile() ipn.LoginProfileView {
	return (&ipn.LoginProfile{ID: a.profile, Key: "profile-" + ipn.StateKey(a.profile)}).View()
}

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
	testUpgradeServerBinding(t, func() ipn.StateStore {
		t.Helper()
		st, err := store.NewFileStore(logger.Discard, path)
		if err != nil {
			t.Fatal(err)
		}
		return st
	})
}

func TestUpgradeServerBindingInMemory(t *testing.T) {
	st := new(mem.Store)
	testUpgradeServerBinding(t, func() ipn.StateStore { return st })
}

func testUpgradeServerBinding(t *testing.T, openStore func() ipn.StateStore) {
	disk := &migrationStore{StateStore: openStore()}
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
	next.record(changed.loginProfile(), fingerprint(changed.node, changed.control))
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
	damaged.record(different.loginProfile(), fingerprint(different.node, different.control))
	if damaged.matches(different) {
		t.Fatal("accepted a replacement whose preferences weren't saved")
	}
	different, _ = testProfile(t, st, different.profile, different.control)
	damaged.record(different.loginProfile(), fingerprint(different.node, different.control))
	if !damaged.matches(different) {
		t.Fatal("a new login could not replace invalid storage")
	}
}

type migrationStore struct {
	ipn.StateStore
	blocked      bool
	readFailures map[ipn.StateKey]int // negative for a persistent error
}

func (*migrationStore) All() iter.Seq2[ipn.StateKey, []byte] { panic("unexpected store enumeration") }

func (s *migrationStore) ReadState(k ipn.StateKey) ([]byte, error) {
	if n := s.readFailures[k]; n != 0 {
		if n > 0 {
			s.readFailures[k]--
		}
		return nil, errors.New("state cannot be read")
	}
	return s.StateStore.ReadState(k)
}

func (s *migrationStore) WriteState(k ipn.StateKey, data []byte) error {
	if s.blocked && k == originsKey {
		return errors.New("cannot save migration")
	}
	return s.StateStore.WriteState(k, data)
}

type unavailableStore struct{ ipn.StateStore }

func (unavailableStore) WriteState(ipn.StateKey, []byte) error {
	return errors.New("storage unavailable")
}

func TestServerBindingCommit(t *testing.T) {
	store := new(mem.Store)
	s := loadServer(t, store)
	first, _ := testProfile(t, store, "1", "https://first.example")
	second, _ := testProfile(t, store, "2", "https://second.example")
	s.record(first.loginProfile(), fingerprint(first.node, first.control))
	s.store = unavailableStore{store}
	s.record(second.loginProfile(), fingerprint(second.node, second.control))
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
	var reauthenticated identity
	s.prune(func() []ipn.LoginProfileView {
		reauthenticated, _ = testProfile(t, store, second.profile, second.control)
		s.record(second.loginProfile(), fingerprint(reauthenticated.node, reauthenticated.control))
		return nil
	})
	s = loadServer(t, store)
	if s.matches(first) || s.matches(second) || !s.matches(reauthenticated) {
		t.Fatal("cleanup removed a new registration or kept the old one")
	}
}

func TestServerBindingRead(t *testing.T) {
	st := &migrationStore{StateStore: new(mem.Store), readFailures: make(map[ipn.StateKey]int)}
	if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`)); err != nil {
		t.Fatal(err)
	}
	first, _ := testProfile(t, st, "1", "https://first.example")
	second, _ := testProfile(t, st, "2", "https://second.example")

	// A stopped account must not prevent startup. Keep the migration
	// unpublished until the account becomes readable again.
	st.readFailures["profile-2"] = 2
	unreadable := loadServer(t, st)
	if _, err := st.ReadState(originsKey); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("a partial migration was saved")
	}
	if !unreadable.matches(first) || !unreadable.matches(second) {
		t.Fatal("did not retry migration when storage recovered")
	}
	if err := st.WriteState(originsKey, nil); err != nil {
		t.Fatal(err)
	}
	st.readFailures["profile-2"] = 1
	if !loadServer(t, st).matches(second) {
		t.Fatal("migration skipped the stopped account after one read failure")
	}
	// A later startup can fail to read the bindings themselves. A map
	// update from the active account must not erase the stopped account.
	st.readFailures[originsKey] = 1
	active := loadServer(t, st)
	first, _ = testProfile(t, st, first.profile, first.control)
	active.record(first.loginProfile(), fingerprint(first.node, first.control))
	reopened := loadServer(t, st)
	if !reopened.matches(first) || !reopened.matches(second) {
		t.Fatal("lost a login server after a temporary read failure")
	}
}

func testProfile(t *testing.T, st ipn.StateStore, id ipn.ProfileID, url string) (identity, *ipn.Prefs) {
	t.Helper()
	node := key.NewNode()
	p := &ipn.Prefs{ControlURL: url, WantRunning: true, Persist: &persist.Persist{PrivateNodeKey: node}}
	if err := st.WriteState("profile-"+ipn.StateKey(id), p.ToBytes()); err != nil {
		t.Fatal(err)
	}
	return identity{profile: id, node: node.Public(), control: url}, p
}

func TestPendingServerMigration(t *testing.T) {
	for _, action := range []string{"recover", "delete", "repair"} {
		t.Run(action, func(t *testing.T) {
			disk := &migrationStore{StateStore: new(mem.Store)}
			st := &ProfileStore{ExportableStore: disk}
			if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`)); err != nil {
				t.Fatal(err)
			}
			first, prefs := testProfile(t, st, "1", "https://first.example")
			second, inactive := testProfile(t, st, "2", "https://second.example")
			before := inactive.ToBytes()
			if action == "repair" {
				if err := disk.WriteState("profile-2", []byte("damaged")); err != nil {
					t.Fatal(err)
				}
			} else {
				disk.readFailures = map[ipn.StateKey]int{"profile-2": -1}
			}
			s := loadServer(t, st)
			if err := st.WriteState("unrelated", []byte("ok")); err != nil {
				t.Fatal(err)
			}
			prefs.WantRunning = false
			if err := st.WriteState("profile-1", prefs.ToBytes()); err != nil {
				t.Fatalf("healthy profile cannot stop: %v", err)
			}
			prefs.ControlURL = "https://edited.example"
			if err := st.WriteState("profile-1", prefs.ToBytes()); err == nil {
				t.Fatal("overwrote the healthy profile's only copy of its original server")
			}
			inactive.ControlURL = prefs.ControlURL
			if err := st.WriteState("profile-2", inactive.ToBytes()); err == nil {
				t.Fatal("overwrote an unreadable profile")
			}
			for _, account := range []identity{first, second} {
				s.record(account.loginProfile(), fingerprint(account.node, prefs.ControlURL))
			}
			// A map can arrive even if saving the replacement prefs failed.
			node := key.NewNode()
			prefs.Persist = &persist.Persist{PrivateNodeKey: node}
			if err := st.WriteState("profile-1", prefs.ToBytes()); err == nil {
				t.Fatal("replaced a profile before migration finished")
			}
			s.record(first.loginProfile(), fingerprint(node.Public(), prefs.ControlURL))
			if s.matches(second) {
				t.Fatal("accepted the unreadable account")
			}
			if _, err := disk.ReadState(originsKey); !errors.Is(err, ipn.ErrStateNotExist) {
				t.Fatal("a later update published an incomplete migration")
			}
			switch action {
			case "delete":
				if err := st.WriteState("profile-2", nil); err != nil {
					t.Fatal(err)
				}
				if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"}}`)); err != nil {
					t.Fatal(err)
				}
				s.prune(func() []ipn.LoginProfileView { return []ipn.LoginProfileView{first.loginProfile()} })
			case "repair":
				if err := disk.WriteState("profile-2", before); err != nil {
					t.Fatal(err)
				}
			case "recover":
				disk.readFailures = nil
			}
			if !s.matches(first) {
				t.Fatal("failed to finish migration after remediation")
			}
			reopened := loadServer(t, disk)
			if !reopened.matches(first) || reopened.matches(second) != (action != "delete") {
				t.Fatal("lost an original binding or restored a deleted account")
			}
		})
	}
}

func TestNewServerBinding(t *testing.T) {
	for _, mode := range []string{"first", "additional", "replacement", "before map", "empty list", "retry unreadable"} {
		t.Run(mode, func(t *testing.T) { testNewServerBinding(t, mode) })
	}
}

func testNewServerBinding(t *testing.T, mode string) {
	disk := &migrationStore{StateStore: new(mem.Store)}
	st := &ProfileStore{ExportableStore: disk}
	s := loadServer(t, st)
	index := `{"1":{"Key":"profile-1"}}`
	var other identity
	if mode == "empty list" {
		// Deleting the last account leaves a valid, empty origins record.
		if err := st.WriteState(originsKey, []byte("{}")); err != nil {
			t.Fatal(err)
		}
	} else if mode == "replacement" {
		old, _ := testProfile(t, st, "1", "https://previous.example")
		s.record(old.loginProfile(), fingerprint(old.node, old.control))
	} else if mode != "first" {
		index = `{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`
		other, _ = testProfile(t, st, "2", "https://other.example")
		s.record(other.loginProfile(), fingerprint(other.node, other.control))
	}
	if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(index)); err != nil {
		t.Fatal(err)
	}
	first, prefs := testProfile(t, st, "1", "https://first.example")
	changed := first
	changed.control = "https://edited.example"
	if mode == "before map" || mode == "empty list" {
		s = loadServer(t, st)
		// Network maps can still arrive after a failed preference write.
		s.record(first.loginProfile(), fingerprint(key.NewNode().Public(), changed.control))
		if _, ok := s.known[first.profile]; ok {
			t.Fatal("published a new binding against the previous preferences")
		}
		prefs.ControlURL = changed.control
		prefs.WantRunning = false
		if err := st.WriteState("profile-1", prefs.ToBytes()); err == nil {
			t.Fatal("lost the original login server before its first map")
		}
		s = loadServer(t, st)
		var saved struct{ WantRunning *bool }
		got, err := st.ReadState("profile-1")
		if err != nil || profileOrigin(got) != fingerprint(first.node, first.control) ||
			json.Unmarshal(got, &saved) != nil || saved.WantRunning == nil || *saved.WantRunning {
			t.Fatal("original account and its manual stop did not survive reboot")
		}
		s.record(changed.loginProfile(), fingerprint(changed.node, changed.control))
		if s.matches(first) || s.matches(changed) {
			t.Fatal("unconfirmed login accepted without its own matching map")
		}
		s.record(first.loginProfile(), fingerprint(first.node, first.control))
		if !loadServer(t, disk).matches(first) {
			t.Fatal("could not finish an interrupted additional login")
		}
		return
	}
	disk.blocked = true
	s.record(first.loginProfile(), fingerprint(first.node, first.control))
	if mode == "retry unreadable" {
		disk.blocked = false
		disk.readFailures = map[ipn.StateKey]int{pendingKey(first.profile): -1}
		s = loadServer(t, st)
		prefs.WantRunning = false
		if err := st.WriteState("profile-1", prefs.ToBytes()); err != nil {
			t.Fatalf("unreadable retry prevented a manual stop: %v", err)
		}
		data, err := disk.ReadState("profile-1")
		if err != nil || !bytes.Equal(data, prefs.ToBytes()) {
			t.Fatal("manual stop did not persist")
		}
	}
	prefs.ControlURL = changed.control
	prefs.WantRunning = false
	if err := st.WriteState("profile-1", prefs.ToBytes()); err == nil {
		t.Fatal("overwrote the new login before its server was saved")
	}
	data, err := disk.ReadState("profile-1")
	var stopped struct{ WantRunning *bool }
	if err != nil || profileOrigin(data) != fingerprint(first.node, first.control) || json.Unmarshal(data, &stopped) != nil || stopped.WantRunning == nil || *stopped.WantRunning {
		t.Fatal("failed to save just the stop against the original new account")
	}
	disk.blocked = false
	disk.readFailures = nil
	reopened := loadServer(t, &ProfileStore{ExportableStore: disk})
	reopened.record(changed.loginProfile(), fingerprint(changed.node, changed.control))
	if !reopened.matches(first) || reopened.matches(changed) || other.profile != "" && !reopened.matches(other) {
		t.Fatal("lost the original login or adopted the edited server after restarting")
	}
	if _, err := disk.ReadState(pendingKey(first.profile)); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatal("retained the temporary origin after a successful save")
	}
	changed, _ = testProfile(t, disk, first.profile, changed.control)
	reopened.record(changed.loginProfile(), fingerprint(changed.node, changed.control))
	if !loadServer(t, disk).matches(changed) || reopened.matches(first) {
		t.Fatal("did not accept reauthorization with a different node")
	}
}

func TestConcurrentServerBindingRetry(t *testing.T) {
	disk := &migrationStore{StateStore: new(mem.Store), blocked: true}
	st := &ProfileStore{ExportableStore: disk}
	s := loadServer(t, st)
	account, prefs := testProfile(t, st, "1", "https://first.example")
	s.record(account.loginProfile(), fingerprint(account.node, account.control))
	disk.blocked = false
	prefs.ControlURL = "https://edited.example"
	var wg sync.WaitGroup
	wg.Go(func() {
		if err := st.WriteState("profile-1", prefs.ToBytes()); err != nil {
			t.Error(err)
		}
	})
	wg.Go(func() { s.record(account.loginProfile(), fingerprint(account.node, prefs.ControlURL)) })
	wg.Go(func() {
		if !s.matches(account) {
			t.Error("failed to retry saving the account")
		}
	})
	wg.Wait()
	if !loadServer(t, disk).matches(account) {
		t.Fatal("lost a new login during concurrent retry")
	}
}

func TestCorruptServerBinding(t *testing.T) {
	for _, invalid := range []string{"invalid", "null", `{"1":{}}`, `{"1":{"Node":[1],"Server":[2]}}`} {
		t.Run(invalid, func(t *testing.T) { testCorruptServerBinding(t, invalid) })
	}
}

func TestDamagedServerBindingWithSibling(t *testing.T) {
	st := new(mem.Store)
	if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`)); err != nil {
		t.Fatal(err)
	}
	good, _ := testProfile(t, st, "1", "https://first.example")
	lost, _ := testProfile(t, st, "2", "https://second.example")
	binding := fingerprint(good.node, good.control)
	data, err := json.Marshal(map[string]any{"1": binding, "2": "broken"})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.WriteState(originsKey, data); err != nil {
		t.Fatal(err)
	}
	if err := st.WriteState(pendingKey(lost.profile), binding.bytes()); err != nil {
		t.Fatal(err)
	}
	s := loadServer(t, st)
	s.record(lost.loginProfile(), fingerprint(lost.node, lost.control))
	if !s.matches(good) || s.matches(lost) {
		t.Fatal("damaged entry affected its sibling or accepted a stale retry")
	}
	lost, _ = testProfile(t, st, lost.profile, lost.control)
	s.record(lost.loginProfile(), fingerprint(lost.node, lost.control))
	reopened := loadServer(t, st)
	if !reopened.matches(good) || !reopened.matches(lost) {
		t.Fatal("repair discarded a valid binding")
	}
}

func testCorruptServerBinding(t *testing.T, invalid string) {
	st := new(mem.Store)
	if err := st.WriteState(ipn.KnownProfilesStateKey, []byte(`{"1":{"Key":"profile-1"},"2":{"Key":"profile-2"}}`)); err != nil {
		t.Fatal(err)
	}
	old, _ := testProfile(t, st, "1", "https://edited.example")
	other, _ := testProfile(t, st, "2", "https://other.example")
	if err := st.WriteState(originsKey, []byte(invalid)); err != nil {
		t.Fatal(err)
	}
	s := loadServer(t, st)
	s.record(old.loginProfile(), fingerprint(old.node, old.control))
	if s.matches(old) || loadServer(t, st).matches(old) {
		t.Fatal("trusted existing preferences after the original binding was lost")
	}
	next, _ := testProfile(t, st, old.profile, "https://new.example")
	s.record(next.loginProfile(), fingerprint(next.node, next.control))
	reopened := loadServer(t, st)
	if !reopened.matches(next) {
		t.Fatal("could not repair corrupt storage with a new login")
	}
	reopened.record(other.loginProfile(), fingerprint(other.node, other.control))
	if reopened.matches(other) {
		t.Fatal("repairing one account turned a damaged sibling into a fresh login")
	}
}
