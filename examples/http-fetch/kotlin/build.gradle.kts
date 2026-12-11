// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

plugins {
    kotlin("jvm") version "2.5.0"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("kr.jclab:wloop-host-wasmtime:0.1.0-SNAPSHOT") // the engine; brings kr.jclab:wloop-host
    implementation("kr.jclab:wloop-host-http:0.1.0-SNAPSHOT")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("MainKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootDir
    jvmArgs("-Dstdout.encoding=UTF-8")
}
