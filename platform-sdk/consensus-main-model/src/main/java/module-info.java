// SPDX-License-Identifier: Apache-2.0
import com.swirlds.config.api.ConfigurationExtension;
import org.hiero.consensus.main.model.ConsensusLayerConfigurationExtension;

module org.hiero.consensus.main.model {
    exports org.hiero.consensus.main.model.legacy;
    exports org.hiero.consensus.main.model;

    requires transitive com.hedera.node.hapi;
    requires transitive com.hedera.pbj.runtime;
    requires transitive com.swirlds.config.api;
    requires transitive org.hiero.base.crypto;
    requires static transitive com.github.spotbugs.annotations;

    provides ConfigurationExtension with
            ConsensusLayerConfigurationExtension;
}
