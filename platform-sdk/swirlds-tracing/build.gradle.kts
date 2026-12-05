// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.publish-artifactregistry")
}

description = "Swirlds Tracing"

// The tracing mode is fixed per JVM, so the whole suite runs once per output format: BINARY in the
// regular test task, JFR in testJfr, which test depends on so that CI, which runs the test tasks,
// runs both.
tasks.test { systemProperty("hiero.tracing", "BINARY") }

val testJfr =
    tasks.register<Test>("testJfr") {
        description = "Runs the unit tests with hiero.tracing=JFR."
        group = "verification"
        // Run on the module path exactly like 'test': java-module-testing configures only the task
        // named after the source set, so take its classpath, classes and module-patching arguments.
        val test = tasks.test.get()
        testClassesDirs = test.testClassesDirs
        classpath = test.classpath
        jvmArgumentProviders.addAll(
            test.jvmArgumentProviders.filterIsInstance<
                org.gradlex.javamodule.testing.internal.provider.WhiteboxTestRuntimeArgumentProvider,
            >(),
        )
        useJUnitPlatform()
        systemProperty("hiero.tracing", "JFR")
    }

tasks.test { dependsOn(testJfr) }

testModuleInfo {
    requires("org.junit.jupiter.api")
    requires("org.junit.jupiter.params")
}
