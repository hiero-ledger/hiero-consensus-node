// SPDX-License-Identifier: Apache-2.0
module com.swirlds.config.processor {
    requires transitive org.antlr.antlr4.runtime;
    requires com.swirlds.config.api;
    requires java.compiler;
    requires static transitive com.github.spotbugs.annotations;

    provides javax.annotation.processing.Processor with
            com.swirlds.config.processor.ConfigDataAnnotationProcessor;
}
