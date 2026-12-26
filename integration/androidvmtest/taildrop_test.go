// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"io"
	"net/url"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"tailscale.com/client/tailscale/apitype"
	"tailscale.com/tailcfg"
)

func taildropSend(t *testing.T, e *androidEnv) {
	name, content := taildropFile(t, "send", 4<<10)
	// These characters have a meaning in the URLs the name travels in.
	name = "50% off #1 " + name
	shareFromProbe(t, e, name, content, 1)
	waitForPeerFile(t, e, name)
	e.checkPeerFile(t, name, []byte(content))
}

// taildropSendAndLeave closes the share screen while the first of several files is still being
// opened. Android then drops the access that came with the share.
func taildropSendAndLeave(t *testing.T, e *androidEnv) {
	const copies = 3
	name, content := taildropFile(t, "slow", 4<<10)
	pending := "files/0-" + name + ".pending"
	t.Cleanup(func() { e.adb.runAllowError(t, "shell", "run-as", probePackage, "rm", "-f", pending) })
	shareFromProbe(t, e, name, content, copies)
	var front string
	var sharing bool
	if !waitUntil(func() bool {
		if _, err := e.adb.runOutputAllowError("shell", "run-as", probePackage, "ls", pending); err != nil {
			return false
		}
		front, sharing = taildropActivities(e.adb.shellOutput(t, "dumpsys", "activity", "-a", "activities"))
		return sharing && strings.Contains(front, " cmp="+shareActivity+" ")
	}) {
		t.Fatalf("never saw ShareActivity in front while opening 0-%s; resumed intent: %s", name, front)
	}
	e.adb.shell(t, "input", "keyevent", "BACK")
	if !waitUntil(func() bool {
		front, sharing = taildropActivities(e.adb.shellOutput(t, "dumpsys", "activity", "-a", "activities"))
		return front != "" && !sharing
	}) {
		t.Fatalf("ShareActivity did not exit after BACK while opening 0-%s; resumed intent: %s", name, front)
	}
	// No -f here: a missing marker means the provider timed out before we saw the exit.
	e.adb.shell(t, "run-as", probePackage, "rm", pending)
	for i := range copies {
		file := fmt.Sprintf("%d-%s", i, name)
		deadline := time.Now().Add(30 * time.Second)
		for !e.peerHasFile(t, file) {
			if time.Now().After(deadline) {
				t.Fatalf("the tsnet peer never received %q after the share screen closed", file)
			}
			time.Sleep(time.Second)
		}
		e.checkPeerFile(t, file, []byte(content))
	}
}

func taildropReceive(t *testing.T, e *androidEnv) {
	showMainScreen(t, e)
	waitForConnected(t, e)
	e.adb.shell(t, "pm", "grant", androidPackage, "android.permission.POST_NOTIFICATIONS")
	name, content := taildropFile(t, "receive", 32<<10)
	sent := e.peerSendsFile(t, name, []byte(content))
	pickTaildropFolder(t, e)
	if err := <-sent; err != nil {
		t.Fatalf("tsnet peer PushFile: %v", err)
	}
	openFromNotification(t, e, name)
	checkDeviceFile(t, e, "/sdcard/Documents/"+name, content)
}

// openFromNotification taps the notification of a received file, which is all there is to go by
// while the app is closed. The emulator may have no app for the file. Its folder opens then.
//
// The timer in the VPN notification changes every second, so uiautomator never gets an idle screen
// to dump while the shade is open. Ask Android instead. Alerting notifications come first, which
// puts this one right below the quick settings.
func openFromNotification(t *testing.T, e *androidEnv, name string) {
	t.Helper()
	posted := func() bool {
		return strings.Contains(e.adb.shellOutput(t, "dumpsys", "notification", "--noredact"), "android.text=String ("+name+")")
	}
	if !waitUntil(posted) {
		t.Fatalf("Android has no notification for %s", name)
	}
	t.Cleanup(func() { e.adb.runAllowError(t, "shell", "cmd", "statusbar", "collapse") })
	e.adb.shell(t, "input", "keyevent", "HOME")
	e.adb.shell(t, "cmd", "statusbar", "expand-notifications")
	time.Sleep(2 * time.Second)
	w, h := screenSize(t, e.adb)
	e.adb.shell(t, "input", "tap", strconv.Itoa(w/2), strconv.Itoa(h*38/100))
	var front string
	if !waitUntil(func() bool {
		front, _ = taildropActivities(e.adb.shellOutput(t, "dumpsys", "activity", "-a", "activities"))
		return openedTaildropTarget(front, name)
	}) {
		t.Fatalf("tapping the notification for %s opened neither the file nor its folder:\n%s", name, front)
	}
	t.Logf("the notification opened %s", strings.TrimSpace(front))
	if !waitUntil(func() bool { return !posted() }) {
		t.Errorf("the notification for %s stayed after it was opened", name)
	}
	showMainScreen(t, e)
}

