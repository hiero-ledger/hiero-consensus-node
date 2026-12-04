// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Public entry point for the Entente latency tracer. {@link #ENABLED} is read once, from the
 * {@code entente.tracing.enabled} JVM system property, at class-init — being {@code static final},
 * the JIT dead-code-eliminates every guarded call site (including argument preparation) when it is
 * {@code false}. Enabling/disabling requires a JVM restart; this is intentional (see
 * {@code docs/superpowers/specs/2026-07-23-entente-latency-tracer-design.md}).
 *
 * <p>Every {@link #transaction}/{@link #event}/{@link #round} call stamps the clock at the moment
 * the call is made, not at some earlier "true" event time — there is no way to backdate a record.
 * Follow-up instrumentation should therefore be placed as close as possible to the true event it
 * represents. Be aware that if the trace ID for a call site is only computable after the true event
 * time (for example, it requires a parsed object that doesn't exist until parsing completes), the
 * recorded timestamp will reflect that delay rather than the true event time.
 */
public final class Tracer {

    public static final boolean ENABLED = TracingFlags.parseEnabled(System.getProperty("entente.tracing.enabled"));

    private static volatile TraceRingBuffer ringBuffer;
    private static volatile TraceWriter writer;
    private static volatile TraceClock clock;

    private Tracer() {}

    /** No-op when {@link #ENABLED} is false. Call once at node startup, before any traced pipeline stage runs. */
    public static synchronized void initialize(final Path outputFile, final int ringBufferCapacity) throws IOException {
        if (!ENABLED) {
            return;
        }
        if (writer != null) {
            throw new IllegalStateException("Tracer.initialize() called twice without an intervening shutdown()");
        }
        clock = new TraceClock();
        ringBuffer = new TraceRingBuffer(ringBufferCapacity);
        writer = new TraceWriter(ringBuffer, outputFile, RecordingGate.fromSystemProperties());
        writer.start();
    }

    /** No-op if {@link #initialize} was never called (e.g. tracing disabled). Flushes and closes the output file. */
    public static synchronized void shutdown() throws IOException {
        if (writer != null) {
            writer.close();
            writer = null;
            ringBuffer = null;
            clock = null;
        }
    }

    /** Records a transaction-kind journey point. {@code parentId} is the containing event's trace ID, or 0 if unknown yet. */
    public static void transaction(final long selfId, final long parentId, final Point point) {
        if (ENABLED) {
            record(selfId, parentId, point);
        }
    }

    /** Records an event-kind journey point. {@code parentId} is the containing round's trace ID, or 0 if unknown yet. */
    public static void event(final long selfId, final long parentId, final Point point) {
        if (ENABLED) {
            record(selfId, parentId, point);
        }
    }

    /** Records a round-kind journey point. Rounds have no parent. */
    public static void round(final long selfId, final Point point) {
        if (ENABLED) {
            record(selfId, 0L, point);
        }
    }

    /**
     * Records a change of a process-wide state machine. {@code stateOrdinal} is the ordinal of the
     * new state, not an entity trace ID — see {@link Point} for why system points are shaped
     * differently. Callers must emit only on an actual change; this method does no deduplication,
     * and a per-heartbeat re-emission of an unchanged state would bury the changes that matter.
     */
    public static void system(final long stateOrdinal, final Point point) {
        if (ENABLED) {
            record(stateOrdinal, 0L, point);
        }
    }

    /**
     * Returns the current epoch-nanosecond value from the TraceClock, or {@code 0L} if the tracer
     * has not been initialized. Callers should capture this at the true event time (e.g., the moment
     * a network byte arrives) and later pass the saved value to {@link #transactionAt} or
     * {@link #eventAt} once the trace ID is known.
     */
    public static long currentEpochNanos() {
        final TraceClock c = clock;
        return c == null ? 0L : c.epochNanos();
    }

    /**
     * Records a transaction-kind journey point using a pre-captured timestamp instead of the current
     * clock value. Use this when the true event time (e.g., network byte arrival) precedes the moment
     * the trace ID becomes computable (e.g., after proto deserialization).
     */
    public static void transactionAt(final long selfId, final long parentId, final Point point, final long epochNanos) {
        if (ENABLED) {
            recordAt(selfId, parentId, point, epochNanos);
        }
    }

    /**
     * Records an event-kind journey point using a pre-captured timestamp. See
     * {@link #transactionAt} for the intended use case.
     */
    public static void eventAt(final long selfId, final long parentId, final Point point, final long epochNanos) {
        if (ENABLED) {
            recordAt(selfId, parentId, point, epochNanos);
        }
    }

    private static void record(final long selfId, final long parentId, final Point point) {
        final TraceRingBuffer rb = ringBuffer;
        final TraceClock c = clock;
        if (rb == null || c == null) {
            return; // initialize() was never called — defensive no-op, not expected in production use
        }
        rb.publish(
                selfId,
                parentId,
                point.code(),
                c.epochNanos(),
                Thread.currentThread().threadId());
    }

    private static void recordAt(final long selfId, final long parentId, final Point point, final long epochNanos) {
        final TraceRingBuffer rb = ringBuffer;
        if (rb == null) {
            return;
        }
        // The RECORDING thread, which for the *At variants is not necessarily the thread that
        // captured the timestamp. Both current call sites capture and record within one method on
        // one thread; if that ever stops being true, capture the id alongside the timestamp.
        rb.publish(
                selfId,
                parentId,
                point.code(),
                epochNanos,
                Thread.currentThread().threadId());
    }
}
