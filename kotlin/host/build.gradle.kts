// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host: the runtime-neutral core (API, TV codec, async loop). A wasm engine comes from wloop-host-wasmtime or
// wloop-host-chicory.
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

description = "wloop host runtime for Kotlin/JVM: async Task execution and pooled memory for Rust wasm guests (add wloop-host-wasmtime or wloop-host-chicory for the engine)"

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
    // The tests run once per engine (see below), picked with the `wloop.runtime` system property.
    testImplementation(project(":wloop-host-chicory"))
    testImplementation(project(":wloop-host-wasmtime"))
}

tasks.test {
    systemProperty("wloop.runtime", "chicory")
}

val testWasmtime = tasks.register<Test>("testWasmtime") {
    description = "Runs the tests on wloop-host-wasmtime."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    systemProperty("wloop.runtime", "wasmtime")
}

// `test` covers both engines.
tasks.test { dependsOn(testWasmtime) }
