// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloophttp_test

import (
	"context"
	"os"
	"path/filepath"
	"testing"

	wloop "github.com/jc-lab/wloop/go/host"
	"github.com/jc-lab/wloop/go/host/wloophttp"
)

// One wasm32-wasip1 guest that uses WASI (QuickJS on wasi-libc), wloop_std and wloop_http together (spec Appendix E).
// Build first: see README.md ("Guests with C code").
func TestWASIGuestFetchesAndEvaluates(t *testing.T) {
	srv := newHTTPServer(t)
	wasm, err := os.ReadFile(filepath.Join("..", "..", "..", "target", "wasm32-wasip1", "release", "wloop_conformance_js.wasm"))
	if err != nil {
		t.Fatalf("%v (build rust/conformance-js first, see README.md)", err)
	}
	inst, err := wloop.New(context.Background(), wasm, wloop.Config{
		Imports: wloop.StdImports().Merge(wloophttp.Imports(wloophttp.Options{})),
		WASI:    &wloop.WASIConfig{},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = inst.Close(context.Background()) })

	script := `body.match(/<title>\s*(.*?)\s*<\/title>/)[1] + ":" + wloop.randomBytes(4).length + ":" + (Date.now() > 0)`
	eq(t, call(t, inst, "js_eval_fetch", srv.URL+"/page?name=Hello", script), `"Hello:4:true"`)
	wantErr(t, callErr(t, inst, "js_eval_fetch", srv.URL+"/missing", "body"), wloop.CategoryGuest, "HTTP 404")
}
