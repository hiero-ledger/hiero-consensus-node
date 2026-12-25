// SPDX-License-Identifier: Apache-2.0
plugins { id("org.hiero.gradle.module.library") }

description =
    "In-repository copy of the picocli command line parser (relocated to org.hiero.picocli)"

// The picocli sources are third-party code (Apache-2.0, copyright Remko Popma) and are kept as
// close
// to upstream as possible. Do not reformat them and do not replace their license headers.
spotless {
    java {
        targetExclude(
            "build/generated/sources/**/*.java",
            "build/generated/source/**/*.java",
            "src/main/java/org/hiero/picocli/**",
            "src/test/java/org/hiero/picocli/**",
        )
    }
}

// Upstream picocli uses package-private classes as annotation defaults (e.g. NoVersionProvider),
// which javac reports as 'exports' lint warnings, and has some redundant casts ('cast').
tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-Xlint:-exports,-cast") }

// Upstream Javadoc does not pass the strict doclint checks of this repository. Keep generating the
// Javadoc, but without doclint and without turning warnings into errors (overrides the
// 'Xdoclint:all,-missing' + '-Xwerror' option set by 'org.hiero.gradle.feature.java-doc').
tasks.javadoc {
    options {
        this as StandardJavadocDocletOptions
        addStringOption("Xdoclint:all,-missing", "-quiet")
        addBooleanOption("Xdoclint:none", true)
    }
}

testModuleInfo { requires("org.junit.jupiter.api") }
