// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package signout

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
)

// Stall existing control sessions without making the server unreachable.
// This simulates losing the original network while switching VPN routes.
type listener struct {
	net.Listener
	stall   atomic.Bool
	held    chan struct{}
	release chan struct{}
}

type conn struct {
	net.Conn
	l *listener
}

func (l *listener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil || l.stall.Load() {
		return c, err
	}
	return &conn{c, l}, nil
}

func (c *conn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 && c.l.stall.Load() {
		select {
		case c.l.held <- struct{}{}:
		default:
		}
		<-c.l.release
		c.Close()
		return 0, net.ErrClosed
	}
	return n, err
}

func TestInterruptedLogout(t *testing.T) {
	t.Run("manual retry after deadline", func(t *testing.T) { testLogout(t, false) })
	t.Run("automatic retry on fresh connection", func(t *testing.T) { testLogout(t, true) })
}

func testLogout(t *testing.T, automatic bool) {
	control := &testcontrol.Server{DERPMap: &tailcfg.DERPMap{Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{}}, AllOnline: true}
	srv := httptest.NewUnstartedServer(control)
	l := &listener{Listener: srv.Listener, held: make(chan struct{}, 1), release: make(chan struct{})}
	srv.Listener = l
	srv.Start()
	defer srv.Close()
	s := &tsnet.Server{Dir: t.TempDir(), ControlURL: srv.URL, Hostname: "logout-test"}
	defer s.Close()
	defer close(l.release)
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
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
	if _, err := b.EditPrefs(&ipn.MaskedPrefs{WantRunningSet: true}); err != nil {
		t.Fatal(err)
	}
	id := b.CurrentProfile().ID()
	if id == "" {
		t.Fatal("missing profile")
	}
	l.stall.Store(true)
	h := Wrap(http.NotFoundHandler(), b).(*handler)
	h.firstAttempt = time.Second
	request := func(ctx context.Context, want int) {
		t.Helper()
		r := httptest.NewRequestWithContext(ctx, http.MethodPost, "/localapi/v0/logout", nil)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("logout returned %d, want %d", w.Code, want)
		}
	}
	if !automatic {
		short, stop := context.WithTimeout(ctx, 500*time.Millisecond)
		defer stop()
		request(short, http.StatusBadGateway)
		if b.CurrentProfile().ID() != id || b.NodeKey().IsZero() || b.Prefs().WantRunning() {
			t.Fatal("lost the profile or restarted the VPN")
		}
		if err := h.retry(ctx, identity{profile: "other", node: b.NodeKey()}); err == nil {
			t.Fatal("retried against a different profile")
		}
	}
	request(ctx, http.StatusNoContent)
	select {
	case <-l.held:
	default:
		t.Fatal("did not stall the control request")
	}
	if len(b.ListProfiles()) != 0 {
		t.Fatal("profile still present after logout")
	}
}

func TestAccountChangeDuringLogout(t *testing.T) {
	h := Wrap(http.NotFoundHandler(), nil).(*handler)
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, tc := range []struct {
		method, path string
		want         int
	}{
		{"POST", "logout", http.StatusConflict},
		{"POST", "profiles/another", http.StatusConflict},
		{"DELETE", "profiles/another", http.StatusConflict},
		{"PUT", "profiles/", http.StatusConflict},
		{"POST", "start", http.StatusConflict},
		{"POST", "login-interactive", http.StatusConflict},
		{"POST", "reset-auth", http.StatusConflict},
		{"GET", "profiles/current", http.StatusNotFound},
		{"GET", "status", http.StatusNotFound},
	} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(tc.method, "/localapi/v0/"+tc.path, nil))
		if w.Code != tc.want {
			t.Errorf("%s %s returned %d, want %d", tc.method, tc.path, w.Code, tc.want)
		}
	}
}
