// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"context"
	"encoding/json"
	"log"
	"runtime/debug"
	"time"

	"tailscale.com/ipn"
)

func (app *App) WatchNotifications(mask int, cb NotificationCallback) NotificationManager {
	opts := ipn.NotifyWatchOpt(mask)
	if err := ipn.ValidateNotifyWatchOpt(opts); err != nil {
		panic(err)
	}

	ctx, cancel := context.WithCancel(context.Background())

	go func() {
		if err := app.waitReady(ctx); err != nil {
			if ctx.Err() == nil {
				msg := startupFailureMessage
				sendNotification(cb, &ipn.Notify{ErrMessage: &msg})
			}
			return
		}
		// The watch ends when a suspended session cannot be resumed. Start a
		// new one, which begins with a full snapshot, until Stop is called.
		for {
			app.watchNotifications(ctx, opts, cb)
			select {
			case <-ctx.Done():
				return
			case <-time.After(time.Second):
				log.Printf("WatchNotifications: watch ended; restarting")
			}
		}
	}()
	return &notificationManager{cancel}
}

func (app *App) watchNotifications(ctx context.Context, opts ipn.NotifyWatchOpt, cb NotificationCallback) {
	var sessionID string
	app.backend.WatchNotifications(ctx, opts, func() {}, func(notify *ipn.Notify) bool {
		defer func() {
			if p := recover(); p != nil {
				log.Printf("panic in WatchNotifications %s: %s", p, debug.Stack())
				panic(p)
			}
		}()

		if notify.SessionID != "" {
			sessionID = notify.SessionID
		}
		if notify.Suspended {
			if sessionID == "" {
				log.Printf("error: WatchNotifications: suspended without session ID")
				return false
			}
			if err := app.backend.ResumeWatchNotifications(ctx, sessionID); err != nil {
				if ctx.Err() != nil {
					return false
				}
				log.Printf("error: WatchNotifications: resume %v", err)
				return false
			}
			return true
		}

		sendNotification(cb, notify)
		return true
	})
}

func sendNotification(cb NotificationCallback, notify *ipn.Notify) {
	b, err := json.Marshal(notify)
	if err != nil {
		log.Printf("error: WatchNotifications: marshal notify: %s", err)
		return
	}
	if err := cb.OnNotify(b); err != nil {
		log.Printf("error: WatchNotifications: OnNotify: %s", err)
	}
}

type notificationManager struct {
	cancel func()
}

func (nm *notificationManager) Stop() {
	nm.cancel()
}
