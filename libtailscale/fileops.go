// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package libtailscale

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"slices"
	"strings"
	"sync/atomic"
	"time"

	"tailscale.com/feature/taildrop"
)

// androidFileOps implements [taildrop.FileOps] using the Android ShareFileHelper.
// Kotlin may supply the helper after the backend has started.
type androidFileOps struct {
	helper atomic.Pointer[ShareFileHelper]
}

var _ taildrop.FileOps = (*androidFileOps)(nil)

var errNoShareFileHelper = errors.New("taildrop: Android share file helper is not set yet")

func newAndroidFileOps(helper ShareFileHelper) *androidFileOps {
	ops := new(androidFileOps)
	ops.setHelper(helper)
	return ops
}

func (ops *androidFileOps) setHelper(helper ShareFileHelper) {
	if helper != nil {
		ops.helper.Store(&helper)
	}
}

func (ops *androidFileOps) shareFileHelper() (ShareFileHelper, error) {
	if h := ops.helper.Load(); h != nil {
		return *h, nil
	}
	return nil, errNoShareFileHelper
}

func (ops *androidFileOps) OpenWriter(name string, offset int64, _ os.FileMode) (io.WriteCloser, string, error) {
	helper, err := ops.shareFileHelper()
	if err != nil {
		return nil, "", err
	}
	wc, err := helper.OpenFileWriter(name, offset)
	if err != nil {
		return nil, "", err
	}
	uri, err := helper.GetFileURI(name)
	if err != nil {
		wc.Close()
		return nil, "", err
	}
	return wc, uri, nil
}

func (ops *androidFileOps) Remove(baseName string) error {
	// Android uses direct mode. The only files Taildrop owns for deferred
	// removal are partials, never completed files in the user's directory.
	if !strings.HasSuffix(baseName, ".partial") {
		return os.ErrNotExist
	}
	helper, err := ops.shareFileHelper()
	if err != nil {
		return err
	}
	// A provider lookup error alone can't tell the deleter whether to retry.
	// Recheck only this name, without registering a new directory scan.
	names, err := listFiles(helper, baseName)
	if err != nil {
		return err
	}
	if !slices.Contains(names, baseName) {
		return os.ErrNotExist
	}
	uri, err := helper.GetFileURI(baseName)
	if err != nil {
		return err
	}
	return helper.DeleteFile(uri)
}

func (ops *androidFileOps) Rename(oldPath, newName string) (string, error) {
	helper, err := ops.shareFileHelper()
	if err != nil {
		return "", err
	}
	return helper.RenameFile(oldPath, newName)
}

func (ops *androidFileOps) ListFiles() ([]string, error) {
	helper, err := ops.shareFileHelper()
	if err != nil {
		return nil, err
	}
	return listFiles(helper, "")
}

func listFiles(helper ShareFileHelper, suffix string) ([]string, error) {
	namesJSON, err := helper.ListFilesJSON(suffix)
	if err != nil {
		return nil, err
	}
	var names []string
	if err := json.Unmarshal([]byte(namesJSON), &names); err != nil {
		return nil, err
	}
	// The upstream deleter interprets a Windows .deleted marker as permission
	// to immediately remove its namesake. Android never creates those markers.
	return slices.DeleteFunc(names, func(name string) bool { return strings.HasSuffix(name, ".deleted") }), nil
}

func (ops *androidFileOps) OpenReader(name string) (io.ReadCloser, error) {
	helper, err := ops.shareFileHelper()
	if err != nil {
		return nil, err
	}
	in, err := helper.OpenFileReader(name)
	if err != nil {
		return nil, err
	}
	return adaptInputStream(in), nil
}

func (ops *androidFileOps) Stat(name string) (os.FileInfo, error) {
	helper, err := ops.shareFileHelper()
	if err != nil {
		return nil, err
	}
	infoJSON, err := helper.GetFileInfo(name)
	if err != nil {
		return nil, err
	}
	var fi androidFileInfo
	if err := json.Unmarshal([]byte(infoJSON), &fi.data); err != nil {
		return nil, err
	}
	return &fi, nil
}

type androidFileInfoJSON struct {
	Name    string `json:"name"`
	Size    int64  `json:"size"`
	ModTime int64  `json:"modTime"`
}

type androidFileInfo struct {
	data androidFileInfoJSON
}

var _ os.FileInfo = (*androidFileInfo)(nil)

func (fi *androidFileInfo) Name() string       { return fi.data.Name }
func (fi *androidFileInfo) Size() int64        { return fi.data.Size }
func (fi *androidFileInfo) Mode() os.FileMode  { return 0o600 }
func (fi *androidFileInfo) ModTime() time.Time { return time.UnixMilli(fi.data.ModTime) }
func (fi *androidFileInfo) IsDir() bool        { return false }
func (fi *androidFileInfo) Sys() any           { return nil }
