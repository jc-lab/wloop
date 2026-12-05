// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host: the core host runtime.
plugins {
    kotlin("jvm")
    `java-library`
}

group = "kr.jclab.wloop"
version = "0.1.0"

repositories {
    mavenCentral()
}

val chicory = "1.7.5"

dependencies {
    api("com.dylibso.chicory:runtime:$chicory")
    api("com.dylibso.chicory:wasm:$chicory")
    implementation("com.dylibso.chicory:compiler:$chicory")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
