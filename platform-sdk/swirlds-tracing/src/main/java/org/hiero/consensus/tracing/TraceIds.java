// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

/**
 * Allocation-free, hash-based ID derivation for trace records. Every method here operates on
 * primitives only, deliberately — this module must stay agnostic of any application-specific
 * (e.g. Hedera protobuf) types.
 */
public final class TraceIds {

    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private TraceIds() {}

    /**
     * A transaction trace ID derived from the fields of its {@code TransactionID}, excluding the
     * nonce (unused by Entente). Two transactions with the same payer account and valid-start time
     * are legitimately the same real-world transaction (including duplicates resubmitted to the same
     * or another node) and are expected to collide onto the same ID.
     */
    public static long transactionTraceId(
            final long payerAccountNum, final long validStartSeconds, final int validStartNanos) {
        long h = FNV_OFFSET_BASIS;
        h = (h ^ payerAccountNum) * FNV_PRIME;
        h = (h ^ validStartSeconds) * FNV_PRIME;
        h = (h ^ validStartNanos) * FNV_PRIME;
        return h;
    }

    /**
     * An event trace ID derived from its creator node ID, birth round, and creation time — all
     * deterministic, pre-hash fields already present on the event at construction, unlike its
     * non-deterministic, node-local {@code nGen} (which cannot be used: two different nodes
     * observing the same event can compute different {@code nGen} values for it, breaking the
     * cross-node-comparable ID property this whole scheme depends on).
     *
     * <p>Creator + birth round alone are NOT sufficient: birth round only advances once per
     * consensus round, so a node that creates more than one event within a single birth round
     * (routine at any real TPS) would otherwise produce the exact same ID for those distinct
     * events — a guaranteed, not merely probable, collision. Folding in the event's creation time
     * (also fixed at construction and identical in every node's view of the same event, since it
     * is part of the signed/gossiped content) disambiguates same-creator-same-round events the
     * same way {@link #transactionTraceId} already disambiguates transactions: by hashing enough
     * of the event's own identifying fields that two distinct events collide only as rarely as any
     * 64-bit hash collides, not structurally.
     */
    public static long eventTraceId(
            final long creatorNodeId,
            final long birthRound,
            final long timeCreatedEpochSecond,
            final int timeCreatedNano) {
        long h = FNV_OFFSET_BASIS;
        h = (h ^ creatorNodeId) * FNV_PRIME;
        h = (h ^ birthRound) * FNV_PRIME;
        h = (h ^ timeCreatedEpochSecond) * FNV_PRIME;
        h = (h ^ timeCreatedNano) * FNV_PRIME;
        return h;
    }
}
