// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"maps"
	"mime/multipart"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/textproto"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
)

// CallLocalAPI is the method for making localapi calls from Kotlin. It calls
// the given endpoint on the local API using the given HTTP method and
// optionally sending the given body. It returns a Response representing the
// result of the call and an error if the call could not be completed or the
// local API returned a status code in the 400 series or greater.
// Note - Response includes a response body available from the Body method, it
// is the caller's responsibility to close this.
func (app *App) CallLocalAPI(timeoutMillis int, method, endpoint string, body InputStream) (LocalAPIResponse, error) {
	return app.callLocalAPI(timeoutMillis, method, endpoint, nil, adaptInputStream(body))
}

// CallLocalAPIMultipart is like CallLocalAPI, but instead of uploading a
// generic body, it uploads a multipart/form-encoded body consisting of the
// supplied parts.
func (app *App) CallLocalAPIMultipart(timeoutMillis int, method, endpoint string, parts FileParts) (LocalAPIResponse, error) {
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in CallLocalAPIMultipart %s: %s", p, debug.Stack())
			panic(p)
		}
	}()

	r, w := io.Pipe()
	mw := multipart.NewWriter(w)
	header := make(http.Header)
	header.Set("Content-Type", mw.FormDataContentType())
	// Closing r stops a blocked write. Cancel the active part too, since the
	// writer may instead be blocked reading from the provider.
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		w.CloseWithError(writeMultipart(ctx, mw, parts))
	}()
	return app.callLocalAPI(timeoutMillis, method, endpoint, header, &inputStreamReader{r, cancel})
}

// writeMultipart writes parts to mw and closes every part body.
func writeMultipart(ctx context.Context, mw *multipart.Writer, parts FileParts) error {
	var err error
	for i := int32(0); i < parts.Len(); i++ {
		part := parts.Get(i)
		if err != nil {
			part.Body.Close()
			continue
		}
		err = writePart(ctx, mw, part)
	}
	if err != nil {
		return err
	}
	if err := mw.Close(); err != nil {
		return fmt.Errorf("Close MultipartWriter: %w", err)
	}
	return nil
}

func writePart(ctx context.Context, mw *multipart.Writer, part *FilePart) error {
	contentType := "application/octet-stream"
	if part.ContentType != "" {
		contentType = part.ContentType
	}
	header := make(textproto.MIMEHeader, 3)
	header.Set("Content-Disposition",
		fmt.Sprintf(`form-data; name="%s"; filename="%s"`,
			escapeQuotes("file"), escapeQuotes(part.Filename)))
	header.Set("Content-Type", contentType)
	header.Set("Content-Length", strconv.FormatInt(part.ContentLength, 10))
	p, err := mw.CreatePart(header)
	if err != nil {
		part.Body.Close()
		return fmt.Errorf("CreatePart: %w", err)
	}
	body := adaptInputStream(part.Body)
	defer body.Close()
	stop := context.AfterFunc(ctx, func() { body.Close() })
	defer stop()
	if _, err := io.Copy(p, body); err != nil {
		return fmt.Errorf("Copy: %w", err)
	}
	return nil
}

func (app *App) NotifyPolicyChanged() {
	app.policyStore.notifyChanged()
}

func (app *App) SetClientLoggingEnabled(enabled bool) {
	app.logMu.Lock()
	defer app.logMu.Unlock()
	if app.logger == nil {
		app.pendingLogging = &enabled
		return
	}
	app.logger.SetEnabled(enabled)
}

func (app *App) EditPrefs(prefs ipn.MaskedPrefs) (LocalAPIResponse, error) {
	r, w := io.Pipe()
	go func() {
		defer w.Close()
		enc := json.NewEncoder(w)
		if err := enc.Encode(prefs); err != nil {
			log.Printf("Error encoding preferences: %v", err)
		}
	}()
	return app.callLocalAPI(30000, "PATCH", "prefs", nil, r)
}

func (app *App) callLocalAPI(timeoutMillis int, method, endpoint string, header http.Header, body io.ReadCloser) (LocalAPIResponse, error) {
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in callLocalAPI %s: %s", p, debug.Stack())
			panic(p)
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(uint64(timeoutMillis)*uint64(time.Millisecond)))
	defer cancel()

	if body != nil {
		defer body.Close()
	}
	if err := app.waitReady(ctx); err != nil {
		return nil, err
	}

	// Logout forwards this context to the control-plane registration request.
	// Keep only the last milestone, never URLs, account IDs or request data.
	var logoutStage atomic.Value
	if method == http.MethodPost && endpoint == "/localapi/v0/logout" {
		logoutStage.Store("no control connection observed")
		ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
			GotConn: func(httptrace.GotConnInfo) { logoutStage.Store("control connection acquired") },
			WroteRequest: func(info httptrace.WroteRequestInfo) {
				if info.Err == nil {
					logoutStage.Store("control request written")
				}
			},
			GotFirstResponseByte: func() { logoutStage.Store("control response started") },
		})
	}
	req, err := http.NewRequestWithContext(ctx, method, endpoint, body)
	if err != nil {
		return nil, fmt.Errorf("error creating new request for %s: %w", endpoint, err)
	}
	maps.Copy(req.Header, header)
	deadline, _ := ctx.Deadline()
	pipeReader, pipeWriter := net.Pipe()
	pipeReader.SetDeadline(deadline)
	pipeWriter.SetDeadline(deadline)

	resp := &Response{
		headers:          http.Header{},
		status:           http.StatusOK,
		bodyReader:       pipeReader,
		bodyWriter:       pipeWriter,
		startWritingBody: make(chan interface{}),
	}

	go func() {
		defer func() {
			if p := recover(); p != nil {
				log.Printf("panic in CallLocalAPI.ServeHTTP %s: %s", p, debug.Stack())
				panic(p)
			}
		}()

		defer pipeWriter.Close()
		app.localAPIHandler.ServeHTTP(resp, req)
		resp.Flush()
	}()

	select {
	case <-resp.startWritingBody:
		return resp, nil
	case <-ctx.Done():
		if stage := logoutStage.Load(); stage != nil {
			return nil, fmt.Errorf("timeout for %s (%s)", endpoint, stage)
		}
		return nil, fmt.Errorf("timeout for %s", endpoint)
	}
}

// Response represents the result of processing an localAPI request.
// On completion, the response body can be read out of the bodyWriter.
type Response struct {
	headers              http.Header
	status               int
	bodyWriter           net.Conn
	bodyReader           net.Conn
	startWritingBody     chan interface{}
	startWritingBodyOnce sync.Once
}

func (r *Response) Header() http.Header {
	return r.headers
}

// Write writes the data to the response body which an then be
// read out as a json object.
func (r *Response) Write(data []byte) (int, error) {
	r.Flush()
	if r.status == 0 {
		r.WriteHeader(http.StatusOK)
	}
	return r.bodyWriter.Write(data)
}

func (r *Response) WriteHeader(statusCode int) {
	r.status = statusCode
}

func (r *Response) Body() net.Conn {
	return r.bodyReader
}

func (r *Response) BodyBytes() ([]byte, error) {
	return io.ReadAll(r.bodyReader)
}

func (r *Response) BodyInputStream() InputStream {
	return nil
}

func (r *Response) StatusCode() int {
	return r.status
}

func (r *Response) Flush() {
	r.startWritingBodyOnce.Do(func() {
		close(r.startWritingBody)
	})
}

// Below taken from Go stdlib
var quoteEscaper = strings.NewReplacer("\\", "\\\\", `"`, "\\\"")

func escapeQuotes(s string) string {
	return quoteEscaper.Replace(s)
}
