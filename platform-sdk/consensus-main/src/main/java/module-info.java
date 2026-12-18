// SPDX-License-Identifier: Apache-2.0
module org.hiero.consensus.main {
    exports org.hiero.consensus.main;

    requires transitive com.hedera.node.hapi;
    requires transitive com.swirlds.base;
    requires transitive com.swirlds.config.api;
    requires transitive com.swirlds.metrics.api;
    requires transitive org.hiero.base.utility;
    requires transitive org.hiero.consensus.event.creator;
    requires transitive org.hiero.consensus.event.intake;
    requires transitive org.hiero.consensus.hashgraph;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.pces;
    requires transitive org.hiero.consensus.status.monitor;
    requires transitive org.hiero.consensus.wiring.framework;
    requires com.swirlds.logging;
    requires org.hiero.base.concurrent;
    requires com.github.spotbugs.annotations;
    requires org.apache.logging.log4j;

    uses org.hiero.consensus.event.creator.EventCreatorModule;
    uses org.hiero.consensus.event.intake.EventIntakeModule;
    uses org.hiero.consensus.hashgraph.HashgraphModule;
    uses org.hiero.consensus.pces.PcesModule;
}
