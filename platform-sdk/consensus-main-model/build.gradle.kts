// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
}

description =
    "Consensus Main Model - the model objects needed to interact with the consensus main module."

mainModuleInfo { annotationProcessor("com.swirlds.config.processor") }
