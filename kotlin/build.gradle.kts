// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Placeholder root project: no sources or artifacts of its own; it only pins the plugin versions.
// Subprojects: host/ = wloop-host (the core runtime).
plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}
