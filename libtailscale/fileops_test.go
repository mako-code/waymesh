// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"errors"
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

// testFolder fails the test if a missing file is looked up for deletion.
type testFolder struct {
	ShareFileHelper
	t          *testing.T
	names      string
	listErr    error
	listSuffix string
	deleted    string
}

func (f *testFolder) ListFilesJSON(suffix string) (string, error) {
	f.listSuffix = suffix
	return f.names, f.listErr
}

func (f *testFolder) GetFileURI(name string) (string, error) {
	if f.names == "[]" || f.listErr != nil {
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
	if present.listSuffix != "a.partial" {
		t.Errorf("Remove re-registered the directory with suffix %q", present.listSuffix)
	}
	similar := &testFolder{t: t, names: `["other-a.partial"]`}
	if err := newAndroidFileOps(similar).Remove("a.partial"); !os.IsNotExist(err) || similar.deleted != "" {
		t.Errorf("Remove with a suffix match = %v, deleted %q", err, similar.deleted)
	}
	inaccessible := &testFolder{t: t, listErr: os.ErrPermission}
	if err := newAndroidFileOps(inaccessible).Remove("a.partial"); !errors.Is(err, os.ErrPermission) {
		t.Errorf("Remove of an inaccessible file = %v, want permission error", err)
	}
}

func TestAndroidFileRemoveIgnoresWindowsDeletionMarkers(t *testing.T) {
	// In direct mode Android never creates deletion markers. A stray one
	// in a user-picked tree must not authorize deletion of its namesake.
	folder := &testFolder{t: t, names: `["report.pdf","report.pdf.deleted","a.partial.deleted"]`}
	ops := newAndroidFileOps(folder)
	names, err := ops.ListFiles()
	if err != nil || folder.listSuffix != "" || len(names) != 1 || names[0] != "report.pdf" {
		t.Fatalf("ListFiles() = %v, %v, want only report.pdf", names, err)
	}
	for _, name := range []string{"report.pdf", "report.pdf.deleted"} {
		if err := ops.Remove(name); !os.IsNotExist(err) {
			t.Errorf("Remove(%q) = %v, want not-exist", name, err)
		}
	}
	if folder.deleted != "" {
		t.Errorf("deleted %q in direct mode", folder.deleted)
	}
}
