// SPDX-License-Identifier: Apache-2.0
import com.swirlds.config.api.ConfigurationExtension;
import org.hiero.consensus.adapter.AdapterConfigurationExtension;

module org.hiero.consensus.adapter {
    exports org.hiero.consensus.adapter.scratchpad;
    exports org.hiero.consensus.adapter.system;
    exports org.hiero.consensus.adapter.transaction;
    exports org.hiero.consensus.adapter;

    requires transitive com.hedera.pbj.runtime;
    requires transitive com.swirlds.config.api;
    requires transitive com.swirlds.metrics.api;
    requires transitive org.hiero.base.utility;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.main;
    requires transitive org.hiero.consensus.model;
    requires com.swirlds.base;
    requires com.swirlds.logging;
    requires org.hiero.base.concurrent;
    requires org.hiero.consensus.metrics;
    requires org.apache.logging.log4j;
    requires static transitive com.github.spotbugs.annotations;

    provides ConfigurationExtension with
            AdapterConfigurationExtension;
}