var shareActivity = androidPackage + "/com.tailscale.ipn.ShareActivity"

// Each activity's history entry includes its launch Intent followed by its state. A stopped
// viewer can still have the right URI, and a stopped ShareActivity still holds its URI grants.
func taildropActivities(dump string) (resumedIntent string, shareOpen bool) {
	var inHistory bool
	var intent string
	for line := range strings.Lines(dump) {
		line = strings.TrimSpace(line)
		switch {
		case strings.HasPrefix(line, "* Hist "):
			inHistory = true
			intent = ""
			// Android 13 closes the ActivityRecord before the task ID.
			if strings.Contains(line, " "+shareActivity+" ") || strings.Contains(line, " "+shareActivity+"}") {
				shareOpen = true
			}
		case inHistory && strings.HasPrefix(line, "Intent { "):
			intent = line
		case inHistory && strings.HasPrefix(line, "state="):
			if strings.HasPrefix(line, "state=RESUMED ") && resumedIntent == "" {
				resumedIntent = intent
			}
			inHistory = false
		}
	}
	return resumedIntent, shareOpen
}

func openedTaildropTarget(intent, name string) bool {
	// pickTaildropFolder selects Documents on the emulator's primary storage.
	const tree = "dat=content://com.android.externalstorage.documents/tree/primary%3ADocuments"
	const dir = tree + "/document/primary%3ADocuments"
	fields := strings.Fields(intent)
	if !slices.Contains(fields, "act=android.intent.action.VIEW") ||
		!strings.Contains(intent, " cmp=") || strings.Contains(intent, "cmp="+androidPackage+"/") ||
		strings.Contains(intent, "ResolverActivity") || strings.Contains(strings.ToLower(intent), "launcher") {
		return false
	}
	return slices.Contains(fields, dir+"%2F"+url.PathEscape(name)) ||
		(slices.Contains(fields, "typ=vnd.android.document/directory") &&
			(slices.Contains(fields, dir) || slices.Contains(fields, tree)))
}

func waitUntil(done func() bool) bool {
	for deadline := time.Now().Add(30 * time.Second); time.Now().Before(deadline); time.Sleep(time.Second) {
		if done() {
			return true
		}
	}
	return false
}

func shareFromProbe(t *testing.T, e *androidEnv, name, content string, copies int) {
	t.Helper()
	tailscale := appString(t, strAppName)
	shareTitle := appString(t, strShare)
	e.adb.startActivity(t, probePackage+"/.ShareFileActivity", "--es", "name", "'"+name+"'", "--es", "content", content, "--ei", "copies", fmt.Sprint(copies))
	var polls, tappedAt, misses int
	pollUI(t, e.adb, "the tsnet peer on Tailscale's share screen", func(s uiScreen) bool {
		polls++
		switch pkg := s.pkg(); {
		case pkg == androidPackage && s.has(withText(shareTitle)):
			if n, ok := s.find(withText(peerHostname)); ok {
				tap(t, e.adb, n)
				return true
			}
		case pkg == "android" || strings.HasSuffix(pkg, ".intentresolver"):
			if n, ok := s.find(withText(tailscale)); ok {
				// A second tap could land on the share screen as it opens, so wait a few polls first.
				if tappedAt == 0 || polls-tappedAt >= 4 {
					tap(t, e.adb, n)
					tappedAt = polls
				}
				return false
			}
			if misses++; misses%3 == 0 {
				swipeUp(t, e.adb)
			}
		}
		return false
	})
}

func waitForPeerFile(t *testing.T, e *androidEnv, name string) {
	t.Helper()
	failures := []string{appString(t, strTaildropShareFailedTitle), appString(t, strTaildropShareFailedShort)}
	pollUI(t, e.adb, "the tsnet peer to receive "+name, func(s uiScreen) bool {
		for _, f := range failures {
			if s.has(withText(f)) {
				t.Fatalf("Tailscale's share screen shows %q", f)
			}
		}
		return e.peerHasFile(t, name)
	})
}

