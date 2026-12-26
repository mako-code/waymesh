// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

const browserPeerHostname = "tsnetbrowserpeer"

func logInToCustomControlServer(t *testing.T, e *androidEnv) {
	// Boot completion does not mean Android has a route to the host yet.
	e.waitForProbeBody(t, e.controlURL+"/waymesh-ready", "ready")
	addAccountWithCustomServer(t, e)
	addAccount(t, e, strAuthKeyMenu, strAuthKeyExplanation, authKey, true)
	waitForNodeCount(t, e.control, 2)
	allowNotifications(t, e)
	waitForConnected(t, e)
	e.checkPeerTraffic(t)
	checkSettingsShowServer(t, e)
}

func addAccount(t *testing.T, e *androidEnv, menuItem, screenText, value string, setup bool) {
	t.Helper()
	if setup {
		n := waitForAppNode(t, e, "other sign-in options", withText(appString(t, strSetupOther)))
		tap(t, e.adb, n)
	} else {
		openAccounts(t, e)
	}
	choice := appString(t, menuItem)
	tap(t, e.adb, waitForAppNode(t, e, choice, withText(choice)))
	text := appString(t, screenText)
	waitForAppNode(t, e, text, withText(text))
	typeInto(t, e.adb, waitForAppNode(t, e, "the text field", withClass(editTextClass)), value)
	hideKeyboard(t, e.adb)
	// Compose can publish the label before the submit action becomes enabled.
	label := appString(t, strAddAccount)
	tap(t, e.adb, waitForAppNode(t, e, "the enabled Add account button", enabledButton(label)))
}

func enabledButton(label string) func(uiNode) bool {
	return func(n uiNode) bool {
		return n.Enabled && n.Clickable && n.holds(withText(label))
	}
}

func TestEnabledButton(t *testing.T) {
	label := uiNode{Text: "Add", Enabled: true}
	button := uiNode{Clickable: true, Children: []uiNode{label}}
	match := enabledButton("Add")
	if match(label) || match(button) {
		t.Fatal("matched a plain label or disabled button")
	}
	button.Enabled = true
	if !match(button) || !match(uiNode{Text: "Add", Enabled: true, Clickable: true}) || enabledButton("Other")(button) {
		t.Fatal("expected only the enabled button with the requested label")
	}
}

func addAccountWithCustomServer(t *testing.T, e *androidEnv) {
	t.Helper()
	addAccount(t, e, strCustomControlMenu, strCustomControlDesc, e.controlURL, true)
	loginToJoin := appString(t, strSetupOther)
	failed := appString(t, strAddProfileFailed)
	n := waitForAppNode(t, e, "the main screen after adding the server", func(n uiNode) bool {
		return n.Text == loginToJoin || n.Text == failed
	})
	if n.Text == failed {
		t.Fatalf("adding %s showed %q", e.controlURL, failed)
	}
}

func allowNotifications(t *testing.T, e *androidEnv) {
	t.Helper()
	// The action is pinned below a scrollable panel. On a compact display
	// the panel's last row may be absent from the accessibility tree.
	done, status := appString(t, strSetupDone), appString(t, strLiveStatus)
	waitForAppNode(t, e, "setup completion", withText(done))
	var toggle uiNode
	pollUI(t, e.adb, "the optional status switch", func(s uiScreen) bool {
		if s.pkg() != androidPackage || !s.has(withText(done)) {
			return false
		}
		if row, ok := s.row(withText(status)); ok && row.Enabled {
			toggle = row
			return true
		}
		swipeUp(t, e.adb)
		return false
	})
	tap(t, e.adb, toggle)
	tap(t, e.adb, waitForNode(t, e.adb, "the notifications permission dialog", withResourceIDSuffix(":id/permission_allow_button")))
	// Keep notification permission, but turn the optional timer back off.
	// Its one-second ticks prevent UIAutomator from reading the notification shade.
	statusSwitch := func(checked bool) uiNode {
		return waitForAppNode(t, e, fmt.Sprintf("live status checked=%t", checked), func(n uiNode) bool {
			return n.actionable() && n.Checkable && n.Checked == checked && n.holds(withText(status))
		})
	}
	tap(t, e.adb, statusSwitch(true))
	statusSwitch(false)
	tap(t, e.adb, waitForAppNode(t, e, "finish setup", withText(done)))
}

func checkSettingsShowServer(t *testing.T, e *androidEnv) {
	t.Helper()
	u, err := url.Parse(e.controlURL)
	if err != nil {
		t.Fatal(err)
	}
	openDeepLink(t, e, settingsDeepLink)
	waitForAppNode(t, e, "the account row showing "+u.Hostname(), withText(u.Hostname()))
}

