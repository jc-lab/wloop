// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

// Go implementation of the Host module `wloop_http` (see spec/ABI.md Appendix C and rust/guest/wloop-http).

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"
)

// HTTP error codes (category HOST).
const (
	HTTPInvalidURL uint32 = 1
	HTTPDenied     uint32 = 2
	HTTPNetwork    uint32 = 3
	HTTPTooLarge   uint32 = 4
)

// HTTPOptions configures wloop_http.
type HTTPOptions struct {
	// Allow is the list of allowed host names ("*.example.com" supported). If both Allow and AllowFunc are empty, everything is allowed.
	Allow []string
	// AllowFunc decides per URL whether it is allowed (takes precedence over Allow).
	AllowFunc func(u *url.URL) bool
	// MaxBodyBytes is the response body limit (default 16 MiB).
	MaxBodyBytes int64
	// DefaultTimeout is used when the Guest gives no timeout (default 30 seconds).
	DefaultTimeout time.Duration
	// Client is the HTTP client to use (default: a new http.Client with no timeout; timeouts are applied via context).
	Client *http.Client
}

func (o *HTTPOptions) allowed(u *url.URL) bool {
	if o.AllowFunc != nil {
		return o.AllowFunc(u)
	}
	if len(o.Allow) == 0 {
		return true
	}
	host := strings.ToLower(u.Hostname())
	return slices.ContainsFunc(o.Allow, func(a string) bool {
		p := strings.ToLower(a)
		if strings.HasPrefix(p, "*.") {
			return strings.HasSuffix(host, p[1:])
		}
		return host == p
	})
}

// HTTPImports builds the wloop_http module to put in Config.Imports.
func HTTPImports(opts HTTPOptions) Imports {
	if opts.MaxBodyBytes <= 0 {
		opts.MaxBodyBytes = 16 << 20
	}
	if opts.DefaultTimeout <= 0 {
		opts.DefaultTimeout = 30 * time.Second
	}
	client := opts.Client
	if client == nil {
		client = &http.Client{}
	}
	hostErr := func(code uint32, format string, args ...any) *Error {
		return NewError(CategoryHost, code, format, args...)
	}

	fetch := func(ctx context.Context, method, rawURL string, headers [][2]string, body *[]byte, timeoutMs *uint32) ([]any, error) {
		u, err := url.Parse(rawURL)
		if err != nil || u.Host == "" {
			return nil, hostErr(HTTPInvalidURL, "invalid URL: %s", rawURL)
		}
		if u.Scheme != "http" && u.Scheme != "https" {
			return nil, hostErr(HTTPInvalidURL, "unsupported scheme: %s:", u.Scheme)
		}
		if !opts.allowed(u) {
			return nil, hostErr(HTTPDenied, "host not allowed: %s", u.Hostname())
		}
		limit := opts.DefaultTimeout
		if timeoutMs != nil {
			limit = time.Duration(*timeoutMs) * time.Millisecond
		}
		tctx, cancel := context.WithTimeout(ctx, limit)
		defer cancel()

		var rd io.Reader
		if body != nil && len(*body) > 0 {
			rd = strings.NewReader(string(*body))
		}
		req, err := http.NewRequestWithContext(tctx, method, u.String(), rd)
		if err != nil {
			return nil, hostErr(HTTPInvalidURL, "invalid request: %v", err)
		}
		for _, h := range headers {
			req.Header.Add(h[0], h[1])
		}

		fail := func(err error) ([]any, error) {
			var we *Error
			if errors.As(err, &we) {
				return nil, we
			}
			if ctx.Err() != nil {
				return nil, &Error{Category: CategoryCancelled, Message: fmt.Sprintf("%s %s cancelled", method, u), Cause: err}
			}
			if errors.Is(tctx.Err(), context.DeadlineExceeded) {
				return nil, &Error{Category: CategoryTimeout, Message: fmt.Sprintf("%s %s timed out after %d ms", method, u, limit.Milliseconds()), Cause: err}
			}
			return nil, &Error{Category: CategoryHost, Code: HTTPNetwork, Message: fmt.Sprintf("%s %s failed: %v", method, u, unwrapURLError(err)), Cause: err}
		}

		resp, err := client.Do(req)
		if err != nil {
			return fail(err)
		}
		defer resp.Body.Close()
		if resp.ContentLength > opts.MaxBodyBytes {
			return fail(hostErr(HTTPTooLarge, "response body (%d bytes) exceeds %d bytes", resp.ContentLength, opts.MaxBodyBytes))
		}
		data, err := io.ReadAll(io.LimitReader(resp.Body, opts.MaxBodyBytes+1))
		if err != nil {
			return fail(err)
		}
		if int64(len(data)) > opts.MaxBodyBytes {
			return fail(hostErr(HTTPTooLarge, "response body exceeds %d bytes", opts.MaxBodyBytes))
		}

		keys := make([]string, 0, len(resp.Header))
		for k := range resp.Header {
			keys = append(keys, k)
		}
		slices.Sort(keys)
		hs := make([][2]string, 0, len(keys))
		for _, k := range keys {
			for _, v := range resp.Header[k] {
				hs = append(hs, [2]string{strings.ToLower(k), v})
			}
		}
		return []any{uint32(resp.StatusCode), hs, data}, nil
	}

	return Imports{"wloop_http": {"fetch": AsyncFunc(fetch)}}
}

func unwrapURLError(err error) error {
	var ue *url.Error
	if errors.As(err, &ue) {
		return ue.Err
	}
	return err
}
