// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host-chicory: runs wloop-host on Chicory (pure JVM, no native code).
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

description = "Chicory engine for wloop-host: pure JVM, no native dependencies"

val chicory = "1.7.5"

dependencies {
    api(project(":wloop-host"))
    api("com.dylibso.chicory:runtime:$chicory")
    api("com.dylibso.chicory:wasm:$chicory")
    implementation("com.dylibso.chicory:compiler:$chicory")
    // WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E)
    api("com.dylibso.chicory:wasi:$chicory")
    testImplementation(kotlin("test"))
}
