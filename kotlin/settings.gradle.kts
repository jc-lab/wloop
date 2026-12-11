// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

rootProject.name = "wloop-kotlin"

// The root project is only a placeholder; every artifact is a subproject.
include(":wloop-host")
project(":wloop-host").projectDir = file("host")
include(":wloop-host-chicory")
project(":wloop-host-chicory").projectDir = file("chicory")
include(":wloop-host-wasmtime")
project(":wloop-host-wasmtime").projectDir = file("wasmtime")
include(":wloop-host-http")
project(":wloop-host-http").projectDir = file("http")
