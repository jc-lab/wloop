// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop example: fetches the <title> of multiple pages concurrently inside wasm (Rust) (Go host).
//
//	cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest
//	go run ./examples/http-fetch/go https://example.com https://www.rust-lang.org
package main

import (
	"context"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"runtime"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
	"github.com/jc-lab/wloop/go/host/wloophttp"
)

func main() {
	_, here, _, _ := runtime.Caller(0)
	wasm, err := os.ReadFile(filepath.Join(filepath.Dir(here), "../../../target/wasm32-unknown-unknown/release/http_fetch_guest.wasm"))
	if err != nil {
		log.Fatal(err)
	}
	ctx := context.Background()
	inst, err := wloop.New(ctx, wasm, wloop.Config{
		Imports: wloophttp.Imports(wloophttp.Options{DefaultTimeout: 10 * time.Second}),
		Log: func(level wloop.LogLevel, msg string) {
			if level >= 2 {
				log.Printf("[guest] %s", msg)
			}
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	defer inst.Close(ctx)

	urls := os.Args[1:]
	if len(urls) == 0 {
		urls = []string{"https://example.com", "https://www.rust-lang.org", "https://go.dev"}
	}

	t0 := time.Now()
	results, err := wloop.CallAs[[]any](ctx, inst, "fetch_titles", urls)
	if err != nil {
		log.Fatal(err)
	}
	elapsed := time.Since(t0)

	for i, r := range results {
		if e, ok := r.(*wloop.Error); ok {
			fmt.Printf("✗ %s  →  %s: %s\n", urls[i], e.Category, e)
		} else {
			fmt.Printf("✓ %s  →  %s\n", urls[i], r)
		}
	}
	fmt.Printf("\n%d pages fetched concurrently from inside wasm in %d ms\n", len(urls), elapsed.Milliseconds())
	s := inst.Stats()
	fmt.Printf("guest memory: %d pages committed, %d in use, %d grows\n", s.CommittedPages, s.AllocatedPages, s.GrowCount)
}
