// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.plugins.signing.SigningExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

// Placeholder root project: no sources or artifacts of its own. It pins the plugin versions and holds the
// settings shared by the subprojects: host/ = wloop-host (the engine-neutral core), wasmtime/ = wloop-host-wasmtime
// and chicory/ = wloop-host-chicory (the engines), http/ = wloop-host-http (the wloop_http Host module).
plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

subprojects {
    group = "kr.jclab"
    // Release builds pass -PreleaseVersion=<tag without "v"> (see .github/workflows/release.yml).
    version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")

    repositories {
        mavenCentral()
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> { jvmToolchain(21) }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = true)
            // Only sign when a key is provided, so publishToMavenLocal works without one. Signs with the local gpg:
            // CI imports the key and passes -Psigning.gnupg.keyName/passphrase (see .github/workflows/release.yml).
            if (providers.gradleProperty("signing.gnupg.keyName").isPresent) {
                signAllPublications()
                project.extensions.configure<SigningExtension> { useGpgCmd() }
            }

            coordinates(group.toString(), project.name, version.toString())

            pom {
                name.set(project.name)
                description.set(provider { project.description })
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
    }
}
