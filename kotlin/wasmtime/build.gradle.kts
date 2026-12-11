// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop-host-wasmtime: runs wloop-host on Wasmtime through a JNI library (native/), bundled for every platform.
//
// The jar takes native libraries from native/dist/<os>-<arch>/ (the release workflow collects all six there). A
// platform missing from it, which is this machine's in a local build, is built with cargo (native/rust-toolchain.toml
// picks the toolchain). -PwloopRequireAllNatives makes a missing platform an error (release builds).
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

description = "Wasmtime engine for wloop-host: wasm compiled to native code (JNI; Linux, macOS, Windows on x86_64 and aarch64)"

dependencies {
    api(project(":wloop-host"))
    testImplementation(kotlin("test"))
}

val platforms = listOf("linux-x86_64", "linux-aarch64", "macos-x86_64", "macos-aarch64", "windows-x86_64", "windows-aarch64")

fun libName(platform: String) = when {
    platform.startsWith("windows") -> "wloop_wasmtime_jni.dll"
    platform.startsWith("macos") -> "libwloop_wasmtime_jni.dylib"
    else -> "libwloop_wasmtime_jni.so"
}

val hostPlatform: String? = run {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    val o = when {
        os.startsWith("linux") -> "linux"
        os.startsWith("mac") -> "macos"
        os.startsWith("windows") -> "windows"
        else -> null
    }
    val a = when (arch) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> null
    }
    if (o != null && a != null) "$o-$a" else null
}

val distDir = layout.projectDirectory.dir("native/dist")
val requireAll = providers.gradleProperty("wloopRequireAllNatives").isPresent
val hostInDist = hostPlatform != null && distDir.file("$hostPlatform/${libName(hostPlatform)}").asFile.exists()

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    description = "Builds the JNI library for this platform with cargo."
    workingDir = file("native")
    commandLine("cargo", "build", "--release", "--locked")
    inputs.files(fileTree("native/src"), "native/Cargo.toml", "native/Cargo.lock", "native/rust-toolchain.toml")
    if (hostPlatform != null) outputs.file("native/target/release/${libName(hostPlatform)}")
    enabled = hostPlatform != null && !hostInDist && !requireAll
}

val nativeResources = tasks.register<Sync>("nativeResources") {
    description = "Collects the JNI libraries bundled in the jar."
    dependsOn(cargoBuild)
    into(layout.buildDirectory.dir("native-resources/kr/jclab/wloop/wasmtime/native"))
    from(distDir) { include(platforms.map { "$it/${libName(it)}" }) }
    if (hostPlatform != null && !hostInDist && !requireAll) {
        from("native/target/release/${libName(hostPlatform)}") { into(hostPlatform) }
    }
    doLast {
        val missing = platforms.filter { !destinationDir.resolve("$it/${libName(it)}").exists() }
        if (missing.isNotEmpty()) {
            val msg = "wloop-host-wasmtime: no native library for ${missing.joinToString()} (expected in native/dist/<platform>/)"
            if (requireAll) throw GradleException(msg) else logger.info(msg)
        }
    }
}

sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("native-resources"))
}

tasks.named("processResources") { dependsOn(nativeResources) }
tasks.matching { it.name == "sourcesJar" }.configureEach { dependsOn(nativeResources) }
