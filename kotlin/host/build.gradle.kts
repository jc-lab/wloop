// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host: the core host runtime.
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

description = "wloop host runtime for Kotlin/JVM (Chicory): async Task execution and pooled memory for Rust wasm guests"

val chicory = "1.7.5"

dependencies {
    api("com.dylibso.chicory:runtime:$chicory")
    api("com.dylibso.chicory:wasm:$chicory")
    implementation("com.dylibso.chicory:compiler:$chicory")
    // WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E)
    api("com.dylibso.chicory:wasi:$chicory")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
}
