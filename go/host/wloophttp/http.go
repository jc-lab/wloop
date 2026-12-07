// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Package wloophttp implements the Host module `wloop_http` (see spec/ABI.md Appendix C and rust/guest/wloop-http).
// It is kept out of the core wloop package so that hosts which do not need HTTP do not pull it in.
package wloophttp

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
)

// HTTP error codes (category HOST).
const (
	CodeInvalidURL uint32 = 1
	CodeDenied     uint32 = 2
	CodeNetwork    uint32 = 3 // failure after a connection was established: the request may have been sent
	CodeTooLarge   uint32 = 4
	// CodeConnect: no connection could be established (DNS, refused, TLS handshake); the request was not sent.
	CodeConnect          uint32 = 5
	CodeTooManyRedirects uint32 = 6
)

const maxRedirects = 20

// Request headers dropped when a redirect turns the request into a body-less GET.
var bodyHeaders = []string{"content-type", "content-length", "content-encoding", "content-language", "content-location"}

// Request headers dropped when a redirect changes origin.
var credentialHeaders = []string{"authorization", "proxy-authorization", "cookie"}

// Options configures wloop_http.
type Options struct {
	// Allow is the list of allowed host names ("*.example.com" supported). If both Allow and AllowFunc are empty, everything is allowed.
	Allow []string
	// AllowFunc decides per URL whether it is allowed (takes precedence over Allow).
	AllowFunc func(u *url.URL) bool
	// MaxBodyBytes is the response body limit (default 16 MiB).
	MaxBodyBytes int64
	// DefaultTimeout is used when the Guest gives no timeout (default 30 seconds).
	DefaultTimeout time.Duration
	// Client is the HTTP client to use (default: a new http.Client with no timeout; timeouts are applied via context).
	// A copy of it is used whose CheckRedirect stops at the first response: redirects are followed by wloop_http
	// itself so that every hop is checked against Allow/AllowFunc.
	Client *http.Client
}

