# wloop Go host

A Go package that runs wloop guests on [wazero](https://wazero.io) (pure Go, no cgo). The normative spec is [`spec/ABI.md`](../../spec/ABI.md).

```go
import (
	wloop "github.com/jc-lab/wloop/go/host"
	"github.com/jc-lab/wloop/go/host/wloophttp" // optional: the wloop_http module
)

inst, err := wloop.New(ctx, wasmBytes, wloop.Config{
	MaxPages: 1024, // up to 64 MiB
	Imports: wloop.Imports{"app": {
		"greet": wloop.Func(func(name string) string { return "hello, " + name }),
		"slow": wloop.AsyncFunc(func(ctx context.Context, ms uint32) (uint32, error) {
			select {
			case <-time.After(time.Duration(ms) * time.Millisecond):
				return ms, nil
			case <-ctx.Done(): // cancelled when the Guest cancels or times out
				return 0, ctx.Err()
			}
		}),
	}}.Merge(wloophttp.Imports(wloophttp.Options{Allow: []string{"*.example.com"}})),
})
defer inst.Close(ctx)

v, err := inst.Call(ctx, "add", 1, 2)                   // any: int32(3)
s, err := wloop.CallAs[string](ctx, inst, "greet_via_host", "go")
```

## How it works

- Each instance has one **loop goroutine** that runs all Guest code (spec chapter 9). `Call` may be invoked from any goroutine; when several goroutines call concurrently, the async exports make progress together inside the Guest.
- The loop wakes only when an event arrives (a call, a Host operation completing, a cancellation). When the Guest returns `YIELD`, pending events are handled first and then it polls again. There is no busy loop.
- When the `Call` ctx ends, the Guest task is cancelled via `wloop_cancel` and a `CANCELLED` error (`TIMEOUT` if the deadline passed) is returned. The ctx of any Host operation that task was waiting on is cancelled too.
- Host functions wrapped with `Func` run directly on the loop goroutine. Long-running work should use `AsyncFunc` (or return `Async`): it runs on a new goroutine and the Guest waits on it via PROMISE_H.
- If the Guest traps (panics), the instance becomes poisoned: all pending calls end with `TRAP` and Host operations are cancelled.
- A single `Module` from `Compile` can create many instances. Instances share neither memory nor loop.

`wloop.StdImports()` adds the optional `wloop_std` module (secure random bytes and wall-clock time for guests that use the Rust crate `wloop-std`; spec Appendix D): `myImports.Merge(wloop.StdImports())`.

Guests with C code (spec Appendix E):

- A `wasm32-wasip1` guest needs `Config.WASI`; without it, loading fails with `NOT_FOUND`. The Host then gives each instance wazero's `wasi_snapshot_preview1` with the `Args`, `Env` and `Stdin` you set (default: none), stdout/stderr to your writers or as lines to `Config.Log` (info/warn), and no files. `Configure` adjusts the wazero `ModuleConfig` for anything else, such as mounting a directory. `proc_exit` ends the instance as a `TRAP`. The Host calls the guest's `_initialize` before anything else.

  ```go
  wloop.Config{
      Imports: wloop.StdImports(),
      WASI: &wloop.WASIConfig{ // &wloop.WASIConfig{} for the defaults
          Args: []string{"app"},
          Env:  map[string]string{"LANG": "C"},
          Configure: func(c wazero.ModuleConfig) wazero.ModuleConfig {
              return c.WithFSConfig(wazero.NewFSConfig().WithReadOnlyDirMount("./data", "/data"))
          },
      },
  }
  ```
- `Config.RawImports` passes functions to wazero as they are (`HostFunctionBuilder.WithFunc`), outside the TV ABI. A module named there replaces any TV import of that name; supplying `wasi_snapshot_preview1` implements WASI yourself (leave `WASI` nil then):

  ```go
  wloop.Config{
      Imports:    wloop.StdImports(),
      RawImports: map[string]map[string]any{
          "env": {"__rquickjs_host_now_us": func() float64 { return float64(time.Now().UnixMicro()) }},
      },
  }
  ```

## Value conversion

| TV | Go (decoded) | Go → TV (encoding) |
|---|---|---|
| UNIT | `nil` | `nil`, nil pointer |
| BOOL | `bool` | `bool` |
| I32 / U32 | `int32` / `uint32` | `int8/16/32` / `uint8/16/32` |
| I64 / U64 | `int64` / `uint64` | `int`, `int64` / `uint`, `uint64` |
| F32 / F64 | `float32` / `float64` | same |
| CHAR | `wloop.Char` | `wloop.Char` (`rune` is int32, so it becomes I32) |
| STRING / BYTES | `string` / `[]byte` | same, plus `[N]byte` |
| LIST | `[]any` | any slice/array |
| STRUCT | `wloop.Struct{Codec, Data}` | `wloop.Struct`; maps and structs become JSON STRUCT |
| ERROR | `*wloop.Error` (Call returns it as an error) | `error` |

`wloop.As[T]` / `CallAs[T]` / `Func` / `AsyncFunc` convert `[]any` into the desired type, such as `[]string`, `[2]string` or structs (JSON), following the spec 2.7 numeric conversion rules. Pointer types are Options (`UNIT` → `nil`).

Errors can be compared by category, e.g. `errors.Is(err, wloop.ErrTimeout)`.

## Tests

Uses the same conformance guest as the Node host.

```bash
cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest
```

```bash
go test -race ./...
```

```bash
go test -run '^$' -bench . ./...
```

Benchmarks (4 vCPU container): `Call("add")` 1.6 µs, 16-byte string round trip 1.9 µs, 100 KB round trip 42 µs, non-waiting async import round trip 9 µs.
Most of the `Call` cost comes from handing off to the loop goroutine. Reducing it is addressed in phase 4.
