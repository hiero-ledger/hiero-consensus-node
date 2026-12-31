// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.model;

import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;

/**
 * Configuration for the Consensus Layer
 *
 * @param roundsNonAncient The number of consensus rounds that are defined to be non-ancient. There can be more
 *                         non-ancient rounds, but these rounds will not have reached consensus. Once consensus is
 *                         reached on a new round (i.e.,fame is decided for all its witnesses), another round will
 *                         become ancient. Events, whose generation is older than the last non-ancient round generation,
 *                         are ancient. If they don't have consensus yet, they're stale, and will never reach consensus
 *                         and never have their transactions handled.
 */
@ConfigData("consensus.layer")
public record ConsensusLayerConfig(
        @ConfigProperty(defaultValue = "26") int roundsNonAncient) {}
