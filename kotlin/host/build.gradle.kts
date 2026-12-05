// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

import org.gradle.plugins.signing.SigningExtension

// wloop-host: the core host runtime.
plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish")
}

group = "kr.jclab"
// Release builds pass -PreleaseVersion=<tag without "v"> (see .github/workflows/release.yml).
version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")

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

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    // Only sign when a key is provided, so publishToMavenLocal works without one. Signs with the local gpg:
    // CI imports the key and passes -Psigning.gnupg.keyName/passphrase (see .github/workflows/release.yml).
    if (providers.gradleProperty("signing.gnupg.keyName").isPresent) {
        signAllPublications()
        project.extensions.configure<SigningExtension> { useGpgCmd() }
    }

    coordinates("kr.jclab", "wloop-host", version.toString())

    pom {
        name.set("wloop-host")
        description.set("wloop host runtime for Kotlin/JVM (Chicory): async Task execution and pooled memory for Rust wasm guests")
        inceptionYear.set("2026")
        url.set("https://github.com/jc-lab/wloop")
        licenses {
            license {
                name.set("Apache-2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("jc-lab")
                name.set("Joseph Lee")
                url.set("https://github.com/jc-lab")
            }
        }
        scm {
            url.set("https://github.com/jc-lab/wloop")
            connection.set("scm:git:https://github.com/jc-lab/wloop.git")
            developerConnection.set("scm:git:ssh://git@github.com/jc-lab/wloop.git")
        }
    }
}
