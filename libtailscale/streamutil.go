// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"fmt"
	"io"
	"sync"
)

type inputStreamReader struct {
	*io.PipeReader
	closeInput func()
}

func (r *inputStreamReader) Close() error {
	err := r.PipeReader.Close()
	// The pump may be blocked in the provider's Read, not in a pipe write.
	r.closeInput()
	return err
}

// adaptInputStream wraps an [InputStream] into an [io.ReadCloser] and takes
// ownership of in. A goroutine streams reads into a pipe and closes in once
// the stream ends, fails, or the returned reader is closed.
func adaptInputStream(in InputStream) io.ReadCloser {
	if in == nil {
		return nil
	}
	r, w := io.Pipe()
	closeInput := sync.OnceFunc(func() { in.Close() })
	go func() {
		defer closeInput()
		for {
			b, err := in.Read()
			if err != nil {
				w.CloseWithError(fmt.Errorf("reading input stream: %w", err))
				return
			}
			if b == nil {
				w.Close()
				return
			}
			if _, err := w.Write(b); err != nil {
				return
			}
		}
	}()
	return &inputStreamReader{r, closeInput}
}