func pickTaildropFolder(t *testing.T, e *androidEnv) {
	t.Helper()
	saved := appString(t, strTaildropSavedInDirectory)
	steps := []func(uiNode) bool{
		withText(appString(t, strTaildropDirPickerButton)),
		withTextFold("Use this folder"),
		withTextPrefixFold("Allow access to"),
		withTextFold("Allow"),
		withTextFold("Documents"),
	}
	pollUIFor(t, e.adb, "the Taildrop folder picked and the received-file banner", 3*time.Minute, func(s uiScreen) bool {
		if s.pkg() == androidPackage && s.has(withText(saved)) {
			return true
		}
		for _, match := range steps {
			if n, ok := s.find(func(n uiNode) bool { return n.Enabled && match(n) }); ok {
				tap(t, e.adb, n)
				return false
			}
		}
		return false
	})
	waitForNode(t, e.adb, "the banner title", withText(strings.ToUpper(appString(t, strTaildropFileReceived))))
}

func (e *androidEnv) peerHasFile(t *testing.T, name string) bool {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	files, err := e.peerClient(t).WaitingFiles(ctx)
	if err != nil {
		t.Fatalf("tsnet peer WaitingFiles: %v", err)
	}
	return slices.ContainsFunc(files, func(f apitype.WaitingFile) bool { return f.Name == name })
}

func (e *androidEnv) checkPeerFile(t *testing.T, name string, want []byte) {
	t.Helper()
	lc := e.peerClient(t)
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	rc, size, err := lc.GetWaitingFile(ctx, name)
	if err != nil {
		t.Fatalf("tsnet peer GetWaitingFile(%q): %v", name, err)
	}
	got, err := io.ReadAll(rc)
	rc.Close()
	if err != nil {
		t.Fatalf("reading %q on the tsnet peer: %v", name, err)
	}
	if size != int64(len(want)) || !bytes.Equal(got, want) {
		t.Fatalf("tsnet peer got %d bytes (size %d) for %q; want the %d bytes the device sent", len(got), size, name, len(want))
	}
	if err := lc.DeleteWaitingFile(ctx, name); err != nil {
		t.Logf("tsnet peer DeleteWaitingFile(%q): %v", name, err)
	}
}

func (e *androidEnv) peerSendsFile(t *testing.T, name string, data []byte) <-chan error {
	t.Helper()
	lc := e.peerClient(t)
	var target tailcfg.StableNodeID
	var lastErr error
	for deadline := time.Now().Add(*waitTimeout); target == "" && time.Now().Before(deadline); {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		targets, err := lc.FileTargets(ctx)
		cancel()
		lastErr = err
		for _, ft := range targets {
			if ft.Node.Hostinfo.OS() == "android" {
				target = ft.Node.StableID
			}
		}
		if target == "" {
			time.Sleep(time.Second)
		}
	}
	if target == "" {
		t.Fatalf("the device never became a Taildrop target for the tsnet peer (last FileTargets error: %v)", lastErr)
	}
	// The device holds the transfer until a folder is picked, so PushFile runs in the background.
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	t.Cleanup(cancel)
	done := make(chan error, 1)
	go func() {
		done <- lc.PushFile(ctx, target, int64(len(data)), name, bytes.NewReader(data))
	}()
	return done
}

func taildropFile(t *testing.T, kind string, n int) (name, content string) {
	t.Helper()
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		t.Fatal(err)
	}
	return fmt.Sprintf("taildrop-%s-%d.bin", kind, time.Now().UnixNano()), hex.EncodeToString(b)
}

func checkDeviceFile(t *testing.T, e *androidEnv, path, want string) {
	t.Helper()
	t.Cleanup(func() { e.adb.runAllowError(t, "shell", "rm", "-f", path) })
	for deadline := time.Now().Add(*waitTimeout); time.Now().Before(deadline); time.Sleep(time.Second) {
		if got, err := e.adb.runOutputAllowError("exec-out", "cat", path); err == nil && got == want {
			return
		}
	}
	found, _ := e.adb.runOutputAllowError("shell", "find", "/sdcard", "-name", filepath.Base(path))
	t.Fatalf("%s never had the %d bytes the tsnet peer sent; find /sdcard shows:\n%s", path, len(want), found)
}
