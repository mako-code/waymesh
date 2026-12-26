// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

// Package signout handles interrupted logout for Waymesh's in-process LocalAPI.
package signout

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptrace"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnauth"
	"tailscale.com/ipn/ipnext"
	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/syncs"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/util/syspolicy/policyclient"
)

// A policy update can rewrite both the profile and prefs while its node
// still belongs to the old server. Remember the server on profile selection,
// including changes made while setting up a new account. Restarting control
// for an unfinished sign-in does not move the saved node to another server.
type controlServer struct {
	policy policyclient.Client
	url    syncs.AtomicValue[string]
}

func init() {
	ipnext.RegisterExtension("waymesh-signout", func(_ logger.Logf, b ipnext.SafeBackend) (ipnext.Extension, error) {
		return &controlServer{policy: b.Sys().PolicyClientOrDefault()}, nil
	})
}

func (*controlServer) Name() string    { return "waymesh-signout" }
func (*controlServer) Shutdown() error { return nil }

func (s *controlServer) Init(h ipnext.Host) error {
	s.url.Store(h.Profiles().CurrentPrefs().ControlURLOrDefault(s.policy))
	h.Hooks().ProfileStateChange.Add(func(p ipn.LoginProfileView, prefs ipn.PrefsView, sameNode bool) {
		if !sameNode || p.ID() == "" {
			s.url.Store(prefs.ControlURLOrDefault(s.policy))
		}
	})
	return nil
}

type identity struct {
	profile ipn.ProfileID
	node    key.NodePublic
	control string
}

type handler struct {
	next         http.Handler
	backend      *ipnlocal.LocalBackend
	mu           sync.RWMutex
	failed       identity
	firstAttempt time.Duration
}

// Wrap is for the private Android handler, which runs as ipnauth.Self.
func Wrap(next http.Handler, b *ipnlocal.LocalBackend) http.Handler {
	return &handler{next: next, backend: b, firstAttempt: 8 * time.Second}
}

func (h *handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := strings.TrimPrefix(r.URL.Path, "/localapi/v0/")
	// A preferences edit can switch control servers or resume the VPN. Keep
	// edits concurrent with each other, but separate from account changes.
	if path == "prefs" && r.Method == http.MethodPatch {
		if !h.mu.TryRLock() {
			http.Error(w, "Account change in progress", http.StatusConflict)
			return
		}
		defer h.mu.RUnlock()
	} else if r.Method != http.MethodGet && (strings.HasPrefix(path, "profiles/") || path == "start" || path == "login-interactive" || path == "reset-auth" || path == "logout") {
		if !h.mu.TryLock() {
			http.Error(w, "Account change in progress", http.StatusConflict)
			return
		}
		defer h.mu.Unlock()
	}
	if r.Method != http.MethodPost || r.URL.Path != "/localapi/v0/logout" {
		h.next.ServeHTTP(w, r)
		return
	}
	if err := h.logout(r.Context()); err != nil {
		http.Error(w, "Could not confirm logout", http.StatusBadGateway)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (h *handler) current() identity {
	b := h.backend
	return identity{
		profile: b.CurrentProfile().ID(),
		node:    b.NodeKey(),
		control: b.Prefs().ControlURLOrDefault(b.PolicyClient()),
	}
}

var errSessionChanged = errors.New("session changed during logout")

func (h *handler) logout(ctx context.Context) error {
	owner := h.current()
	if owner.node.IsZero() {
		if owner.profile == "" {
			return nil
		}
		return errors.New("profile has no node key")
	}
	// The user may have started and abandoned another sign-in. An explicit
	// logout can pause that same account again, but must never redirect its key.
	if h.failed.node == owner.node && h.failed != owner {
		return errSessionChanged
	}
	if err := h.prepare(ctx, owner, false); err != nil {
		return err
	}
	if h.failed == owner {
		return h.expire(ctx, owner)
	}

	// Limit the network request, not the time spent shutting down control.
	first, cancel := context.WithTimeout(ctx, h.firstAttempt)
	defer cancel()
	// The initial server key fetch wraps transport errors as text. Use the
	// deadline only if no response arrived, so a refusal is never retried.
	var responded atomic.Bool
	first = httptrace.WithClientTrace(first, &httptrace.ClientTrace{
		GotFirstResponseByte: func() { responded.Store(true) },
	})
	err := h.expire(first, owner)
	stalled := errors.Is(err, context.DeadlineExceeded) ||
		(first.Err() == context.DeadlineExceeded && !responded.Load())
	if err == nil || ctx.Err() != nil || !stalled {
		return err
	}
	if err := h.prepare(ctx, owner, true); err != nil {
		return err
	}
	return h.expire(ctx, owner)
}

func (h *handler) prepare(ctx context.Context, owner identity, retry bool) error {
	b := h.backend
	paused := func() bool {
		prefs := b.Prefs()
		return !prefs.WantRunning() && prefs.LoggedOut()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	server, ok := ipnlocal.GetExt[*controlServer](b)
	if !ok || server.url.Load() != owner.control || owner != h.current() || (retry && !paused()) {
		return errSessionChanged
	}

	// TryLogout clears the control client's identity even on failure. An
	// in-flight map can then overwrite the saved node key with that empty
	// identity. Drain the old client and start one that only logs out.
	var err error
	if !retry {
		b.DisconnectControl()
		if owner != h.current() {
			err = errSessionChanged
		} else {
			_, err = b.EditPrefs(&ipn.MaskedPrefs{
				WantRunningSet: true,
				LoggedOutSet:   true,
				Prefs:          ipn.Prefs{LoggedOut: true},
			})
		}
	}
	// Always restore a control client, including on cancellation or edit failure.
	if startErr := b.Start(ipn.Options{}); err != nil || startErr != nil {
		return errors.Join(err, startErr)
	}
	if server.url.Load() != owner.control || owner != h.current() || !paused() {
		return errSessionChanged
	}
	return ctx.Err()
}

func (h *handler) expire(ctx context.Context, owner identity) error {
	if err := h.backend.Logout(ctx, ipnauth.Self); err != nil {
		h.failed = owner
		return err
	}
	h.failed = identity{}
	return nil
}
