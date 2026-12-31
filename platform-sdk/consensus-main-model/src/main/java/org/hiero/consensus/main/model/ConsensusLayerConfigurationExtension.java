// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.model;

import com.swirlds.config.api.ConfigurationExtension;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Set;

/**
 * Registers configuration types for the consensus main module.
 */
public class ConsensusLayerConfigurationExtension implements ConfigurationExtension {

    /**
     * {@inheritDoc}
     */
    @NonNull
    public Set<Class<? extends Record>> getConfigDataTypes() {
        return Set.of(ConsensusLayerConfig.class);
    }
}
