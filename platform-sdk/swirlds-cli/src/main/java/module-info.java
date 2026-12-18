// SPDX-License-Identifier: Apache-2.0
import org.hiero.consensus.pcli.BuiltInCommandProvider;
import org.hiero.consensus.pcli.PcliCommandProvider;

module org.hiero.consensus.pcli {
    exports org.hiero.consensus.pcli.graph;
    exports org.hiero.consensus.pcli.utility;
    exports org.hiero.consensus.pcli;

    opens org.hiero.consensus.pcli to
            org.hiero.picocli;
    opens org.hiero.consensus.pcli.graph to
            org.hiero.picocli;
    opens org.hiero.consensus.pcli.recovery to
            org.hiero.picocli;
    opens org.hiero.consensus.pcli.utility to
            org.hiero.picocli;

    requires com.hedera.node.hapi;
    requires com.hedera.pbj.runtime;
    requires com.swirlds.base;
    requires com.swirlds.common;
    requires com.swirlds.config.api;
    requires com.swirlds.config.extensions;
    requires com.swirlds.logging;
    requires com.swirlds.metrics.api;
    requires com.swirlds.platform.core;
    requires com.swirlds.state.api;
    requires com.swirlds.state.impl;
    requires com.swirlds.virtualmap;
    requires org.hiero.base.concurrent;
    requires org.hiero.base.crypto;
    requires org.hiero.base.utility;
    requires org.hiero.consensus.adapter.common;
    requires org.hiero.consensus.adapter;
    requires org.hiero.consensus.event.creator;
    requires org.hiero.consensus.event.intake;
    requires org.hiero.consensus.event.stream;
    requires org.hiero.consensus.fakes;
    requires org.hiero.consensus.gossip;
    requires org.hiero.consensus.hashgraph.impl;
    requires org.hiero.consensus.hashgraph;
    requires org.hiero.consensus.iss.detection;
    requires org.hiero.consensus.main.model;
    requires org.hiero.consensus.main;
    requires org.hiero.consensus.model;
    requires org.hiero.consensus.pces.impl;
    requires org.hiero.consensus.pces;
    requires org.hiero.consensus.platformstate;
    requires org.hiero.consensus.roster;
    requires org.hiero.consensus.state;
    requires org.hiero.consensus.status.monitor;
    requires org.hiero.consensus.transaction.handling;
    requires org.hiero.consensus.utility;
    requires org.hiero.consensus.wiring.framework;
    requires org.hiero.picocli;
    requires org.apache.logging.log4j;
    requires static com.github.spotbugs.annotations;

    uses PcliCommandProvider;

    provides PcliCommandProvider with
            BuiltInCommandProvider;
}