func (o *Options) allowed(u *url.URL) bool {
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

// Imports builds the wloop_http module to put in wloop.Config.Imports.
func Imports(opts Options) wloop.Imports {
	if opts.MaxBodyBytes <= 0 {
		opts.MaxBodyBytes = 16 << 20
	}
	if opts.DefaultTimeout <= 0 {
		opts.DefaultTimeout = 30 * time.Second
	}
	client := &http.Client{}
	if opts.Client != nil {
		c := *opts.Client
		client = &c
	}
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	hostErr := func(code uint32, format string, args ...any) *wloop.Error {
		return wloop.NewError(wloop.CategoryHost, code, format, args...)
	}
	// checkURL parses and checks a URL (the original one, or a redirect target resolved against base).
	checkURL := func(raw string, base *url.URL) (*url.URL, error) {
		u, err := url.Parse(raw)
		if err == nil && base != nil {
			u = base.ResolveReference(u)
		}
		if err != nil || u.Host == "" {
			if base != nil {
				return nil, hostErr(CodeInvalidURL, "invalid redirect location: %s", raw)
			}
			return nil, hostErr(CodeInvalidURL, "invalid URL: %s", raw)
		}
		if u.Scheme != "http" && u.Scheme != "https" {
			return nil, hostErr(CodeInvalidURL, "unsupported scheme: %s:", u.Scheme)
		}
		if !opts.allowed(u) {
			return nil, hostErr(CodeDenied, "host not allowed: %s", u.Hostname())
		}
		return u, nil
	}

	fetch := func(ctx context.Context, method, rawURL string, headers [][2]string, body *[]byte, timeoutMs *uint32, redirect *string) ([]any, error) {
		follow := redirect == nil || *redirect == "follow"
		if !follow && *redirect != "manual" {
			return nil, &wloop.Error{Category: wloop.CategoryInvalidArgument, Message: fmt.Sprintf("unsupported redirect mode: %s", *redirect)}
		}
		u, err := checkURL(rawURL, nil)
		if err != nil {
			return nil, err
		}
		limit := opts.DefaultTimeout
		if timeoutMs != nil {
			limit = time.Duration(*timeoutMs) * time.Millisecond
		}
		tctx, cancel := context.WithTimeout(ctx, limit)
		defer cancel()

		reqMethod := method
		var reqBody []byte
		if body != nil {
			reqBody = *body
		}

		fail := func(err error) ([]any, error) {
			var we *wloop.Error
			if errors.As(err, &we) {
				return nil, we
			}
			if ctx.Err() != nil {
				return nil, &wloop.Error{Category: wloop.CategoryCancelled, Message: fmt.Sprintf("%s %s cancelled", method, u), Cause: err}
			}
			if errors.Is(tctx.Err(), context.DeadlineExceeded) {
				return nil, &wloop.Error{Category: wloop.CategoryTimeout, Message: fmt.Sprintf("%s %s timed out after %d ms", method, u, limit.Milliseconds()), Cause: err}
			}
			code := CodeNetwork
			if isConnectFailure(err) {
				code = CodeConnect
			}
			return nil, &wloop.Error{Category: wloop.CategoryHost, Code: code, Message: fmt.Sprintf("%s %s failed: %v", reqMethod, u, unwrapURLError(err)), Cause: err}
		}

		var resp *http.Response
		for hops := 0; ; hops++ {
			var rd io.Reader
			if len(reqBody) > 0 {
				rd = bytes.NewReader(reqBody)
			}
			req, err := http.NewRequestWithContext(tctx, reqMethod, u.String(), rd)
			if err != nil {
				return nil, hostErr(CodeInvalidURL, "invalid request: %v", err)
			}
			for _, h := range headers {
				req.Header.Add(h[0], h[1])
			}
			resp, err = client.Do(req)
			if err != nil {
				return fail(err)
			}
			location := resp.Header.Get("Location")
			if !follow || !isRedirect(resp.StatusCode) || location == "" {
				break
			}
			resp.Body.Close()
			if hops == maxRedirects {
				return nil, hostErr(CodeTooManyRedirects, "%s %s: more than %d redirects", method, rawURL, maxRedirects)
			}
			next, err := checkURL(location, u)
			if err != nil {
				return nil, err
			}
			upper := strings.ToUpper(reqMethod)
			if (resp.StatusCode == 303 && upper != "HEAD") || ((resp.StatusCode == 301 || resp.StatusCode == 302) && upper == "POST") {
				reqMethod, reqBody = "GET", nil
				headers = without(headers, bodyHeaders)
			}
			if origin(next) != origin(u) {
				headers = without(headers, credentialHeaders)
			}
			u = next
		}
		defer resp.Body.Close()
		if resp.ContentLength > opts.MaxBodyBytes {
			return fail(hostErr(CodeTooLarge, "response body (%d bytes) exceeds %d bytes", resp.ContentLength, opts.MaxBodyBytes))
		}
		data, err := io.ReadAll(io.LimitReader(resp.Body, opts.MaxBodyBytes+1))
		if err != nil {
			return fail(err)
		}
		if int64(len(data)) > opts.MaxBodyBytes {
			return fail(hostErr(CodeTooLarge, "response body exceeds %d bytes", opts.MaxBodyBytes))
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

	return wloop.Imports{"wloop_http": {"fetch": wloop.AsyncFunc(fetch)}}
}

func isRedirect(status int) bool {
	switch status {
	case 301, 302, 303, 307, 308:
		return true
	}
	return false
}

func origin(u *url.URL) string {
	port := u.Port()
	if port == "" {
		port = map[string]string{"http": "80", "https": "443"}[u.Scheme]
	}
	return u.Scheme + "://" + strings.ToLower(u.Hostname()) + ":" + port
}

// without returns headers minus the given names (compared case-insensitively). It never modifies its input.
func without(headers [][2]string, names []string) [][2]string {
	out := make([][2]string, 0, len(headers))
	for _, h := range headers {
		if !slices.Contains(names, strings.ToLower(h[0])) {
			out = append(out, h)
		}
	}
	return out
}

// isConnectFailure reports whether err positively comes from setting up the connection (DNS, TCP connect, TLS
// handshake), i.e. no byte of the request was written. Anything else is reported as CodeNetwork.
func isConnectFailure(err error) bool {
	var op *net.OpError
	if errors.As(err, &op) && (op.Op == "dial" || op.Op == "proxyconnect") {
		return true
	}
	var dns *net.DNSError
	if errors.As(err, &dns) {
		return true
	}
	var cert *tls.CertificateVerificationError
	if errors.As(err, &cert) {
		return true
	}
	var rec tls.RecordHeaderError
	return errors.As(err, &rec)
}

func unwrapURLError(err error) error {
	var ue *url.Error
	if errors.As(err, &ue) {
		return ue.Err
	}
	return err
}
