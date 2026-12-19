// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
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
