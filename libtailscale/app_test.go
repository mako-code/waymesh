// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"testing/synctest"

	"tailscale.com/ipn"
	"tailscale.com/logtail"
)

type notifications [][]byte

func (n *notifications) OnNotify(msg []byte) error {
	*n = append(*n, msg)
	return nil
}

type startupService struct {
	IPNService
	disconnected bool
}

func (s *startupService) DisconnectVPN() { s.disconnected = true }

type testPolicy struct {
	IPNService
	VPNServiceBuilder
	installed, desired string
}

func (p *testPolicy) NewBuilder() VPNServiceBuilder { return p }

func (p *testPolicy) NewBuilderIfNeeded() VPNServiceBuilder {
	if p.installed == p.desired {
		return nil
	}
	return p
}

func TestQueuedVPNRefreshChecksLatestInstallation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		failed, refresh := backendFailed, onRefreshVPN
		defer func() { backendFailed, onRefreshVPN = failed, refresh }()
		backendFailed = make(chan struct{})
		onRefreshVPN = make(chan vpnRefresh)

		p := &testPolicy{installed: "A", desired: "B"}
		go RefreshVPNIfNeeded("current", p)
		synctest.Wait()
		// A route update installed the edit while the refresh was waiting.
		p.installed = "B"
		req := <-onRefreshVPN
		if req.serviceID != "current" || req.builder(p, false) != nil {
			t.Fatal("replaced a tunnel that already has the desired policy")
		}
		if req.builder(p, true) == nil {
			t.Fatal("skipped a required route or DNS update")
		}

		// The opposite interleaving still requires the pending edit, even
		// if the backend can't act on the request until it is Running.
		go RefreshVPNIfNeeded("current", p)
		req = <-onRefreshVPN
		p.desired = "A"
		if req.builder(p, false) == nil {
			t.Fatal("lost an edit while the refresh was deferred")
		}
		go RefreshVPN("current")
		req = <-onRefreshVPN
		p.installed = p.desired
		if req.builder(p, false) == nil {
			t.Fatal("an unconditional service refresh must always replace the tunnel")
		}
	})
}

func TestBackendStartupFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Isolate the process-wide callbacks and let synctest track blocked sends.
		failed, request, refresh, disconnect := backendFailed, onVPNRequested, onRefreshVPN, onDisconnect
		defer func() {
			backendFailed, onVPNRequested, onRefreshVPN, onDisconnect = failed, request, refresh, disconnect
		}()
		backendFailed = make(chan struct{})
		onVPNRequested = make(chan IPNService)
		onRefreshVPN = make(chan vpnRefresh)
		onDisconnect = make(chan IPNService)

		app := &App{ready: make(chan struct{})}
		var notices notifications
		watch := app.WatchNotifications(0, &notices)
		defer watch.Stop()
		var callErr error
		go func() { _, callErr = app.CallLocalAPI(1000, "GET", "/status", nil) }()
		service := new(startupService)
		go RequestVPN(service)
		go RefreshVPN("service")
		go ServiceDisconnect(service)
		synctest.Wait()
		if callErr != nil || len(notices) != 0 || service.disconnected {
			t.Fatal("received a result before startup finished")
		}

		cause := errors.New("failed to read the machine key")
		cleaningUp, resume := make(chan struct{}), make(chan struct{})
		defer func() {
			close(resume)
			synctest.Wait()
		}()
		go app.failStartup("start LocalBackend", cause, func() {
			close(cleaningUp)
			<-resume // Shutdown is waiting on a blocked storage provider.
		})
		<-cleaningUp
		synctest.Wait()
		if !errors.Is(callErr, cause) {
			t.Fatalf("waiting call returned %v, want %v", callErr, cause)
		}
		if _, err := app.CallLocalAPI(1000, "GET", "/status", nil); !errors.Is(err, cause) {
			t.Fatalf("later call returned %v, want %v", err, cause)
		}
		if !service.disconnected {
			t.Error("did not release the requested VPN service")
		}
		if len(notices) != 1 {
			t.Fatalf("received %d notifications, want one startup error", len(notices))
		}
		var n ipn.Notify
		if err := json.Unmarshal(notices[0], &n); err != nil {
			t.Fatal(err)
		}
		if n.ErrMessage == nil || *n.ErrMessage != "backend startup failed" {
			t.Errorf("want only the startup failure marker, got %s", notices[0])
		}
	})
}