type logoutExpectation struct {
	phone    key.NodePublic
	attempts atomic.Int32
}

// testcontrol.RequireAuthKey requires the enrollment key again on logout.
// The app opens a fresh connection without that key and can retry once
// if the first response stalls. Only the selected phone may do this.
func (e *androidEnv) checkRegistration(r *http.Request) (int, string, string) {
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
	if req.Auth != nil && req.Auth.AuthKey == authKey {
		return 0, "", ""
	}
	if req.Auth == nil && !req.Expiry.IsZero() && req.Expiry.Before(time.Now()) {
		if pending := e.pendingLogout.Load(); pending != nil && pending.phone == req.NodeKey && pending.attempts.Add(1) <= 2 {
			return 0, "", ""
		}
	}
	return http.StatusForbidden, "", "unexpected registration"
}

func logOut(t *testing.T, e *androidEnv) {
	login := e.peerLogin(t)
	openAccounts(t, e)
	button := appString(t, strLogOut)
	action := waitForAppNode(t, e, button, withText(button))
	var pending logoutExpectation
	for _, n := range e.control.AllNodes() {
		if n.Hostinfo.OS() != "android" {
			continue
		}
		if !pending.phone.IsZero() {
			t.Fatal("multiple phones on the test control server")
		}
		pending.phone = n.Key
	}
	if pending.phone.IsZero() {
		t.Fatal("no registered phone to log out")
	}
	e.pendingLogout.Store(&pending)
	tap(t, e.adb, action)
	waitForMainText(t, e, appString(t, strLoginToJoin))
	e.pendingLogout.Store(nil)
	if n := pending.attempts.Load(); n < 1 || n > 2 {
		t.Fatalf("received %d logout requests for the phone, want one or a single retry", n)
	}
	openAccounts(t, e)
	signIn := appString(t, strLogIn)
	deleteTailnet := appString(t, strDeleteTailnet)
	pollUI(t, e.adb, login+" gone from the Accounts list", func(s uiScreen) bool {
		return s.has(withText(signIn)) && !s.has(withText(login)) && !s.has(withText(button)) &&
			!s.has(withText(deleteTailnet)) && len(checkedNodes(s)) == 0
	})
}

func logIn(t *testing.T, e *androidEnv, b *browserTailnet) string {
	b.requireLoginPage(t, e)
	showMainScreen(t, e)
	visits := b.visits.Load()
	addAccount(t, e, strCustomControlMenu, strCustomControlDesc, b.controlURL, false)
	b.waitForVisits(t, visits+1)
	showMainScreen(t, e)
	waitForConnected(t, e)
	login := e.waitForNewIdentity(t, b, "")
	checkCurrentAccount(t, e, login)
	return login
}

func fastUserSwitching(t *testing.T, e *androidEnv, b *browserTailnet, first string) {
	openAccounts(t, e)
	add := appString(t, strAddAnotherAccount)
	tap(t, e.adb, waitForAppNode(t, e, add, withText(add)))
	showMainScreen(t, e)
	visits := b.visits.Load()
	// Add account starts the default HTTPS login. Chrome is disabled and our
	// test browser only handles the local HTTP control server. Its expected
	// error can arrive while navigating to the alternate server form.
	adding := *e
	adding.dismissDialog = missingBrowserDialog(appString(t, "login_browser_unavailable"))
	addAccount(t, &adding, strCustomControlMenu, strCustomControlDesc, b.controlURL, false)
	b.waitForVisits(t, visits+1)
	showMainScreen(t, e)
	waitForConnected(t, e)
	second := e.waitForNewIdentity(t, b, first)
	checkCurrentAccount(t, e, second)
	for _, login := range []string{first, second} {
		switchToAccount(t, e, login)
		e.waitForProbeBody(t, b.peerURL, login)
		checkCurrentAccount(t, e, login)
	}
}

func missingBrowserDialog(message string) func(uiScreen) (uiNode, bool) {
	return func(s uiScreen) (uiNode, bool) {
		if s.pkg() != androidPackage || !s.has(withText(message)) {
			return uiNode{}, false
		}
		return s.find(func(n uiNode) bool {
			return n.ResourceID == "android:id/button1" && n.Enabled && n.Clickable
		})
	}
}

func TestMissingBrowserDialog(t *testing.T) {
	message := appString(t, "login_browser_unavailable")
	match := missingBrowserDialog(message)
	s := uiScreen{nodes: []uiNode{
		{Package: androidPackage, Text: message},
		{ResourceID: "android:id/button1", Clickable: true, Enabled: true},
	}}
	if _, ok := match(s); !ok {
		t.Fatal("expected browser unavailable dialog")
	}
	s.nodes[0].Package = "other"
	if _, ok := match(s); ok {
		t.Fatal("matched another app's dialog")
	}
	s.nodes[0] = uiNode{Package: androidPackage, Text: "Login failed"}
	if _, ok := match(s); ok {
		t.Fatal("matched an unrelated error")
	}
}

