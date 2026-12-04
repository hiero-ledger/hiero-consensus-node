// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

/**
 * A single journey checkpoint a transaction, event, or round can pass through, or a change of a
 * process-wide state machine. Ordinal ranges (not enum ordinal position — the explicit {@code code}
 * value) distinguish which kind a point belongs to: 0-31 transaction, 32-48 event, 49-59 round,
 * 60 and above system.
 *
 * <p>System points are not about an entity at all: there is no transaction, event, or round to
 * attach them to. For those, {@code selfId} carries the ordinal of the new state rather than an
 * entity trace ID, and the record is emitted only when the state CHANGES — so the stream is a
 * timeline of "which state was active when", at a few records per second rather than per entity.
 * They exist so a span like "queue wait: event creation" can be explained inside the trace itself
 * instead of by correlating against a metrics dashboard in another tool.
 */
public enum Point {
    // --- Transaction-level (0-31): fires once per real transaction instance ---
    NLG_CREATE((byte) 0),
    NLG_SEND((byte) 1),
    CN_INGEST_ARRIVAL((byte) 2),
    CN_INGEST_ACCEPTED((byte) 3),
    CN_INGEST_REJECTED_DUPLICATE((byte) 4),
    CN_ASSIGNED_TO_EVENT((byte) 5),
    CN_HANDLE_START((byte) 6),
    CN_HANDLE_REJECTED_DUPLICATE((byte) 7),
    CN_HANDLE_DISPATCHED((byte) 8),
    CN_BLOCKSTREAM_DISPATCHED((byte) 9),
    NLG_DELIVERY_RECEIVED((byte) 10),
    NLG_RECORDED_RESPONSE((byte) 11),
    // Phase boundaries inside a single transaction's handling, splitting the opaque
    // CN_HANDLE_START -> CN_HANDLE_DISPATCHED interval into dispatch setup / service-handler
    // logic / output construction / block-item write. Added because one transaction was measured
    // holding the handler for 1013 ms with nothing recorded between those two points, so a whole
    // round's tail latency had no attribution below "one of these 21 transactions was slow".
    CN_HANDLE_DISPATCH_READY((byte) 12),
    CN_HANDLE_LOGIC_DONE((byte) 13),
    CN_HANDLE_OUTPUT_BUILT((byte) 14),
    // Inside the DEX service handler, which is where a slow transaction's whole cost was measured
    // (794.932 of 794.955 ms). Each of these carries a COUNT in the otherwise-unused parentId
    // field, because a duration alone cannot separate "one slow fill" from "40,000 fills":
    //   CN_DEX_MATCH_DONE    parentId = lazy-deleted orders popped while walking the book
    //   CN_DEX_SETTLE_DONE   parentId = fills settled (2-3 balance writes each)
    //   CN_DEX_RECORDS_BUILT parentId = TradeRecord objects built for the block stream
    CN_DEX_MATCH_DONE((byte) 15),
    CN_DEX_SETTLE_DONE((byte) 16),
    CN_DEX_RECORDS_BUILT((byte) 17),
    // dispatch.stack().commitFullStack(): this transaction's writes pushed through
    // WritableKVStateBase.commit into the VirtualMap-backed states (VirtualNodeCache.putLeaf ->
    // VirtualMap.put). Distinct from VMAP_FLUSH_START/END, which is the later flush of a whole
    // map copy to disk; this is the per-transaction write into the in-memory cache.
    CN_STATE_COMMITTED((byte) 18),

    // --- Event-level (32-48): fires once per event, shared by every transaction it contains ---
    EVENT_CREATED((byte) 32),
    EVENT_HASHED((byte) 33),
    EVENT_VALIDATED((byte) 34),
    EVENT_DEDUPED((byte) 35),
    EVENT_SIG_VERIFIED((byte) 36),
    EVENT_ORPHAN_RELEASED((byte) 37),
    EVENT_PCES_WRITTEN((byte) 38),
    EVENT_GOSSIP_SENT((byte) 39),
    EVENT_GOSSIP_RECEIVED_BROADCAST((byte) 40),
    EVENT_GOSSIP_RECEIVED_SYNC((byte) 42),
    EVENT_REACHED_CONSENSUS((byte) 41),
    // Entry (dequeue) points paired with the exit points above, so each stage splits into a
    // pure scheduler queue-wait slice and a pure execution slice in post-processing.
    EVENT_VALIDATE_START((byte) 43),
    EVENT_DEDUP_START((byte) 44),
    EVENT_SIG_VERIFY_START((byte) 45),
    EVENT_ORPHAN_START((byte) 46),
    EVENT_PCES_START((byte) 47),
    EVENT_CONSENSUS_ENGINE_START((byte) 48),

    // --- Round-level (49-63): fires once per round ---
    ROUND_HANDLE_START((byte) 49),
    ROUND_HANDLE_END((byte) 50),
    // Phase boundaries inside transaction-handler round handling, so the round splits into
    // setup / transaction-handling / running-hash-update / signed-state-creation spans (the
    // last two are the end-of-round state teardown suspected of the tail-latency stalls).
    ROUND_TXN_HANDLING_START((byte) 51),
    ROUND_TXN_HANDLING_END((byte) 52),
    ROUND_RUNNING_HASH_UPDATED((byte) 53),

    // --- System (60-63): process-wide state-machine changes; selfId is the new state's ordinal ---
    /**
     * The node's event-creation state machine changed state. {@code selfId} is the ordinal of the
     * new {@code EventCreationStatus} (OVERLOADED, RATE_LIMITED, PLATFORM_STATUS, …), which is what
     * a long CN_INGEST_ACCEPTED → CN_ASSIGNED_TO_EVENT wait is waiting on.
     */
    EVENT_CREATION_STATUS((byte) 60),

    /**
     * A virtual map copy began flushing to disk. {@code selfId} is the
     * cache's fast-copy version, so start and end pair up by it. Emitted as a start/end pair rather
     * than a state change because a flush is a duration, and because more than one map can flush at
     * once — a single "flushing / idle" state could not represent that.
     */
    VMAP_FLUSH_START((byte) 61),

    /** The matching end of {@link #VMAP_FLUSH_START}; same {@code selfId}. */
    VMAP_FLUSH_END((byte) 62);

    private final byte code;

    Point(final byte code) {
        this.code = code;
    }

    /** The stable wire-format byte value for this point, used in the binary trace record. */
    public byte code() {
        return code;
    }

    /** Which kind of entity (transaction, event, or round) this point belongs to. */
    public Kind kind() {
        final int unsigned = code & 0xFF;
        if (unsigned < 32) {
            return Kind.TRANSACTION;
        } else if (unsigned < 49) {
            return Kind.EVENT;
        } else if (unsigned < 60) {
            return Kind.ROUND;
        } else {
            return Kind.SYSTEM;
        }
    }

    public enum Kind {
        TRANSACTION,
        EVENT,
        ROUND,
        SYSTEM
    }
}
