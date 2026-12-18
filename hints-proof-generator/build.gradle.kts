// SPDX-License-Identifier: Apache-2.0
plugins { id("org.hiero.gradle.module.application") }

description =
    "Command-line tool that generates hinTS signatures and state proofs for verifier tests"

application {
    mainModule = "org.hiero.hints.proofgen"
    mainClass = "org.hiero.hints.proofgen.Main"
    applicationName = "tss"
    applicationDefaultJvmArgs =
        listOf(
            "--enable-native-access=com.hedera.common.nativesupport,com.hedera.cryptography.hints",
        )
}

// The convention plugin turns the start scripts off. This tool is used through its `tss` script.
tasks.startScripts { enabled = true }

testModuleInfo {
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requires("org.junit.jupiter.params")
}

tasks.test {
    jvmArgs("--enable-native-access=com.hedera.common.nativesupport,com.hedera.cryptography.hints")
}
