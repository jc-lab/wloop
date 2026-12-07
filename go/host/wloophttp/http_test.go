// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloophttp_test

// Runs examples/http-fetch/guest against a local HTTP server (same as js/host/test/http.test.ts).

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
	"github.com/jc-lab/wloop/go/host/wloophttp"
)

type httpServer struct {
	*httptest.Server
	slowAborted, inFlight, maxInFlight atomic.Int32
}

func newHTTPServer(t *testing.T) *httpServer {
	s := &httpServer{}
	mux := http.NewServeMux()
	mux.HandleFunc("/page", func(w http.ResponseWriter, r *http.Request) {
		name := r.URL.Query().Get("name")
		if name == "" {
			name = "page"
		}
		delay, _ := strconv.Atoi(r.URL.Query().Get("delay"))
		n := s.inFlight.Add(1)
		for {
			m := s.maxInFlight.Load()
			if n <= m || s.maxInFlight.CompareAndSwap(m, n) {
				break
			}
		}
		time.Sleep(time.Duration(delay) * time.Millisecond)
		s.inFlight.Add(-1)
		w.Header().Set("content-type", "text/html")
		fmt.Fprintf(w, "<html><head><title> %s </title></head><body>hi</body></html>", name)
	})
	mux.HandleFunc("/notitle", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "<p>no title</p>") })
	mux.HandleFunc("/missing", func(w http.ResponseWriter, _ *http.Request) { http.Error(w, "not found", 404) })
	mux.HandleFunc("/slow", func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-time.After(5 * time.Second):
			io.WriteString(w, "<title>slow</title>")
		case <-r.Context().Done():
			s.slowAborted.Add(1)
		}
	})
	mux.HandleFunc("/big", func(w http.ResponseWriter, r *http.Request) {
		n, _ := strconv.Atoi(r.URL.Query().Get("n"))
		io.WriteString(w, strings.Repeat("a", n))
	})
	mux.HandleFunc("/echo", func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, "%s %s %s", r.Method, r.Header.Get("content-type"), b)
	})
	mux.HandleFunc("/redirect", func(w http.ResponseWriter, r *http.Request) {
		status, _ := strconv.Atoi(r.URL.Query().Get("status"))
		w.Header().Set("location", r.URL.Query().Get("to"))
		w.WriteHeader(status)
		io.WriteString(w, "redirecting")
	})
	mux.HandleFunc("/loop", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("location", "/loop")
		w.WriteHeader(302)
	})
	mux.HandleFunc("/inspect", func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		h := func(n string) string {
			if v := r.Header.Get(n); v != "" {
				return v
			}
			return "-"
		}
		fmt.Fprintf(w, "%s auth=%s cookie=%s type=%s body=%s", r.Method, h("authorization"), h("cookie"), h("content-type"), b)
	})
	mux.HandleFunc("/drop", func(w http.ResponseWriter, _ *http.Request) {
		conn, _, _ := w.(http.Hijacker).Hijack() // connection established, request received, no response
		conn.Close()
	})
	s.Server = httptest.NewServer(mux)
	t.Cleanup(s.Close)
	return s
}

func loadHTTP(t *testing.T, opts wloophttp.Options) *wloop.Instance {
	t.Helper()
	inst, err := wloop.New(context.Background(), readWasm(t, "http_fetch_guest.wasm"), wloop.Config{Imports: wloophttp.Imports(opts)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = inst.Close(context.Background()) })
	return inst
}

