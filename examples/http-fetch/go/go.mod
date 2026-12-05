module github.com/jc-lab/wloop/examples/http-fetch/go

go 1.25.0

require github.com/jc-lab/wloop/go/host v0.0.0

require (
	github.com/tetratelabs/wazero v1.12.0 // indirect
	golang.org/x/sys v0.44.0 // indirect
)

replace github.com/jc-lab/wloop/go/host => ../../../go/host
