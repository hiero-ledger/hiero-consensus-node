// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.FlightRecorder;
import org.hiero.consensus.tracing.Point;

/**
 * Commits trace points as custom JFR events on the calling thread. There is no buffering here: JFR's own thread-local
 * buffers take the place of the ring buffer used by the binary format, and JFR records the calling thread and a
 * timeline position for every event, so trace points line up with GC pauses, safepoints and other JVM events.
 *
 * <p>When no running recording has an event enabled, its {@code isEnabled()} returns {@code false} and nothing is
 * committed. Each kind is handled with its concrete event class, rather than through the shared base class, so that
 * {@code isEnabled()} and {@code commit()} are direct calls the JIT can inline.
 */
public final class JfrTraceEmitter {

    private static final Runnable POINT_NAMES_HOOK = JfrTraceEmitter::emitPointNames;

    private JfrTraceEmitter() {}

    /** Commits one trace point as the event type for its {@link Point#kind()}. */
    public static void emit(final long selfId, final long parentId, final Point point, final long epochNanos) {
        switch (point.kind()) {
            case TRANSACTION -> {
                final TransactionPointEvent e = new TransactionPointEvent();
                if (e.isEnabled()) {
                    fill(e, selfId, parentId, point, epochNanos);
                    e.commit();
                }
            }
            case EVENT -> {
                final EventPointEvent e = new EventPointEvent();
                if (e.isEnabled()) {
                    fill(e, selfId, parentId, point, epochNanos);
                    e.commit();
                }
            }
            case ROUND -> {
                final RoundPointEvent e = new RoundPointEvent();
                if (e.isEnabled()) {
                    fill(e, selfId, parentId, point, epochNanos);
                    e.commit();
                }
            }
            case SYSTEM -> {
                final SystemPointEvent e = new SystemPointEvent();
                if (e.isEnabled()) {
                    fill(e, selfId, parentId, point, epochNanos);
                    e.commit();
                }
            }
            case APPLICATION -> {
                final ApplicationPointEvent e = new ApplicationPointEvent();
                if (e.isEnabled()) {
                    fill(e, selfId, parentId, point, epochNanos);
                    e.commit();
                }
            }
        }
    }

    /**
     * Starts writing the point code-to-name dictionary at the end of every chunk of every recording. Each
     * dictionary covers every point registered by then, including application points registered after this call.
     */
    public static void registerPointNames() {
        FlightRecorder.addPeriodicEvent(PointNameEvent.class, POINT_NAMES_HOOK);
    }

    /** Stops writing the point code-to-name dictionary. No-op if it was not registered. */
    public static void unregisterPointNames() {
        FlightRecorder.removePeriodicEvent(POINT_NAMES_HOOK);
    }

    private static void fill(
            final TracePointEvent e, final long selfId, final long parentId, final Point point, final long epochNanos) {
        e.selfId = selfId;
        e.parentId = parentId;
        e.point = point.code();
        e.epochNanos = epochNanos;
    }

    private static void emitPointNames() {
        // A method reference that captures nothing, so no allocation per call
        Point.forEach(JfrTraceEmitter::emitPointName);
    }

    private static void emitPointName(final Point point) {
        final PointNameEvent e = new PointNameEvent();
        e.point = point.code();
        e.name = point.name();
        e.kind = point.kind().name();
        e.commit();
    }
}
