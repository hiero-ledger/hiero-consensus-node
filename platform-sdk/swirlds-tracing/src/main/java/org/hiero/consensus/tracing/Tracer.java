// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.io.IOException;
import java.nio.file.Path;
import org.hiero.consensus.tracing.jfr.JfrTraceEmitter;

/**
 * Public entry point for the Hiero latency tracer. The tracing mode is read once, from the
 * {@value #MODE_PROPERTY} JVM system property, at class-init. It is one of (case-insensitive):
 * <ul>
 *   <li>{@code OFF} (also when the property is not set): tracing disabled, {@link #ENABLED} is {@code false};</li>
 *   <li>{@code BINARY}: points are published to a {@link TraceRingBuffer} and written by a {@link TraceWriter} on
 *       its own thread as fixed-size binary records;</li>
 *   <li>{@code JFR}: points are committed as custom JFR events directly on the calling thread; no ring buffer or
 *       writer is created, and what is recorded is controlled by the JFR recording (for example
 *       {@code -XX:StartFlightRecording} or {@code jcmd <pid> JFR.start}). This module only optionally requires
 *       {@code jdk.jfr}, so an application launched on the module path must add it, e.g. with
 *       {@code --add-modules jdk.jfr}; otherwise class initialization fails.</li>
 * </ul>
 * An unrecognized mode value also fails class initialization, so a misconfiguration surfaces at startup.
 * Being {@code static final}, the mode lets the JIT dead-code-eliminate every guarded call site (including argument
 * preparation) when tracing is off, and the unused output path when it is on. Changing the mode requires a JVM
 * restart; this is intentional (see {@code docs/latency-tracer-design.md}).
 *
 * <p>Every {@link #transaction}/{@link #event}/{@link #round} call stamps the clock at the moment
 * the call is made, not at some earlier "true" event time — there is no way to backdate a record.
 * Follow-up instrumentation should therefore be placed as close as possible to the true event it
 * represents. Be aware that if the trace ID for a call site is only computable after the true event
 * time (for example, it requires a parsed object that doesn't exist until parsing completes), the
 * recorded timestamp will reflect that delay rather than the true event time.
 */
public final class Tracer {

    /** The system property that selects the tracing mode: {@code OFF}, {@code BINARY} or {@code JFR}. */
    public static final String MODE_PROPERTY = "hiero.tracing";

    static final TracingFlags.Mode MODE = TracingFlags.parseMode(System.getProperty(MODE_PROPERTY));

    /** Whether tracing is on in any mode. Call sites guard argument preparation (e.g. trace ID hashing) with it. */
    public static final boolean ENABLED = MODE != TracingFlags.Mode.OFF;

    static final boolean BINARY = MODE == TracingFlags.Mode.BINARY;
    static final boolean JFR = MODE == TracingFlags.Mode.JFR;

    private static volatile TraceRingBuffer ringBuffer;
    private static volatile TraceWriter writer;
    private static volatile TraceClock clock;

    private Tracer() {}

    /**
     * No-op when {@link #ENABLED} is false. Call once at node startup, before any traced pipeline stage runs.
     *
     * @param outputFile the binary trace file; used only in {@code BINARY} mode
     * @param ringBufferCapacity the ring buffer capacity, a power of two; used only in {@code BINARY} mode
     */
    public static synchronized void initialize(final Path outputFile, final int ringBufferCapacity) throws IOException {
        if (!ENABLED) {
            return;
        }
        if (clock != null) {
            throw new IllegalStateException("Tracer.initialize() called twice without an intervening shutdown()");
        }
        if (BINARY) {
            final TraceRingBuffer rb = new TraceRingBuffer(ringBufferCapacity);
            final TraceWriter w = new TraceWriter(rb, outputFile, RecordingGate.fromSystemProperties());
            w.start();
            ringBuffer = rb;
            writer = w;
        } else if (JFR) {
            JfrTraceEmitter.registerPointNames();
        }
        // Set last: a non-null clock is what makes record() emit, so the output must be ready first.
        clock = new TraceClock();
    }

    /**
     * No-op if {@link #initialize} was never called (e.g. tracing disabled). In {@code BINARY} mode, flushes and
     * closes the output file. In {@code JFR} mode there is nothing to flush: the JFR recording is owned by the JVM.
     */
    public static synchronized void shutdown() throws IOException {
        if (clock == null) {
            return;
        }
        // Cleared first so that record() stops emitting before the outputs are torn down.
        clock = null;
        if (writer != null) {
            writer.close();
            writer = null;
            ringBuffer = null;
        }
        if (JFR) {
            JfrTraceEmitter.unregisterPointNames();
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
     * Records an application-defined point, created with {@link Point#application(int, String)}. What
     * {@code selfId} and {@code parentId} mean is up to the application; use 0 for an unused ID.
     */
    public static void application(final long selfId, final long parentId, final Point point) {
        if (ENABLED) {
            record(selfId, parentId, point);
        }
    }

    /**
     * Records an application-defined point using a pre-captured timestamp. See {@link #transactionAt}
     * for the intended use case.
     */
    public static void applicationAt(final long selfId, final long parentId, final Point point, final long epochNanos) {
        if (ENABLED) {
            recordAt(selfId, parentId, point, epochNanos);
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
        final TraceClock c = clock;
        if (c == null) {
            return; // initialize() was never called — defensive no-op, not expected in production use
        }
        emit(selfId, parentId, point, c.epochNanos());
    }

    private static void recordAt(final long selfId, final long parentId, final Point point, final long epochNanos) {
        if (clock == null) {
            return; // initialize() was never called — defensive no-op, not expected in production use
        }
        emit(selfId, parentId, point, epochNanos);
    }

    private static void emit(final long selfId, final long parentId, final Point point, final long epochNanos) {
        if (BINARY) {
            final TraceRingBuffer rb = ringBuffer;
            if (rb != null) {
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
        } else if (JFR) {
            // JFR records the committing thread itself, with the same caveat for the *At variants.
            JfrTraceEmitter.emit(selfId, parentId, point, epochNanos);
        }
    }
}
