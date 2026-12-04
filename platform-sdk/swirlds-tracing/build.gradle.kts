// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
}

description = "Swirlds Tracing"

tasks.test { systemProperty("entente.tracing.enabled", "true") }

testModuleInfo { requires("org.junit.jupiter.api") }
