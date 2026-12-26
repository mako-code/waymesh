// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"slices"
	"testing"
)

func TestCompleteTextEntry(t *testing.T) {
	const want = "http://127.0.0.1:45051"
	field := uiNode{Class: editTextClass, Package: androidPackage, Enabled: true, Focused: true, Bounds: "[84,838][996,985]"}
	var sent []string
	step := completeTextEntry(field, want, func(suffix string) { sent = append(sent, suffix) })
	observe := func(value string) bool {
		n := field
		n.Text = value
		return step(uiScreen{nodes: []uiNode{n}})
	}
	if observe("h") || observe("http:") || len(sent) != 0 {
		t.Fatal("acted on input that was still changing")
	}
	if observe("http:") || !slices.Equal(sent, []string{"//127.0.0.1:45051"}) {
		t.Fatal("a stable prefix should cause only its missing suffix to be entered")
	}
	for _, value := range []string{"http:", "http://127", "http://127", want + "1"} {
		if observe(value) || len(sent) != 1 {
			t.Fatal("accepted incomplete or incorrect input, or typed again")
		}
	}
	if !observe(want) || len(sent) != 1 {
		t.Fatal("expected the exact value to complete entry without more input")
	}
}

func TestTextEntryRejectsUnsafeContinuation(t *testing.T) {
	const want = "http://127.0.0.1:45051"
	field := uiNode{Class: editTextClass, Package: androidPackage, Enabled: true, Focused: true, Bounds: "[84,838][996,985]"}
	for name, change := range map[string]func(*uiNode){
		"empty":         func(n *uiNode) { n.Text = "" },
		"wrong value":   func(n *uiNode) { n.Text = "http://127.0.0.2" },
		"unfocused":     func(n *uiNode) { n.Focused = false },
		"disabled":      func(n *uiNode) { n.Enabled = false },
		"other app":     func(n *uiNode) { n.Package = "other" },
		"other field":   func(n *uiNode) { n.ResourceID = "another" },
		"not editable":  func(n *uiNode) { n.Class = "android.widget.TextView" },
		"password":      func(n *uiNode) { n.Password = true },
		"absent bounds": func(n *uiNode) { n.Bounds = "" },
	} {
		n := field
		n.Text = "http:"
		change(&n)
		step := completeTextEntry(field, want, func(string) { t.Errorf("%s: unexpected input", name) })
		s := uiScreen{nodes: []uiNode{n}}
		if step(s) || step(s) {
			t.Errorf("%s: incorrectly accepted input", name)
		}
	}
}

func TestTextEntryWaitsForStableField(t *testing.T) {
	const want = "http://127.0.0.1:45051"
	field := uiNode{Class: editTextClass, Package: androidPackage, Enabled: true, Bounds: "[84,946][996,1093]"}
	step := completeTextEntry(field, want, func(string) { t.Error("typed while the field was changing") })
	n := field
	n.Text = "http:"
	if step(uiScreen{nodes: []uiNode{n}}) {
		t.Fatal("accepted a partial value before the field gained focus")
	}
	n.Focused = true
	for _, bounds := range []string{field.Bounds, "[84,838][996,985]", "", "[84,838][996,985]"} {
		n.Bounds = bounds
		if step(uiScreen{nodes: []uiNode{n}}) {
			t.Fatal("accepted a partial value while the keyboard was moving the field")
		}
	}
	n.Text = want
	if !step(uiScreen{nodes: []uiNode{n}}) {
		t.Fatal("expected input to finish on its own")
	}
}

func TestMaskedTextEntry(t *testing.T) {
	field := uiNode{Class: editTextClass, Package: androidPackage, Enabled: true, Focused: true, Password: true, Bounds: "[0,0][80,20]"}
	step := completeTextEntry(field, "abcd", func(string) { t.Error("unexpected input in a password field") })
	for _, value := range []string{"", "a", "a", "••", "••", "•••••", "wxyz", "••••"} {
		n := field
		n.Text = value
		if step(uiScreen{nodes: []uiNode{n}}) != (value == "••••") {
			t.Error("expected only the complete password mask to match")
		}
	}
}
