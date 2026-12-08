// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.hashgraph.config;

import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;

/**
 * Configuration for the consensus algorithm
 *
 * @param roundsExpired    Events this many rounds old are expired, and can be deleted from memory
 * @param coinFreq         a coin round happens every coinFreq rounds during an election (every other one is all true)
 */
@ConfigData("consensus")
public record ConsensusConfig(
        @ConfigProperty(defaultValue = "1000") int roundsExpired,
        @ConfigProperty(defaultValue = "12") int coinFreq) {}
