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
 *     callback can create as many records as a standalone contract call, {@code 1 + handleMaxFollowingRecords} (51
 *     with the defaults). The default 890 is 17 callbacks of 51 records, matching {@code maxMessagesPerBundle: 17} in
 *     the bundled {@code clprLedgerConfiguration.json}, plus 23 left for the verifier call. A bundle handles only as
 *     many callbacks as fit in the records left after verification and leaves the rest for the next bundle, so if
 *     this and {@code maxMessagesPerBundle} drift apart, messages are delivered across more bundles rather than
 *     failed. Each transaction has the smaller of {@code scheduling.consTimeSeparationNanos} and the platform's 1000
 *     nanos between transactions, and its following records must end before the time the next transaction reserves
 *     for system transactions and preceding records, which starts the transaction offset fixed at startup
 *     ({@code scheduling.reservedSystemTxnNanos + handleMaxPrecedingRecords + 1}) before it. So a bundle gets at
 *     most that time less the offset and 1 (895 with the defaults) following records, and at least
 *     {@code handleMaxFollowingRecords}, whatever this is set to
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
