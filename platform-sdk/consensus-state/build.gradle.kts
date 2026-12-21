// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
    id("org.hiero.gradle.feature.test-fixtures")
}

description = "Consensus State"

mainModuleInfo { annotationProcessor("com.swirlds.config.processor") }

testModuleInfo {
    requires("com.swirlds.config.extensions.test.fixtures")
    requires("com.swirlds.merkledb.test.fixtures")
    requires("com.swirlds.state.impl.test.fixtures")
    requires("org.hiero.base.crypto.test.fixtures")
    requires("org.hiero.base.utility.test.fixtures")
    requires("org.hiero.consensus.fakes")
    requires("org.hiero.consensus.main.model.test.fixtures")
    requires("org.hiero.consensus.roster.test.fixtures")
    requires("org.hiero.consensus.state.test.fixtures")
    requires("org.hiero.consensus.utility.test.fixtures")
    requires("org.apache.logging.log4j.core")
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requires("org.junit.jupiter.params")
    requires("org.mockito")
}

// The exported API of this module references ScopedSystemTransaction
// (from org.hiero.consensus.adapter.common) only as a generic type argument, e.g.
// InputWire<Queue<ScopedSystemTransaction<...>>>. javac (-Xlint:exports) therefore requires
// 'requires transitive org.hiero.consensus.adapter.common', but the dependency analysis only
// inspects
// erased signatures and reports the 'transitive' as incorrect. Remove once the adapter type no
// longer appears only in generic signatures of the exported API.
dependencyAnalysis {
    issues { onIncorrectConfiguration { exclude(":consensus-adapter-common") } }
}