// peerLogin returns the tsnet peer's login, which the phone shares on this tailnet.
func (e *androidEnv) peerLogin(t *testing.T) string {
	t.Helper()
	st, err := e.peerClient(t).Status(context.Background())
	if err != nil {
		t.Fatalf("tsnet peer Status: %v", err)
	}
	return st.User[st.Self.UserID].LoginName
}

// The initial account may use a forwarded loopback server. Later browser
// accounts use the emulator host, and signed-out Settings shows "Accounts".
func settingsAccountRow(t *testing.T, controlURL, browserHost string) func(uiNode) bool {
	t.Helper()
	u, err := url.Parse(controlURL)
	if err != nil || u.Hostname() == "" || browserHost == "" {
		t.Fatal("missing test control or browser host")
	}
	host, accounts := u.Hostname(), appString(t, strAccounts)
	return func(n uiNode) bool {
		return n.Text == host || n.Text == browserHost || n.Text == accounts
	}
}

func TestSettingsAccountRow(t *testing.T) {
	match := settingsAccountRow(t, "http://127.0.0.1:12345", "10.0.2.2")
	for _, label := range []string{"127.0.0.1", "10.0.2.2", appString(t, strAccounts)} {
		if !match(uiNode{Text: label}) {
			t.Errorf("missing account row for %q", label)
		}
	}
	for _, label := range []string{"", "127.0.0.10", "Settings"} {
		if match(uiNode{Text: label}) {
			t.Errorf("matched unrelated row %q", label)
		}
	}
}

func openAccounts(t *testing.T, e *androidEnv) {
	t.Helper()
	openSettings(t, e)
	match := settingsAccountRow(t, e.controlURL, *emulatorHost)
	tap(t, e.adb, waitForAppNode(t, e, "the Settings account row", match))
	option := appString(t, strCustomControlMenu)
	waitForAppNode(t, e, option, withText(option))
}

func switchToAccount(t *testing.T, e *androidEnv, login string) {
	t.Helper()
	openAccounts(t, e)
	tap(t, e.adb, waitForAppNode(t, e, login+" in the Accounts list", withText(login)))
	waitForMainText(t, e, appString(t, strConnected))
}

// waitForMainText waits for want, failing at once on the dialog a failed logout or switch shows.
func waitForMainText(t *testing.T, e *androidEnv, want string) {
	t.Helper()
	failed := appString(t, strLogoutFailed)
	n := waitForAppNode(t, e, want, func(n uiNode) bool { return n.Text == want || n.Text == failed })
	if n.Text == failed {
		// A terminal dialog bypasses pollUI's timeout diagnostics. Check both
		// sides of the failed logout without issuing another logout request.
		t.Logf("test control nodes after failure: %d", e.control.NumNodes())
		t.Logf("control reachability after failure: %q", e.probe(t, e.controlURL+"/waymesh-ready"))
		logUIDiagnostics(t, e.adb, uiScreen{}, nil)
		t.Fatalf("the app showed %q while waiting for %q", failed, want)
	}
}

func checkCurrentAccount(t *testing.T, e *androidEnv, login string) {
	t.Helper()
	openAccounts(t, e)
	pollUI(t, e.adb, login+" marked as the current account", func(s uiScreen) bool {
		return onlyCurrent(s, login)
	})
}

// onlyCurrent reports whether login's row is the only one marked, which Compose reports as checked.
func onlyCurrent(s uiScreen, login string) bool {
	checked := checkedNodes(s)
	return len(checked) == 1 && checked[0].holds(withText(login))
}

func checkedNodes(s uiScreen) []uiNode {
	var checked []uiNode
	for _, n := range s.nodes {
		if n.Checked {
			checked = append(checked, n)
		}
	}
	return checked
}

type browserTailnet struct {
	control    *testcontrol.Server
	controlURL string
	visits     atomic.Int32
	peerURL    string
}

