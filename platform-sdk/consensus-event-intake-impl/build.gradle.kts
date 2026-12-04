// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
    id("org.hiero.gradle.feature.benchmark")
    id("org.hiero.gradle.feature.benchmark-tracking")
}

description = "Default Consensus Event Intake Implementation"

testModuleInfo {
    requires("com.hedera.node.hapi")
    requires("com.swirlds.base.test.fixtures")
    requires("org.hiero.base.crypto.test.fixtures")
    requires("org.hiero.base.utility.test.fixtures")
    requires("org.hiero.consensus.fakes")
    requires("org.hiero.consensus.model.test.fixtures")
    requires("org.hiero.consensus.utility.test.fixtures")
    requires("org.junit.jupiter.api")
    requires("org.mockito")
}

jmhModuleInfo {
    requires("com.swirlds.config.extensions.test.fixtures")
    requires("com.swirlds.platform.core")
    requires("org.hiero.base.concurrent")
    requires("org.hiero.base.utility")
    requires("org.hiero.consensus.benchmark.tools")
    requires("org.hiero.consensus.event.intake.impl")
    requires("org.hiero.consensus.hashgraph")
    requires("org.hiero.consensus.metrics")
    requires("org.hiero.consensus.model.test.fixtures")
    requires("org.hiero.consensus.pces")
    requires("org.hiero.consensus.status.monitor")
    requires("org.hiero.consensus.utility")
    requires("org.hiero.consensus.utility.test.fixtures")
    requires("org.hiero.otter.fixtures")
    requires("jmh.core")

    runtimeOnly("org.hiero.consensus.hashgraph.impl")
    runtimeOnly("org.hiero.consensus.pces.impl")
}

jmh {
    // the benchmarks that are tracked; -PjmhTests=<pattern> runs others instead
    includes.convention(
        listOf(
            "EventSignatureValidatorBenchmark",
            "IntakePipelineBenchmark",
            "NodePipelineBenchmark",
        ),
    )
}

benchmarkTracking {
    // the Falcon recording of the pipeline benchmarks does not fit into the default heap
    smokeJvmArgs = "-Xms4g -Xmx4g"
}