func TestCancelDuringBackendStartup(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		app := &App{ready: make(chan struct{})}
		var notices notifications
		watch := app.WatchNotifications(0, &notices)
		watch.Stop()
		// Multipart uploads and preference edits may already have a writer
		// blocked on the request body while waiting for the backend.
		body, writer := io.Pipe()
		var writeErr error
		go func() { _, writeErr = writer.Write([]byte("body")) }()
		_, err := app.callLocalAPI(1000, "POST", "/upload", nil, body)
		synctest.Wait()
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("call during startup returned %v, want deadline exceeded", err)
		}
		if !errors.Is(writeErr, io.ErrClosedPipe) {
			t.Errorf("request body write returned %v, want closed pipe", writeErr)
		}
		if len(notices) != 0 {
			t.Errorf("stopped watcher received %d notifications", len(notices))
		}
	})
}

func TestLocalAPIRequest(t *testing.T) {
	app := &App{ready: make(chan struct{})}
	app.localAPIHandler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, r.Header.Get("Content-Type"))
	})
	app.finishStartup(nil)
	h := http.Header{"Content-Type": {"text/plain"}}
	for _, tc := range []struct{ method, path string }{{"bad method", "/status"}, {"GET", "/bad%escape"}} {
		if _, err := app.callLocalAPI(1000, tc.method, tc.path, h, nil); err == nil {
			t.Errorf("accepted invalid request %q %q", tc.method, tc.path)
		}
	}
	res, err := app.callLocalAPI(1000, "GET", "/status", h, nil)
	if err != nil {
		t.Fatal(err)
	}
	if body, err := res.BodyBytes(); err != nil || string(body) != "text/plain" {
		t.Errorf("response = %q, %v, want copied Content-Type", body, err)
	}
}

func TestLocalAPIEditPrefs(t *testing.T) {
	app := &App{ready: make(chan struct{})}
	mux := http.NewServeMux()
	mux.HandleFunc("PATCH /localapi/v0/prefs", func(w http.ResponseWriter, r *http.Request) {
		var edit ipn.MaskedPrefs
		if err := json.NewDecoder(r.Body).Decode(&edit); err != nil || !edit.WantRunningSet || edit.WantRunning {
			t.Errorf("invalid stop edit, decode error %v", err)
		}
		w.WriteHeader(http.StatusNoContent)
	})
	app.localAPIHandler = mux
	app.finishStartup(nil)
	res, err := app.EditPrefs(ipn.MaskedPrefs{WantRunningSet: true})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := res.BodyBytes(); err != nil {
		t.Fatal(err)
	}
	if got := res.StatusCode(); got != http.StatusNoContent {
		t.Fatalf("preference edit returned %d, want 204", got)
	}
}

func TestLocalAPIStatusDuringWrite(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		app := &App{ready: make(chan struct{})}
		app.localAPIHandler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// A proxy can forward an unset status, then fail after starting the body.
			w.WriteHeader(0)
			io.WriteString(w, "part")
			w.WriteHeader(http.StatusBadGateway)
		})
		app.finishStartup(nil)

		res, err := app.CallLocalAPI(1000, "GET", "/status", nil)
		if err != nil {
			t.Fatal(err)
		}
		if got := res.StatusCode(); got != http.StatusOK {
			t.Errorf("first body write published status %d, want 200", got)
		}
		if body, err := res.BodyBytes(); err != nil || string(body) != "part" {
			t.Fatalf("body = %q, %v", body, err)
		}
		if got := res.StatusCode(); got != http.StatusBadGateway {
			t.Errorf("final status = %d, want 502", got)
		}
	})
}

type testFileParts []*FilePart

func (p testFileParts) Len() int32            { return int32(len(p)) }
func (p testFileParts) Get(i int32) *FilePart { return p[i] }

type uploadStream struct {
	reading chan struct{}
	closed  chan struct{}
	reads   int
	closes  int
}

func (s *uploadStream) Read() ([]byte, error) {
	s.reads++
	close(s.reading)
	<-s.closed
	return nil, io.ErrClosedPipe
}

func (s *uploadStream) Close() error {
	s.closes++
	if s.closes == 1 {
		close(s.closed)
	}
	return nil
}

