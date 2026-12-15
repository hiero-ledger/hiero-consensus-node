// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.data;

import com.hedera.node.config.NetworkProperty;
import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;

/**
 * Consensus handling limits.
 *
 * @param messageMaxBytesAllowed the maximum size of a consensus message
 * @param handleMaxPrecedingRecords the maximum number of records that can precede a transaction
 * @param handleMaxFollowingRecords the maximum number of records that can follow a transaction
 * @param handleMaxClprSubmitBundleFollowingRecords the maximum number of records that can follow a
 *     {@code ClprSubmitBundle}, which dispatches an application callback for each message in its bundle. Each
 *     transaction has the smaller of {@code scheduling.consTimeSeparationNanos} and the platform's 1000 nanos between
 *     transactions, and its following records must end before the time the next transaction reserves for system
 *     transactions and preceding records. So a bundle gets at most that time less
 *     {@code scheduling.reservedSystemTxnNanos + handleMaxPrecedingRecords + 2} (895 with the defaults) following
 *     records, and at least {@code handleMaxFollowingRecords}, whatever this is set to
 */
@ConfigData("consensus")
public record ConsensusConfig(
        @ConfigProperty(value = "message.maxBytesAllowed", defaultValue = "1024") @NetworkProperty
        int messageMaxBytesAllowed,

        @ConfigProperty(value = "handle.maxPrecedingRecords", defaultValue = "3") @NetworkProperty
        int handleMaxPrecedingRecords,

        @ConfigProperty(value = "handle.maxFollowingRecords", defaultValue = "50") @NetworkProperty
        int handleMaxFollowingRecords,

        @ConfigProperty(value = "handle.maxClprSubmitBundleFollowingRecords", defaultValue = "890") @NetworkProperty
        int handleMaxClprSubmitBundleFollowingRecords) {}
