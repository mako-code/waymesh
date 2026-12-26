// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"context"
	"fmt"
	"log"
	"net/http"
	"path/filepath"
	"runtime/debug"
	"sync"

	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/logtail"
	"tailscale.com/logtail/filch"
	"tailscale.com/types/logger"
)

type App struct {
	dataDir string

	// appCtx is a global reference to the com.tailscale.ipn.App instance.
	appCtx AppContext

	store       *stateStore
	policyStore *syspolicyStore

	// Closing ready publishes either the initialized backend and LocalAPI
	// handler or a terminal error to every current and future caller.
	ready           chan struct{}
	startErr        error
	localAPIHandler http.Handler
	backend         *ipnlocal.LocalBackend
	backendMu       sync.Mutex // protects the handoff of startup VPN settings to the event loop

	logMu          sync.Mutex
	logger         *logtail.Logger
	pendingLogging *bool
}

// Android recognizes this exact ErrMessage as a terminal startup failure.
const startupFailureMessage = "backend startup failed"

func (a *App) finishStartup(err error) {
	if err != nil {
		a.startErr = fmt.Errorf("%s: %w", startupFailureMessage, err)
		close(backendFailed)
	}
	close(a.ready)
}

func (a *App) failStartup(stage string, err error, cleanup ...func()) error {
	err = fmt.Errorf("%s: %w", stage, err)
	// Release waiters before shutdown, which can wait on a Taildrop provider.
	a.finishStartup(err)
	for _, f := range cleanup {
		f()
	}
	return err
}

func (a *App) waitReady(ctx context.Context) error {
	select {
	case <-a.ready:
		if err := ctx.Err(); err != nil {
			return err
		}
		return a.startErr
	case <-ctx.Done():
		return ctx.Err()
	}
}

func logAndRepanic(operation string) {
	if p := recover(); p != nil {
		log.Printf("panic in %s %s: %s", operation, p, debug.Stack())
		panic(p)
	}
}

func openLogBuffer(logDir string) (logtail.Buffer, error) {
	buf, err := filch.New(filepath.Join(logDir, "ipn.log."), filch.Options{ReplaceStderr: true})
	if err != nil {
		// A typed nil *filch.Filch would bypass logtail's memory fallback.
		return nil, err
	}
	return buf, nil
}

// newLogger applies changes received since Android's preference snapshot
// before the logger can write its first entry.
func (a *App) newLogger(cfg *logtail.Config, logf logger.Logf) *logtail.Logger {
	a.logMu.Lock()
	defer a.logMu.Unlock()
	if a.pendingLogging != nil {
		cfg.Disabled = !*a.pendingLogging
		a.pendingLogging = nil
	}
	a.logger = logtail.NewLogger(*cfg, logf)
	return a.logger
}
