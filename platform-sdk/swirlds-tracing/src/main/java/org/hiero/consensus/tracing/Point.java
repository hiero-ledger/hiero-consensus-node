// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * A single journey checkpoint a transaction, event, or round can pass through, a change of a
 * process-wide state machine, or an application-defined point. Each point has a one-byte code, the
 * value written to the trace, and the (unsigned) code range decides its {@link Kind}:
 *
 * <table>
 *   <caption>Point code ranges</caption>
 *   <tr><th>Codes</th><th>Kind</th></tr>
 *   <tr><td>0-31</td><td>{@link Kind#TRANSACTION}</td></tr>
 *   <tr><td>32-48</td><td>{@link Kind#EVENT}</td></tr>
 *   <tr><td>49-59</td><td>{@link Kind#ROUND}</td></tr>
 *   <tr><td>60-127</td><td>{@link Kind#SYSTEM}</td></tr>
 *   <tr><td>128-255</td><td>{@link Kind#APPLICATION}</td></tr>
 * </table>
 *
 * <p>Points in the range 0-127 are built in and defined as constants here. Applications define their
 * own points in the range 128-255 with {@link #application(int, String)}, typically into a
 * {@code static final} field, and record them with {@link Tracer#application}.
 *
 * <p>There is exactly one {@code Point} instance per code, so points can be compared with {@code ==}.
 *
 * <p>System points are not about an entity at all: there is no transaction, event, or round to
 * attach them to. For those, {@code selfId} carries the ordinal of the new state rather than an
 * entity trace ID, and the record is emitted only when the state CHANGES — so the stream is a
 * timeline of "which state was active when", at a few records per second rather than per entity.
 * They exist so a span like "queue wait: event creation" can be explained inside the trace itself
 * instead of by correlating against a metrics dashboard in another tool.
 */
public final class Point {

    /** The lowest (unsigned) code of an application-defined point. */
    public static final int MIN_APPLICATION_CODE = 128;

    /** The highest (unsigned) code of an application-defined point. */
    public static final int MAX_APPLICATION_CODE = 255;

    /**
     * Every registered point, indexed by unsigned code. Lock-free: a slot is set at most once, with a compare-and-set,
     * and never cleared. Declared before the constants, which register into it.
     */
    private static final AtomicReferenceArray<Point> BY_CODE = new AtomicReferenceArray<>(256);

    // --- Transaction-level (0-31): fires once per real transaction instance ---
    public static final Point CLIENT_CREATE = builtIn("CLIENT_CREATE", 0);
    public static final Point CLIENT_SEND = builtIn("CLIENT_SEND", 1);
    public static final Point CN_INGEST_ARRIVAL = builtIn("CN_INGEST_ARRIVAL", 2);
    public static final Point CN_INGEST_ACCEPTED = builtIn("CN_INGEST_ACCEPTED", 3);
    public static final Point CN_INGEST_REJECTED_DUPLICATE = builtIn("CN_INGEST_REJECTED_DUPLICATE", 4);
    public static final Point CN_ASSIGNED_TO_EVENT = builtIn("CN_ASSIGNED_TO_EVENT", 5);
    public static final Point CN_HANDLE_START = builtIn("CN_HANDLE_START", 6);
    public static final Point CN_HANDLE_REJECTED_DUPLICATE = builtIn("CN_HANDLE_REJECTED_DUPLICATE", 7);
    public static final Point CN_HANDLE_DISPATCHED = builtIn("CN_HANDLE_DISPATCHED", 8);
    public static final Point CN_BLOCKSTREAM_DISPATCHED = builtIn("CN_BLOCKSTREAM_DISPATCHED", 9);
    public static final Point CLIENT_DELIVERY_RECEIVED = builtIn("CLIENT_DELIVERY_RECEIVED", 10);
    public static final Point CLIENT_RECORDED_RESPONSE = builtIn("CLIENT_RECORDED_RESPONSE", 11);
    public static final Point CN_HANDLE_DISPATCH_READY = builtIn("CN_HANDLE_DISPATCH_READY", 12);
    public static final Point CN_HANDLE_LOGIC_DONE = builtIn("CN_HANDLE_LOGIC_DONE", 13);
    public static final Point CN_HANDLE_OUTPUT_BUILT = builtIn("CN_HANDLE_OUTPUT_BUILT", 14);
    public static final Point CN_STATE_COMMITTED = builtIn("CN_STATE_COMMITTED", 15);

    // --- Event-level (32-48): fires once per event, shared by every transaction it contains ---
    public static final Point EVENT_CREATED = builtIn("EVENT_CREATED", 32);
    public static final Point EVENT_HASHED = builtIn("EVENT_HASHED", 33);
    public static final Point EVENT_VALIDATED = builtIn("EVENT_VALIDATED", 34);
    public static final Point EVENT_DEDUPED = builtIn("EVENT_DEDUPED", 35);
    public static final Point EVENT_SIG_VERIFIED = builtIn("EVENT_SIG_VERIFIED", 36);
    public static final Point EVENT_ORPHAN_RELEASED = builtIn("EVENT_ORPHAN_RELEASED", 37);
    public static final Point EVENT_PCES_WRITTEN = builtIn("EVENT_PCES_WRITTEN", 38);
    public static final Point EVENT_GOSSIP_SENT = builtIn("EVENT_GOSSIP_SENT", 39);
    public static final Point EVENT_GOSSIP_RECEIVED_BROADCAST = builtIn("EVENT_GOSSIP_RECEIVED_BROADCAST", 40);
    public static final Point EVENT_GOSSIP_RECEIVED_SYNC = builtIn("EVENT_GOSSIP_RECEIVED_SYNC", 42);
    public static final Point EVENT_REACHED_CONSENSUS = builtIn("EVENT_REACHED_CONSENSUS", 41);
    // Entry (dequeue) points paired with the exit points above, so each stage splits into a
    // pure scheduler queue-wait slice and a pure execution slice in post-processing.
    public static final Point EVENT_VALIDATE_START = builtIn("EVENT_VALIDATE_START", 43);
    public static final Point EVENT_DEDUP_START = builtIn("EVENT_DEDUP_START", 44);
    public static final Point EVENT_SIG_VERIFY_START = builtIn("EVENT_SIG_VERIFY_START", 45);
    public static final Point EVENT_ORPHAN_START = builtIn("EVENT_ORPHAN_START", 46);
    public static final Point EVENT_PCES_START = builtIn("EVENT_PCES_START", 47);
    public static final Point EVENT_CONSENSUS_ENGINE_START = builtIn("EVENT_CONSENSUS_ENGINE_START", 48);

    // --- Round-level (49-59): fires once per round ---
    public static final Point ROUND_HANDLE_START = builtIn("ROUND_HANDLE_START", 49);
    public static final Point ROUND_HANDLE_END = builtIn("ROUND_HANDLE_END", 50);
    // Phase boundaries inside transaction-handler round handling, so the round splits into
    // setup / transaction-handling / running-hash-update / signed-state-creation spans (the
    // last two are the end-of-round state teardown suspected of the tail-latency stalls).
    public static final Point ROUND_TXN_HANDLING_START = builtIn("ROUND_TXN_HANDLING_START", 51);
    public static final Point ROUND_TXN_HANDLING_END = builtIn("ROUND_TXN_HANDLING_END", 52);
    public static final Point ROUND_RUNNING_HASH_UPDATED = builtIn("ROUND_RUNNING_HASH_UPDATED", 53);

    // --- System (60-127): process-wide state-machine changes; selfId is the new state's ordinal ---
    /**
     * The node's event-creation state machine changed state. {@code selfId} is the ordinal of the
     * new {@code EventCreationStatus} (OVERLOADED, RATE_LIMITED, PLATFORM_STATUS, …), which is what
     * a long CN_INGEST_ACCEPTED → CN_ASSIGNED_TO_EVENT wait is waiting on.
     */
    public static final Point EVENT_CREATION_STATUS = builtIn("EVENT_CREATION_STATUS", 60);

    /**
     * A virtual map copy began flushing to disk. {@code selfId} is the
     * cache's fast-copy version, so start and end pair up by it. Emitted as a start/end pair rather
     * than a state change because a flush is a duration, and because more than one map can flush at
     * once — a single "flushing / idle" state could not represent that.
     */
    public static final Point VMAP_FLUSH_START = builtIn("VMAP_FLUSH_START", 61);

    /** The matching end of {@link #VMAP_FLUSH_START}; same {@code selfId}. */
    public static final Point VMAP_FLUSH_END = builtIn("VMAP_FLUSH_END", 62);

    private final byte code;
    private final String name;
    private final Kind kind;

    private Point(final byte code, final String name) {
        this.code = code;
        this.name = name;
        this.kind = kindOf(code & 0xFF);
    }

    /**
     * Returns the application-defined point with the given code, registering it on first use. Calling
     * this again with the same code and name returns the same instance, so it is safe in static
     * initializers that may run more than once (e.g. in different class loaders sharing this module).
     *
     * @param code the point's code, from {@value #MIN_APPLICATION_CODE} to {@value #MAX_APPLICATION_CODE}
     * @param name the point's name, used to label it in JFR recordings
     * @return the point
     * @throws IllegalArgumentException if {@code code} is outside the application range, or is already
     *     registered under a different name
     */
    public static Point application(final int code, final String name) {
        if ((code < MIN_APPLICATION_CODE) || (code > MAX_APPLICATION_CODE)) {
            throw new IllegalArgumentException("Application point code must be in the range " + MIN_APPLICATION_CODE
                    + "-" + MAX_APPLICATION_CODE + ", but was " + code);
        }
        return register(code, name);
    }

    /**
     * Returns the point registered under {@code code}, or {@code null} if there is none.
     */
    public static Point byCode(final byte code) {
        return BY_CODE.get(code & 0xFF);
    }

    /**
     * Performs {@code action} for every registered point, built-in and application-defined, in (unsigned) code order.
     * This is not an atomic snapshot: a point registered during the iteration may or may not be visited. An exception
     * thrown by {@code action} stops the iteration and is propagated to the caller.
     *
     * @param action the action to perform for each point
     */
    public static void forEach(final Consumer<Point> action) {
        Objects.requireNonNull(action, "action");
        for (int code = 0; code < BY_CODE.length(); code++) {
            final Point p = BY_CODE.get(code);
            if (p != null) {
                action.accept(p);
            }
        }
    }

    /** The stable wire-format byte value for this point, used in the binary trace record. */
    public byte code() {
        return code;
    }

    /** The point's name: the constant's name for built-in points, the registered name for application points. */
    public String name() {
        return name;
    }

    /** Which kind of point this is; determined by the code range. */
    public Kind kind() {
        return kind;
    }

    @Override
    public String toString() {
        return name;
    }

    private static Point builtIn(final String name, final int code) {
        if ((code < 0) || (code >= MIN_APPLICATION_CODE)) {
            throw new IllegalArgumentException(
                    "Built-in point code must be in the range 0-" + (MIN_APPLICATION_CODE - 1) + ", was " + code);
        }
        return register(code, name);
    }

    private static Point register(final int code, final String name) {
        Objects.requireNonNull(name, "name");
        Point existing = BY_CODE.get(code);
        if (existing == null) {
            final Point point = new Point((byte) code, name);
            existing = BY_CODE.compareAndExchange(code, null, point);
            if (existing == null) {
                return point;
            }
            // Another thread registered this code first; fall through to compare with its point
        }
        if (existing.name.equals(name)) {
            return existing;
        }
        throw new IllegalArgumentException(
                "Point code " + code + " is already registered as " + existing.name + ", cannot register " + name);
    }

    private static Kind kindOf(final int unsignedCode) {
        if (unsignedCode < 32) {
            return Kind.TRANSACTION;
        } else if (unsignedCode < 49) {
            return Kind.EVENT;
        } else if (unsignedCode < 60) {
            return Kind.ROUND;
        } else if (unsignedCode < MIN_APPLICATION_CODE) {
            return Kind.SYSTEM;
        } else {
            return Kind.APPLICATION;
        }
    }

    /** What a point is about. See {@link Point} for the code range of each kind. */
    public enum Kind {
        TRANSACTION,
        EVENT,
        ROUND,
        SYSTEM,
        APPLICATION
    }
}
