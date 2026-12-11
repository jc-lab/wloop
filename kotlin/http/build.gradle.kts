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
