// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host-http: the wloop_http Host module, kept out of the core artifact.
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

description = "wloop_http Host module (async HTTP for wasm guests) for wloop-host"

dependencies {
    api(project(":wloop-host"))
    testImplementation(kotlin("test"))
}