func TestLocalAPIMultipartClosesParts(t *testing.T) {
	for _, tc := range []struct {
		name    string
		reads   int
		timeout bool
	}{
		{"reject-before-headers", 0, false},
		{"reject-during-read", 1, false},
		{"timeout-during-read", 1, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				active := &uploadStream{reading: make(chan struct{}), closed: make(chan struct{})}
				next := &uploadStream{reading: make(chan struct{}), closed: make(chan struct{})}
				parts := testFileParts{{Filename: "file", Body: active}, {Filename: "next", Body: next}}
				app := &App{ready: make(chan struct{})}
				app.localAPIHandler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					if tc.reads == 0 {
						w.WriteHeader(http.StatusBadRequest)
						return
					}
					mr, err := r.MultipartReader()
					if err != nil {
						t.Error(err)
						return
					}
					if _, err := mr.NextPart(); err != nil {
						t.Error(err)
						return
					}
					<-active.reading
					if tc.timeout {
						<-r.Context().Done()
						return
					}
					w.WriteHeader(http.StatusBadRequest)
				})
				app.finishStartup(nil)
				res, err := app.CallLocalAPIMultipart(1000, "POST", "/upload", parts)
				if tc.timeout {
					const wantErr = "timeout for /upload"
					if res != nil || err == nil || err.Error() != wantErr {
						t.Errorf("upload = (%T, %v), want (nil, %s)", res, err, wantErr)
					}
				} else if err != nil || res.StatusCode() != http.StatusBadRequest {
					t.Errorf("want rejected request, got %v, %v", res, err)
				}
				synctest.Wait()
				if active.reads != tc.reads || next.reads != 0 {
					t.Errorf("read counts = %d, %d, want %d, 0", active.reads, next.reads, tc.reads)
				}
				if active.closes != 1 || next.closes != 1 {
					t.Errorf("close counts = %d, %d, want one per stream", active.closes, next.closes)
					if active.closes == 0 {
						active.Close() // Release the blocked test reader on failure.
					}
				}
			})
		})
	}
}

// Count entries accepted for upload, but never offer any to the uploader.
type logBuffer struct{ writes int }

func (*logBuffer) TryReadLine() ([]byte, error) { return nil, nil }
func (b *logBuffer) Write(p []byte) (int, error) {
	b.writes++
	return len(p), nil
}

func TestClientLoggingDuringStartup(t *testing.T) {
	app := new(App)
	buf := new(logBuffer)
	cfg := logtail.Config{Stderr: io.Discard, Buffer: buf}
	app.SetClientLoggingEnabled(true)
	app.SetClientLoggingEnabled(false)
	lg := app.newLogger(&cfg, t.Logf)
	defer lg.Shutdown(t.Context())
	lg.Logf("disabled during startup")
	if buf.writes != 0 {
		t.Fatalf("buffered %d entries after opt-out", buf.writes)
	}
	app.SetClientLoggingEnabled(true)
	lg.Logf("enabled after startup")
	app.SetClientLoggingEnabled(false)
	lg.Logf("disabled again")
	if buf.writes != 1 {
		t.Errorf("buffered %d entries, want only the one while enabled", buf.writes)
	}
}

func TestLogBufferOpenFailure(t *testing.T) {
	path := filepath.Join(t.TempDir(), "not-a-directory")
	if err := os.WriteFile(path, nil, 0600); err != nil {
		t.Fatal(err)
	}
	buf, err := openLogBuffer(path)
	if err == nil || buf != nil {
		t.Fatalf("openLogBuffer = %T, %v, want nil buffer and an error", buf, err)
	}
	// Even a disabled logger starts a goroutine that drains the buffer.
	cfg := logtail.Config{Disabled: true, Buffer: buf, Stderr: io.Discard}
	lg := new(App).newLogger(&cfg, t.Logf)
	if err := lg.Shutdown(t.Context()); err != nil {
		t.Fatal(err)
	}
}

type testShareHelper struct{ ShareFileHelper }

func TestConcurrentSetShareFileHelper(t *testing.T) {
	old := sharedFileOps
	defer func() { sharedFileOps = old }()
	sharedFileOps = newAndroidFileOps(nil)
	var wg sync.WaitGroup
	for range 64 {
		wg.Go(func() { SetShareFileHelper(new(testShareHelper)) })
	}
	wg.Wait()
	last := new(testShareHelper)
	SetShareFileHelper(last)
	if got, err := sharedFileOps.shareFileHelper(); err != nil || got != last {
		t.Errorf("Taildrop did not see the latest helper: got %p, %v, want %p", got, err, last)
	}
}