func TestHTTPFetchExample(t *testing.T) {
	srv := newHTTPServer(t)
	base := srv.URL
	otherOrigin := strings.Replace(base, "127.0.0.1", "localhost", 1) // the same server under another origin

	t.Run("fetches a page and extracts the title", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		eq(t, call(t, inst, "fetch_title", base+"/page?name=Hello%20wloop"), "Hello wloop")
	})

	t.Run("fetches many pages concurrently, keeping order", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		srv.maxInFlight.Store(0)
		urls := make([]string, 20)
		want := make([]any, 20)
		for k := range urls {
			urls[k] = fmt.Sprintf("%s/page?name=p%d&delay=50", base, k)
			want[k] = fmt.Sprintf("p%d", k)
		}
		t0 := time.Now()
		eq(t, call(t, inst, "fetch_titles", urls), want)
		ok(t, srv.maxInFlight.Load() > 1, "requests should overlap", srv.maxInFlight.Load())
		ok(t, time.Since(t0) < 20*50*time.Millisecond, time.Since(t0))
	})

	t.Run("returns per-item errors in a batch", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		r := call(t, inst, "fetch_titles", []string{base + "/page?name=ok", base + "/missing", base + "/notitle", "nope://x"}).([]any)
		eq(t, r[0], "ok")
		e1, _ := r[1].(*wloop.Error)
		ok(t, e1 != nil && e1.Category == wloop.CategoryGuest && e1.Code == 404 && strings.Contains(e1.Message, "HTTP 404"), r[1])
		e2, _ := r[2].(*wloop.Error)
		ok(t, e2 != nil && strings.Contains(e2.Message, "no <title>"), r[2])
		e3, _ := r[3].(*wloop.Error)
		ok(t, e3 != nil && e3.Category == wloop.CategoryHost && e3.Code == wloophttp.CodeInvalidURL, r[3])
	})

	t.Run("POST with body and headers", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		eq(t, call(t, inst, "post_echo", base+"/echo", "안녕 wloop"), "200 POST text/plain 안녕 wloop")
	})

	t.Run("guest timeout aborts the in-flight HTTP request", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		srv.slowAborted.Store(0)
		wantErr(t, callErr(t, inst, "fetch_title_within", base+"/slow", uint32(50)), wloop.CategoryTimeout, "timed out after 50 ms")
		eventually(t, "server sees the connection closed", func() bool { return srv.slowAborted.Load() == 1 })
		g, h := inst.Pending()
		eq(t, [2]int{g, h}, [2]int{0, 0})
	})

	t.Run("host-side cancellation via ctx", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		srv.slowAborted.Store(0)
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
		defer cancel()
		_, err := inst.Call(ctx, "fetch_title", base+"/slow")
		ok(t, errors.Is(err, wloop.ErrTimeout), err)
		eventually(t, "server sees the connection closed", func() bool { return srv.slowAborted.Load() == 1 })
	})

	t.Run("enforces the host allowlist", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{Allow: []string{"example.com"}})
		e := callErr(t, inst, "fetch_title", base+"/page")
		wantErr(t, e, wloop.CategoryHost, `not allowed: 127\.0\.0\.1`)
		eq(t, e.Code, wloophttp.CodeDenied)
		inst2 := loadHTTP(t, wloophttp.Options{AllowFunc: func(u *url.URL) bool { return u.Hostname() == "127.0.0.1" }})
		eq(t, call(t, inst2, "fetch_title", base+"/page?name=ok"), "ok")
	})

	t.Run("enforces the body size limit", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{MaxBodyBytes: 1000})
		e := callErr(t, inst, "fetch_title", base+"/big?n=5000")
		wantErr(t, e, wloop.CategoryHost, "")
		eq(t, e.Code, wloophttp.CodeTooLarge)
	})

	t.Run("reports a refused connection as CONNECT (request not sent)", func(t *testing.T) {
		ln, err := net.Listen("tcp", "127.0.0.1:0") // a port that was just bound and released
		if err != nil {
			t.Fatal(err)
		}
		addr := ln.Addr().String()
		ln.Close()
		inst := loadHTTP(t, wloophttp.Options{})
		e := callErr(t, inst, "fetch_title", "http://"+addr+"/")
		wantErr(t, e, wloop.CategoryHost, "")
		eq(t, e.Code, wloophttp.CodeConnect)
	})

	t.Run("reports a connection dropped after the request as NETWORK", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		e := callErr(t, inst, "fetch_title", base+"/drop")
		wantErr(t, e, wloop.CategoryHost, "")
		eq(t, e.Code, wloophttp.CodeNetwork)
	})

	request := func(t *testing.T, inst *wloop.Instance, method, u string, headers [][2]string, body any, manual bool) any {
		t.Helper()
		if headers == nil {
			headers = [][2]string{}
		}
		return call(t, inst, "request", method, u, headers, body, manual)
	}
	to := func(status int, target string) string {
		return fmt.Sprintf("%s/redirect?status=%d&to=%s", base, status, url.QueryEscape(target))
	}

	t.Run("redirects: follows, keeping credentials on the same origin", func(t *testing.T) {
		r := request(t, loadHTTP(t, wloophttp.Options{}), "GET", to(302, "/inspect"), [][2]string{{"authorization", "a"}}, nil, false)
		eq(t, r, []any{uint32(200), "", "GET auth=a cookie=- type=- body="})
	})

	t.Run("redirects: 303 turns a POST into a body-less GET", func(t *testing.T) {
		r := request(t, loadHTTP(t, wloophttp.Options{}), "POST", to(303, "/inspect"), [][2]string{{"content-type", "text/plain"}}, "hi", false)
		eq(t, r, []any{uint32(200), "", "GET auth=- cookie=- type=- body="})
	})

	t.Run("redirects: 307 keeps the method and body", func(t *testing.T) {
		r := request(t, loadHTTP(t, wloophttp.Options{}), "POST", to(307, "/inspect"), [][2]string{{"content-type", "text/plain"}}, "hi", false)
		eq(t, r, []any{uint32(200), "", "POST auth=- cookie=- type=text/plain body=hi"})
	})

	t.Run("redirects: drops credentials when the origin changes", func(t *testing.T) {
		hs := [][2]string{{"authorization", "a"}, {"cookie", "c=1"}}
		r := request(t, loadHTTP(t, wloophttp.Options{}), "GET", to(302, otherOrigin+"/inspect"), hs, nil, false)
		eq(t, r, []any{uint32(200), "", "GET auth=- cookie=- type=- body="})
	})

	t.Run("redirects: manual mode returns the 3xx response as is", func(t *testing.T) {
		r := request(t, loadHTTP(t, wloophttp.Options{}), "GET", to(302, "/inspect"), nil, nil, true)
		eq(t, r, []any{uint32(302), "/inspect", "redirecting"})
	})

	t.Run("redirects: every target is checked against the allowlist", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{Allow: []string{"127.0.0.1"}})
		e := callErr(t, inst, "request", "GET", to(302, otherOrigin+"/inspect"), [][2]string{}, nil, false)
		wantErr(t, e, wloop.CategoryHost, "not allowed: localhost")
		eq(t, e.Code, wloophttp.CodeDenied)
	})

	t.Run("redirects: stops after 20", func(t *testing.T) {
		e := callErr(t, loadHTTP(t, wloophttp.Options{}), "request", "GET", base+"/loop", [][2]string{}, nil, false)
		wantErr(t, e, wloop.CategoryHost, "")
		eq(t, e.Code, wloophttp.CodeTooManyRedirects)
	})

	t.Run("large responses flow into guest memory", func(t *testing.T) {
		inst := loadHTTP(t, wloophttp.Options{})
		e := callErr(t, inst, "fetch_title", base+"/big?n=3000000")
		wantErr(t, e, wloop.CategoryGuest, "no <title>")
		eq(t, e.Code, uint32(404))
		g, h := inst.Pending()
		eq(t, [2]int{g, h}, [2]int{0, 0})
	})
}
