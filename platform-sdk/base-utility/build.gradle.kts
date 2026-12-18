// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
    id("org.hiero.gradle.feature.test-fixtures")
}

description = "Base Utility"

testModuleInfo {
    requires("com.swirlds.base.test.fixtures")
    requires("org.hiero.base.concurrent")
    requires("org.hiero.base.crypto")
    requires("org.hiero.base.utility.test.fixtures")
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requires("org.junit.jupiter.params")
    requires("org.mockito.junit.jupiter")
}

// The exported API of this module references ScopedSystemTransaction
// (from org.hiero.consensus.adapter.common) only as a generic type argument, e.g.
// InputWire<Queue<ScopedSystemTransaction<...>>>. javac (-Xlint:exports) therefore requires
// 'requires transitive org.hiero.consensus.adapter.common', but the dependency analysis only
// inspects
// erased signatures and reports the 'transitive' as incorrect. Remove once the adapter type no
// longer appears only in generic signatures of the exported API.
dependencyAnalysis {
    issues { onIncorrectConfiguration { exclude(":base-utility") } }
}
