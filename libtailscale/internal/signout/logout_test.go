// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
)

func TestInterruptedLogout(t *testing.T) {
	for _, failure := range []string{"cancellation", "timeout", "rate limit", "key timeout", "key rate limit"} {
		t.Run(failure, func(t *testing.T) { testLogout(t, failure) })
	}
}

func testLogout(t *testing.T, failure string) {
	keyFailure := failure == "key timeout" || failure == "key rate limit"
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	first, interrupt := context.WithCancel(ctx)
	defer interrupt()

	type registration struct {
		addr     string
		node     key.NodePublic
		expiring bool
	}
	var mu sync.Mutex
	var calls []registration
	signingIn := make(chan key.NodePublic, 1)
	control := &testcontrol.Server{
		DERPMap:   &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{}},
		AllOnline: true,
	}
	// Stall a real expiration request. A raw connection read could just be a map update.
	control.MaybeRejectRequest = func(r *http.Request) (int, string, string) {
		if r.URL.Path != "/machine/register" {
			return 0, "", ""
		}
		body, err := io.ReadAll(r.Body)
		r.Body.Close()
		r.Body = io.NopCloser(bytes.NewReader(body))
		var req tailcfg.RegisterRequest
		if err != nil || json.Unmarshal(body, &req) != nil {
			return http.StatusBadRequest, "", "invalid registration"
		}
		if failure == "rate limit" && !req.OldNodeKey.IsZero() && req.Expiry.IsZero() {
			signingIn <- req.OldNodeKey
			select {
			case <-ctx.Done():
			case <-r.Context().Done():
			}
			return http.StatusRequestTimeout, "", "abandoned sign-in"
		}
		mu.Lock()
		calls = append(calls, registration{r.RemoteAddr, req.NodeKey, !req.Expiry.IsZero() && req.Expiry.Before(time.Now())})
		n := len(calls)
		mu.Unlock()
		if n != 2 || keyFailure {
			return 0, "", ""
		}
		switch failure {
		case "rate limit":
			return http.StatusTooManyRequests, "30", "try later"
		case "cancellation":
			interrupt()
		}
		select {
		case <-ctx.Done():
		case <-r.Context().Done():
		}
		return http.StatusRequestTimeout, "", "interrupted logout"
	}
	var blockKey atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/key" && blockKey.CompareAndSwap(true, false) {
			if failure == "key rate limit" {
				w.WriteHeader(http.StatusTooManyRequests)
				w.(http.Flusher).Flush()
			}
			select {
			case <-ctx.Done():
			case <-r.Context().Done():
			}
			return
		}
		control.ServeHTTP(w, r)
	}))
	defer srv.Close()
	s := &tsnet.Server{Dir: t.TempDir(), ControlURL: srv.URL, Hostname: "logout-test"}
	defer s.Close()
	lc, err := s.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	// No external DERP is needed. Starting means the node is registered.
	w, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		t.Fatal(err)
	}
	for {
		n, err := w.Next()
		if err != nil {
			t.Fatal(err)
		}
		if n.State != nil && (*n.State == ipn.Starting || *n.State == ipn.Running) {
			break
		}
	}
	w.Close()
	b := tsnet.TestHooks.LocalBackend(s)
	// An expired session can still have WantRunning set when Android logs out.
	if failure != "rate limit" {
		if _, err := b.EditPrefs(&ipn.MaskedPrefs{WantRunningSet: true}); err != nil {
			t.Fatal(err)
		}
	}
	h := Wrap(http.NotFoundHandler(), b).(*handler)
	owner := h.current()
	if owner.profile == "" || owner.node.IsZero() {
		t.Fatal("missing initial profile or node key")
	}
	if failure == "timeout" || keyFailure {
		h.firstAttempt = 2 * time.Second
	}
	request := func(ctx context.Context, want int) {
		t.Helper()
		r := httptest.NewRequestWithContext(ctx, http.MethodPost, "/localapi/v0/logout", nil)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("logout returned %d, want %d", w.Code, want)
		}
	}
	rejectServerChange := func() {
		t.Helper()
		setServer := func(url string) {
			t.Helper()
			if _, err := b.EditPrefs(&ipn.MaskedPrefs{
				ControlURLSet: true,
				Prefs:         ipn.Prefs{ControlURL: url},
			}); err != nil {
				t.Fatal(err)
			}
		}
		var diverted atomic.Bool
		other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			diverted.Store(true)
			w.WriteHeader(http.StatusBadRequest)
		}))
		defer other.Close()
		setServer(other.URL)
		changed := h.current()
		if changed.profile != owner.profile || changed.node != owner.node || changed.control != other.URL {
			t.Fatal("expected only the control server to change")
		}
		request(ctx, http.StatusBadGateway)
		// Starting a login on another server still preserves the previous
		// node until authentication completes.
		prefs := b.Prefs().AsStruct()
		prefs.WantRunning = true
		prefs.LoggedOut = true
		if err := b.Start(ipn.Options{UpdatePrefs: prefs}); err != nil {
			t.Fatal(err)
		}
		request(ctx, http.StatusBadGateway)
		if diverted.Load() {
			t.Fatal("sent a logout to a different control server")
		}
		setServer(srv.URL)
		if err := b.Start(ipn.Options{}); err != nil {
			t.Fatal(err)
		}
	}
	if failure == "key rate limit" {
		rejectServerChange()
	}
	blockKey.Store(keyFailure)
	if failure != "timeout" && failure != "key timeout" {
		request(first, http.StatusBadGateway)
		if h.current() != owner || b.Prefs().WantRunning() {
			t.Fatal("interrupted logout changed the account or restarted the VPN")
		}
		if failure == "cancellation" || failure == "rate limit" {
			// Reload the saved profile instead of relying on the live backend copy.
			if err := b.NewProfile(); err != nil {
				t.Fatal(err)
			}
			if err := b.SwitchProfile(owner.profile); err != nil {
				t.Fatal(err)
			}
		}
		switch failure {
		case "rate limit":
			// Android starts a new login with WantRunning set. If the user
			// backs out before authenticating, they can still choose Log out.
			prefs := b.Prefs().AsStruct()
			prefs.WantRunning = true
			if err := b.Start(ipn.Options{UpdatePrefs: prefs}); err != nil {
				t.Fatal(err)
			}
			if err := b.StartLoginInteractive(ctx); err != nil {
				t.Fatal(err)
			}
			select {
			case old := <-signingIn:
				if old != owner.node {
					t.Fatal("reauthentication used the wrong account")
				}
			case <-ctx.Done():
				t.Fatal("interactive sign-in never reached control")
			}
			if !b.Prefs().WantRunning() || b.State() != ipn.NeedsLogin {
				t.Fatalf("expected unfinished login, got %v", b.State())
			}
		case "key rate limit":
			rejectServerChange()
		}
		if h.current() != owner {
			t.Fatal("lost the original account before manual retry")
		}
	}
	request(ctx, http.StatusNoContent)
	if len(b.ListProfiles()) != 0 {
		t.Fatal("profile still present after logout")
	}
	mu.Lock()
	defer mu.Unlock()
	want := 3
	if keyFailure {
		want = 2
		if blockKey.Load() {
			t.Fatal("expected control key fetch")
		}
	}
	if len(calls) != want {
		t.Fatalf("got %d registrations, want %d", len(calls), want)
	}
	for i, call := range calls {
		if call.node != owner.node || call.expiring != (i != 0) {
			t.Fatalf("wrong node or expiration on request %d", i)
		}
		if i > 0 && call.addr == calls[i-1].addr {
			t.Fatalf("request %d reused the old control connection", i)
		}
	}
}

