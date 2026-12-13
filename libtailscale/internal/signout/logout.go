// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

// Package signout handles interrupted logout for Waymesh's in-process LocalAPI.
package signout

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnauth"
	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/types/key"
)

type identity struct {
	profile ipn.ProfileID
	node    key.NodePublic
}

type handler struct {
	next         http.Handler
	backend      *ipnlocal.LocalBackend
	mu           sync.Mutex
	failed       identity
	firstAttempt time.Duration
}

// Wrap is for the private Android handler, which runs as ipnauth.Self.
func Wrap(next http.Handler, b *ipnlocal.LocalBackend) http.Handler {
	return &handler{next: next, backend: b, firstAttempt: 8 * time.Second}
}

func (h *handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	path := strings.TrimPrefix(r.URL.Path, "/localapi/v0/")
	// Don't let a delayed logout or a second activity switch the target of
	// another profile operation. Reads (notably status notifications) stay live.
	if r.Method != http.MethodGet && (strings.HasPrefix(path, "profiles/") || path == "start" || path == "login-interactive" || path == "reset-auth" || path == "logout") {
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
	return identity{h.backend.CurrentProfile().ID(), h.backend.NodeKey()}
}

func (h *handler) logout(ctx context.Context) error {
	owner := h.current()
	if owner.node.IsZero() {
		if owner.profile == "" {
			return nil
		}
		return errors.New("profile has no node key")
	}
	// Direct.TryLogout discards its in-memory identity even on failure. The
	// backend retains the saved profile until control confirms expiration.
	// Never copy credentials or fall back to local-only profile deletion.
	if h.failed == owner {
		return h.retry(ctx, owner)
	}
	first, cancel := context.WithTimeout(ctx, h.firstAttempt)
	defer cancel()
	err := h.backend.Logout(first, ipnauth.Self)
	if err == nil {
		h.failed = identity{}
		return nil
	}
	h.failed = owner
	// Only a stalled attempt gets an automatic retry. Do not retry refusals,
	// rate limits or cancellation. Both calls share the original caller deadline.
	if !errors.Is(err, context.DeadlineExceeded) || ctx.Err() != nil {
		return err
	}
	return h.retry(ctx, owner)
}

func (h *handler) retry(ctx context.Context, owner identity) error {
	b := h.backend
	check := func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		if owner != h.current() || b.Prefs().WantRunning() {
			return errors.New("session changed during logout")
		}
		return nil
	}
	if err := check(); err != nil {
		return err
	}
	// Start replaces the stale control connection and reloads the persisted
	// node key. Empty options preserve the stopped VPN and current preferences.
	if err := b.Start(ipn.Options{}); err != nil {
		return err
	}
	if err := check(); err != nil {
		return err
	}
	if err := b.Logout(ctx, ipnauth.Self); err != nil {
		return err
	}
	h.failed = identity{}
	return nil
}
