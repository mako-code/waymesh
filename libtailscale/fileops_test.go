// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"os"
	"testing"
	"time"
)

type testFileMetadata struct{ ShareFileHelper }

func (testFileMetadata) GetFileInfo(string) (string, error) {
	return `{"name":"draft.pdf.partial","size":4294967312,"modTime":1700123456789}`, nil
}

func TestAndroidFileStatPreservesMetadata(t *testing.T) {
	got, err := newAndroidFileOps(testFileMetadata{}).Stat("draft.pdf.partial")
	if err != nil {
		t.Fatal(err)
	}
	if got.Name() != "draft.pdf.partial" || got.Size() != 4294967312 || !got.ModTime().Equal(time.UnixMilli(1700123456789)) {
		t.Fatalf("received name=%q size=%d time=%v", got.Name(), got.Size(), got.ModTime())
	}
}

func TestAndroidFileOpsUsesHelperSetAfterCreation(t *testing.T) {
	ops := newAndroidFileOps(nil)
	if _, _, err := ops.OpenWriter("photo.jpg", 0, 0o600); err == nil {
		t.Fatal("OpenWriter succeeded without a ShareFileHelper")
	}
	ops.setHelper(testFileMetadata{})
	got, err := ops.Stat("draft.pdf.partial")
	if err != nil {
		t.Fatal(err)
	}
	if got.Name() != "draft.pdf.partial" {
		t.Fatalf("Stat name = %q, want %q", got.Name(), "draft.pdf.partial")
	}
}

// testFolder fails the test if a missing file is looked up, since the lookup
// can prompt for a folder and block.
type testFolder struct {
	ShareFileHelper
	t       *testing.T
	names   string
	deleted string
}

func (f *testFolder) ListFilesJSON(string) (string, error) { return f.names, nil }

func (f *testFolder) GetFileURI(name string) (string, error) {
	if f.names == "[]" {
		f.t.Errorf("GetFileURI(%q) called for a missing file", name)
	}
	return "content://" + name, nil
}

func (f *testFolder) DeleteFile(uri string) error {
	f.deleted = uri
	return nil
}

func TestAndroidFileRemove(t *testing.T) {
	missing := &testFolder{t: t, names: "[]"}
	if err := newAndroidFileOps(missing).Remove("a.partial"); !os.IsNotExist(err) {
		t.Errorf("Remove of a missing file = %v, want a not-exist error", err)
	}
	present := &testFolder{t: t, names: `["a.partial"]`}
	if err := newAndroidFileOps(present).Remove("a.partial"); err != nil {
		t.Fatal(err)
	}
	if want := "content://a.partial"; present.deleted != want {
		t.Errorf("deleted %q, want %q", present.deleted, want)
	}
}