func TestConcurrentAccountRequests(t *testing.T) {
	// Issue a second request while the first is still inside the LocalAPI.
	for _, tc := range []struct {
		method, path             string
		duringSwitch, duringEdit int
	}{
		{"POST", "logout", 409, 409},
		{"POST", "profiles/another", 409, 409},
		{"DELETE", "profiles/another", 409, 409},
		{"PUT", "profiles/", 409, 409},
		{"POST", "start", 409, 409},
		{"POST", "login-interactive", 409, 409},
		{"POST", "reset-auth", 409, 409},
		{"PATCH", "prefs", 409, 204},
		{"GET", "prefs", 204, 204},
		{"GET", "profiles/current", 204, 204},
		{"GET", "status", 204, 204},
	} {
		check := func(method, path string, want int) {
			t.Helper()
			outer := httptest.NewRequest(method, "/localapi/v0/"+path, nil)
			var h http.Handler
			h = Wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r == outer {
					h.ServeHTTP(w, httptest.NewRequest(tc.method, "/localapi/v0/"+tc.path, nil))
					return
				}
				w.WriteHeader(http.StatusNoContent)
			}), nil)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, outer)
			if w.Code != want {
				t.Errorf("%s %s during %s %s returned %d, want %d", tc.method, tc.path, method, path, w.Code, want)
			}
		}
		check("POST", "profiles/current-user", tc.duringSwitch)
		check("PATCH", "prefs", tc.duringEdit)
	}
}