func (e *androidEnv) startBrowserTailnet(t *testing.T) *browserTailnet {
	t.Helper()
	b := &browserTailnet{control: &testcontrol.Server{
		Logf:        logger.WithPrefix(t.Logf, "browser testcontrol: "),
		DERPMap:     e.derpMap,
		RequireAuth: true,
		AllOnline:   true,
	}}
	mux := http.NewServeMux()
	mux.Handle("/", b.control)
	mux.HandleFunc("/favicon.ico", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) })
	// testcontrol has no sign-in page, so visiting one completes the sign-in.
	mux.HandleFunc("/auth/", func(w http.ResponseWriter, r *http.Request) {
		if !b.control.CompleteAuth(r.URL.Path) {
			http.NotFound(w, r)
			return
		}
		b.visits.Add(1)
		fmt.Fprint(w, "signed in")
	})
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	b.controlURL = rewriteHost(t, srv.URL, *emulatorHost)
	b.control.ExplicitBaseURL = b.controlURL

	peer := &tsnet.Server{
		Dir:        t.TempDir(),
		ControlURL: srv.URL,
		Hostname:   browserPeerHostname,
		Ephemeral:  true,
		Logf:       logger.WithPrefix(t.Logf, "browser tsnet: "),
		Store:      new(mem.Store),
	}
	t.Cleanup(func() { peer.Close() })
	st := b.signIn(t, peer)
	lc, err := peer.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	ln, err := peer.Listen("tcp", ":80")
	if err != nil {
		t.Fatalf("browser tsnet Listen :80: %v", err)
	}
	t.Cleanup(func() { ln.Close() })
	go http.Serve(ln, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		who, err := lc.WhoIs(r.Context(), r.RemoteAddr)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		fmt.Fprint(w, who.UserProfile.LoginName)
	}))
	b.peerURL = fmt.Sprintf("http://%s/", st.TailscaleIPs[0])
	return b
}

func (b *browserTailnet) signIn(t *testing.T, s *tsnet.Server) *ipnstate.Status {
	t.Helper()
	if err := s.Start(); err != nil {
		t.Fatalf("browser tsnet Start: %v", err)
	}
	lc, err := s.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), *waitTimeout)
	defer cancel()
	for {
		if st, err := lc.Status(ctx); err == nil && st.AuthURL != "" && b.control.CompleteAuth(st.AuthURL) {
			break
		}
		if ctx.Err() != nil {
			t.Fatalf("browser tsnet got no sign-in URL in %v", *waitTimeout)
		}
		time.Sleep(500 * time.Millisecond)
	}
	st, err := s.Up(ctx)
	if err != nil {
		t.Fatalf("browser tsnet Up: %v", err)
	}
	return st
}

func (b *browserTailnet) requireLoginPage(t *testing.T, e *androidEnv) {
	t.Helper()
	out := e.adb.shellOutput(t, "cmd", "package", "query-activities", "-a", "android.intent.action.VIEW", "-d", b.controlURL+"/auth/x")
	if !strings.Contains(out, probePackage) {
		t.Fatalf("the stand-in browser doesn't open %s:\n%s", b.controlURL, out)
	}
}

func (b *browserTailnet) waitForVisits(t *testing.T, n int32) {
	t.Helper()
	for deadline := time.Now().Add(*waitTimeout); b.visits.Load() < n; time.Sleep(500 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("the app opened %s's sign-in page %d times, want %d", b.controlURL, b.visits.Load(), n)
		}
	}
}

func (e *androidEnv) waitForNewIdentity(t *testing.T, b *browserTailnet, previous string) string {
	t.Helper()
	var got string
	for deadline := time.Now().Add(*waitTimeout); time.Now().Before(deadline); time.Sleep(time.Second) {
		got = e.probe(t, b.peerURL)
		if _, login, ok := strings.Cut(got, "exit=0\nstatus=200\nbody="); ok {
			if login = strings.TrimSuffix(login, "\n"); login != "" && login != previous {
				return login
			}
		}
	}
	t.Fatalf("GET %s never named an account other than %q; last probe result %q", b.peerURL, previous, got)
	return ""
}

func TestCurrentAccount(t *testing.T) {
	const dump = `<hierarchy rotation="0"><node package="app.waymesh.android" bounds="[0,0][1080,2400]"><node checked="%v" bounds="[0,300][1080,480]"><node text="user-2@fake-control.example.net" bounds="[150,320][800,370]" /></node><node clickable="true" checked="%v" bounds="[0,480][1080,660]"><node text="user-3@fake-control.example.net" bounds="[150,500][800,550]" /></node></node></hierarchy>`
	for _, tt := range []struct {
		name          string
		first, second bool
		want          bool
	}{
		{"its row", true, false, true},
		{"the other row", false, true, false},
		{"both rows", true, true, false},
		{"no row", false, false, false},
	} {
		s, err := parseUIDump(fmt.Sprintf(dump, tt.first, tt.second))
		if err != nil {
			t.Fatal(err)
		}
		if got := onlyCurrent(s, "user-2@fake-control.example.net"); got != tt.want {
			t.Errorf("with %s checked, onlyCurrent = %v; want %v", tt.name, got, tt.want)
		}
	}
}
