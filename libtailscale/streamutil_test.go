// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"errors"
	"io"
	"testing"
	"testing/synctest"
	"time"
)

// fakeInputStream returns chunks in order, then (nil, err).
type fakeInputStream struct {
	chunks [][]byte
	err    error
	closed chan struct{}
}

func newFakeInputStream(err error, chunks ...string) *fakeInputStream {
	s := &fakeInputStream{err: err, closed: make(chan struct{})}
	for _, c := range chunks {
		s.chunks = append(s.chunks, []byte(c))
	}
	return s
}

func (s *fakeInputStream) Read() ([]byte, error) {
	if len(s.chunks) == 0 {
		return nil, s.err
	}
	b := s.chunks[0]
	s.chunks = s.chunks[1:]
	return b, nil
}

func (s *fakeInputStream) Close() error {
	close(s.closed)
	return nil
}

func (s *fakeInputStream) waitClosed(t *testing.T) {
	t.Helper()
	select {
	case <-s.closed:
	case <-time.After(5 * time.Second):
		t.Fatal("input stream was not closed")
	}
}

func TestAdaptInputStreamReadsToEOF(t *testing.T) {
	in := newFakeInputStream(nil, "hello, ", "world")
	got, err := io.ReadAll(adaptInputStream(in))
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != "hello, world" {
		t.Fatalf("read %q, want %q", got, "hello, world")
	}
	in.waitClosed(t)
}

func TestAdaptInputStreamReportsReadError(t *testing.T) {
	readErr := errors.New("provider revoked")
	in := newFakeInputStream(readErr, "partial")
	got, err := io.ReadAll(adaptInputStream(in))
	if !errors.Is(err, readErr) {
		t.Fatalf("ReadAll error = %v, want %v", err, readErr)
	}
	if string(got) != "partial" {
		t.Fatalf("read %q before the error, want %q", got, "partial")
	}
	in.waitClosed(t)
}

func TestAdaptInputStreamClosesWhenReaderQuits(t *testing.T) {
	in := newFakeInputStream(nil, "a", "b", "c")
	r := adaptInputStream(in)
	r.Close()
	in.waitClosed(t)
}

type blockingInputStream struct {
	*fakeInputStream
	reading chan struct{}
}

func (s *blockingInputStream) Read() ([]byte, error) {
	close(s.reading)
	<-s.closed
	return nil, io.ErrClosedPipe
}

func TestAdaptInputStreamCloseInterruptsProviderRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		in := &blockingInputStream{newFakeInputStream(nil), make(chan struct{})}
		r := adaptInputStream(in)
		<-in.reading
		r.Close()
		r.Close() // Neither a repeated close nor the pump's deferred close may close in twice.
		in.waitClosed(t)
		// synctest also waits for the pump to exit.
	})
}
