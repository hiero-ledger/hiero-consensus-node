// SPDX-License-Identifier: Apache-2.0
import org.hiero.consensus.gossip.GossipModule;
import org.hiero.otter.fixtures.turtle.gossip.TurtleGossipModule;

module org.hiero.otter.fixtures {
    exports org.hiero.otter.fixtures.assertions;
    exports org.hiero.otter.fixtures.chaosbot;
    exports org.hiero.otter.fixtures.exceptions;
    exports org.hiero.otter.fixtures.falcon.recording;
    exports org.hiero.otter.fixtures.junit;
    exports org.hiero.otter.fixtures.logging;
    exports org.hiero.otter.fixtures.network.transactions;
    exports org.hiero.otter.fixtures.network;
    exports org.hiero.otter.fixtures.result;
    exports org.hiero.otter.fixtures.specs;
    exports org.hiero.otter.fixtures.util;
    exports org.hiero.otter.fixtures;
    exports org.hiero.otter.fixtures.app to
            com.swirlds.config.extensions,
            com.swirlds.config.impl,
            org.hiero.otter.test,
            org.hiero.consensus.otter.docker.app;
    exports org.hiero.otter.fixtures.app.services.consistency to
            com.swirlds.config.extensions,
            com.swirlds.config.impl;
    exports org.hiero.otter.fixtures.container to
            com.swirlds.config.impl,
            org.hiero.otter.fixtures.test;
    exports org.hiero.otter.fixtures.container.proto to
            org.hiero.consensus.otter.docker.app;
    exports org.hiero.otter.fixtures.container.utils to
            org.hiero.consensus.otter.docker.app;
    exports org.hiero.otter.fixtures.falcon to
            org.hiero.otter.fixtures.test;
    exports org.hiero.otter.fixtures.internal to
            com.swirlds.config.impl,
            org.hiero.consensus.otter.docker.app,
            org.hiero.otter.fixtures.test;
    exports org.hiero.otter.fixtures.internal.helpers to
            org.hiero.consensus.otter.docker.app;
    exports org.hiero.otter.fixtures.logging.internal to
            org.hiero.consensus.otter.docker.app;
    exports org.hiero.otter.fixtures.turtle to
            org.apache.logging.log4j.core,
            org.hiero.otter.fixtures.test;
    // Log4j2 instantiates the class named by the log4j.Clock system property reflectively from LoaderUtil, which
    // lives in the log4j-api module. Without this export it falls back to SystemClock and every log timestamp
    // becomes wall-clock time instead of simulated time, reporting the failure only on its status logger.
    exports org.hiero.otter.fixtures.turtle.logging to
            org.apache.logging.log4j;

    opens org.hiero.otter.fixtures.container.network to
            com.fasterxml.jackson.databind;

    requires transitive com.hedera.node.hapi;
    requires transitive com.hedera.pbj.runtime;
    requires transitive com.swirlds.base;
    requires transitive com.swirlds.config.api;
    requires transitive com.swirlds.logging;
    requires transitive com.swirlds.metrics.api;
    requires transitive com.swirlds.platform.core;
    requires transitive com.swirlds.state.api;
    requires transitive com.swirlds.state.impl;
    requires transitive org.hiero.base.crypto;
    requires transitive org.hiero.base.utility.test.fixtures;
    requires transitive org.hiero.base.utility;
    requires transitive org.hiero.consensus.adapter.common;
    requires transitive org.hiero.consensus.adapter;
    requires transitive org.hiero.consensus.benchmark.tools;
    requires transitive org.hiero.consensus.gossip.impl;
    requires transitive org.hiero.consensus.gossip;
    requires transitive org.hiero.consensus.main.model.test.fixtures;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.model;
    requires transitive org.hiero.consensus.status.monitor;
    requires transitive org.hiero.consensus.utility;
    requires transitive org.hiero.consensus.wiring.framework;
    requires transitive org.apache.logging.log4j.core;
    requires transitive org.apache.logging.log4j;
    requires transitive org.assertj.core;
    requires transitive org.junit.jupiter.api;
    requires transitive org.testcontainers;
    requires com.hedera.pbj.grpc.client.helidon;
    requires com.swirlds.base.test.fixtures;
    requires com.swirlds.config.extensions.test.fixtures;
    requires com.swirlds.config.extensions;
    requires com.swirlds.merkledb;
    requires com.swirlds.platform.core.test.fixtures;
    requires com.swirlds.virtualmap;
    requires org.hiero.base.concurrent;
    requires org.hiero.consensus.event.creator.impl;
    requires org.hiero.consensus.event.creator;
    requires org.hiero.consensus.event.intake.impl;
    requires org.hiero.consensus.event.intake;
    requires org.hiero.consensus.event.stream;
    requires org.hiero.consensus.fakes;
    requires org.hiero.consensus.hashgraph.impl.test.fixtures;
    requires org.hiero.consensus.hashgraph.impl;
    requires org.hiero.consensus.hashgraph;
    requires org.hiero.consensus.iss.detection;
    requires org.hiero.consensus.main;
    requires org.hiero.consensus.metrics;
    requires org.hiero.consensus.pces.impl;
    requires org.hiero.consensus.pces;
    requires org.hiero.consensus.platformstate;
    requires org.hiero.consensus.reconnect;
    requires org.hiero.consensus.roster;
    requires org.hiero.consensus.state;
    requires org.hiero.consensus.utility.test.fixtures;
    requires com.fasterxml.jackson.annotation;
    requires com.fasterxml.jackson.core;
    requires com.fasterxml.jackson.databind;
    requires com.fasterxml.jackson.dataformat.yaml;
    requires com.fasterxml.jackson.datatype.jsr310;
    requires com.github.dockerjava.api;
    requires io.helidon.common.tls;
    requires io.helidon.webclient.api;
    requires java.net.http;
    requires org.antlr.antlr4.runtime;
    requires org.apache.commons.lang3;
    requires org.junit.jupiter.params;
    requires org.junit.platform.commons;
    requires static com.github.spotbugs.annotations;

    provides GossipModule with
            TurtleGossipModule;
}
