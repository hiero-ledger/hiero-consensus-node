// SPDX-License-Identifier: Apache-2.0
module org.hiero.consensus.main {
    exports org.hiero.consensus.main;

    requires com.swirlds.logging;
    requires org.apache.logging.log4j;
    requires org.hiero.base.concurrent;
    requires org.hiero.base.utility;
    requires org.hiero.consensus.utility;
    requires transitive com.hedera.node.hapi;
    requires transitive com.swirlds.base;
    requires transitive com.swirlds.config.api;
    requires transitive com.swirlds.metrics.api;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.wiring.framework;
    requires transitive org.hiero.consensus.status.monitor;
    requires com.github.spotbugs.annotations;
}
