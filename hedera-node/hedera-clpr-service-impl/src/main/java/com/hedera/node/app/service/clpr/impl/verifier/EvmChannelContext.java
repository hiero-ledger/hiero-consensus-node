// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;

/**
 * Reads the channel a bundle is verified for from the local Channel record's {@code channelContext}.
 *
 * <p>A state proof only shows that some storage slots of the peer's CLPR service contract hold some values. On its
 * own it does not say which channel those slots belong to, so a valid proof for channel A could be replayed as a
 * bundle for channel B whenever the counters and running hashes happen to match. A verifier closes that gap by
 * deriving every storage key it accepts from the channel ID this class returns, as {@code ClprContractStorage} does.
 */
public final class EvmChannelContext {
    /** Length of the channel ID that opens a {@code channelContext}. */
    private static final int CHANNEL_ID_LENGTH = 32;

    /** Length of the peer service address that closes a {@code channelContext}. */
    private static final int SERVICE_ADDRESS_LENGTH = 20;

    /** Length of {@code channelId32 || serviceAddress20}. */
    private static final int CHANNEL_CONTEXT_LENGTH = CHANNEL_ID_LENGTH + SERVICE_ADDRESS_LENGTH;

    private EvmChannelContext() {}

    /**
     * Splits a {@code channelContext} into its channel ID and checks that its service address is the one pinned in
     * the trusted anchor. This stops a caller from pairing a trusted anchor for one service contract with a context
     * that names another.
     *
     * @param context the local Channel record's {@code channelId32 || serviceAddress20}
     * @param trustedServiceAddress the 20-byte service address from the verified trust anchor
     * @return a copy of the 32-byte channel ID
     * @throws ProofException if {@code context} is not 52 bytes, or its service address differs from
     *     {@code trustedServiceAddress}
     */
    @NonNull
    public static byte[] channelId(@NonNull final byte[] context, @NonNull final byte[] trustedServiceAddress) {
        if (context.length != CHANNEL_CONTEXT_LENGTH) {
            throw fail("channelContext must contain a 32-byte channel ID and 20-byte service address");
        }
        if (trustedServiceAddress.length != SERVICE_ADDRESS_LENGTH
                || !Arrays.equals(
                        context,
                        CHANNEL_ID_LENGTH,
                        CHANNEL_CONTEXT_LENGTH,
                        trustedServiceAddress,
                        0,
                        SERVICE_ADDRESS_LENGTH)) {
            throw fail("channelContext service address does not match the trusted service");
        }
        return Arrays.copyOf(context, CHANNEL_ID_LENGTH);
    }

    private static ProofException fail(final String message) {
        return new ProofException("EvmChannelContext", message);
    }
}
