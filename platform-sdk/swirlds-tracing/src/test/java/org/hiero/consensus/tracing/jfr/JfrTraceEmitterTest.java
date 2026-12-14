// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.hiero.consensus.tracing.Point;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The point registry is shared by every test in the JVM, so the application points here use codes 240-249. */
class JfrTraceEmitterTest {

    private static final String PREFIX = "org.hiero.consensus.tracing.";
    private static final Point APP_POINT = Point.application(240, "JFR_EMITTER_TEST_APP");

    @Test
    void emitsOneEventTypePerKindWithAllFields(@TempDir final Path tempDir) throws IOException {
        final List<RecordedEvent> events;
        try (Recording recording = new Recording()) {
            recording.enable(TransactionPointEvent.NAME);
            recording.enable(EventPointEvent.NAME);
            recording.enable(RoundPointEvent.NAME);
            recording.enable(SystemPointEvent.NAME);
            recording.enable(ApplicationPointEvent.NAME);
            recording.start();
            JfrTraceEmitter.emit(1L, 2L, Point.CN_INGEST_ARRIVAL, 100L);
            JfrTraceEmitter.emit(3L, 4L, Point.EVENT_CREATED, 200L);
            JfrTraceEmitter.emit(5L, 0L, Point.ROUND_HANDLE_START, 300L);
            JfrTraceEmitter.emit(2L, 0L, Point.EVENT_CREATION_STATUS, 400L);
            JfrTraceEmitter.emit(6L, 7L, APP_POINT, 500L);
            recording.stop();
            events = dumpAndRead(recording, tempDir, PREFIX + "");
        }

        assertEquals(5, events.size());
        assertPoint(events.get(0), TransactionPointEvent.NAME, 1L, 2L, Point.CN_INGEST_ARRIVAL, 100L);
        assertPoint(events.get(1), EventPointEvent.NAME, 3L, 4L, Point.EVENT_CREATED, 200L);
        assertPoint(events.get(2), RoundPointEvent.NAME, 5L, 0L, Point.ROUND_HANDLE_START, 300L);
        assertPoint(events.get(3), SystemPointEvent.NAME, 2L, 0L, Point.EVENT_CREATION_STATUS, 400L);
        assertPoint(events.get(4), ApplicationPointEvent.NAME, 6L, 7L, APP_POINT, 500L);
    }

    @Test
    void recordsTheEmittingThread(@TempDir final Path tempDir) throws Exception {
        final List<RecordedEvent> events;
        final Thread emitter = new Thread(() -> JfrTraceEmitter.emit(1L, 0L, Point.EVENT_HASHED, 1L), "emitter-thread");
        try (Recording recording = new Recording()) {
            recording.enable(EventPointEvent.NAME);
            recording.start();
            emitter.start();
            emitter.join();
            recording.stop();
            events = dumpAndRead(recording, tempDir, EventPointEvent.NAME);
        }

        assertEquals(1, events.size());
        assertEquals(emitter.threadId(), events.getFirst().getThread().getJavaThreadId());
        assertEquals("emitter-thread", events.getFirst().getThread().getJavaName());
        assertEquals(null, events.getFirst().getStackTrace(), "stack traces are disabled");
    }

    @Test
    void disabledEventTypeIsNotRecorded(@TempDir final Path tempDir) throws IOException {
        final List<RecordedEvent> events;
        try (Recording recording = new Recording()) {
            recording.enable(RoundPointEvent.NAME);
            recording.disable(TransactionPointEvent.NAME);
            recording.start();
            JfrTraceEmitter.emit(1L, 2L, Point.CN_INGEST_ARRIVAL, 100L);
            JfrTraceEmitter.emit(5L, 0L, Point.ROUND_HANDLE_START, 300L);
            recording.stop();
            events = dumpAndRead(recording, tempDir, PREFIX);
        }

        assertEquals(1, events.size());
        assertEquals(RoundPointEvent.NAME, events.getFirst().getEventType().getName());
    }

    @Test
    void emitWithoutRecordingIsNoOp() {
        assertDoesNotThrow(() -> JfrTraceEmitter.emit(1L, 2L, Point.CN_INGEST_ARRIVAL, 100L));
    }

    @Test
    void pointNamesAreWrittenAtChunkEndWhileRegistered(@TempDir final Path tempDir) throws IOException {
        final List<RecordedEvent> events;
        final List<Point> registered = registeredPoints();
        JfrTraceEmitter.registerPointNames();
        try (Recording recording = new Recording()) {
            recording.enable(PointNameEvent.NAME).with("period", "endChunk");
            recording.start();
            recording.stop();
            events = dumpAndRead(recording, tempDir, PointNameEvent.NAME);
        } finally {
            JfrTraceEmitter.unregisterPointNames();
        }

        final Map<Byte, RecordedEvent> byCode =
                events.stream().collect(Collectors.toMap(e -> e.getByte("point"), e -> e, (a, b) -> a));
        assertTrue(byCode.size() >= registered.size(), "every point is named");
        assertTrue(byCode.containsKey(APP_POINT.code()), "application points are named");
        for (final Point p : registered) {
            final RecordedEvent e = byCode.get(p.code());
            assertEquals(p.name(), e.getString("name"));
            assertEquals(p.kind().name(), e.getString("kind"));
        }
    }

    @Test
    void pointNamesAreNotWrittenAfterUnregister(@TempDir final Path tempDir) throws IOException {
        JfrTraceEmitter.registerPointNames();
        JfrTraceEmitter.unregisterPointNames();
        final List<RecordedEvent> events;
        try (Recording recording = new Recording()) {
            recording.enable(PointNameEvent.NAME).with("period", "endChunk");
            recording.start();
            recording.stop();
            events = dumpAndRead(recording, tempDir, PointNameEvent.NAME);
        }

        assertTrue(events.isEmpty());
    }

    private static List<RecordedEvent> dumpAndRead(final Recording recording, final Path dir, final String namePrefix)
            throws IOException {
        final Path file = dir.resolve("trace.jfr");
        recording.dump(file);
        return RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().startsWith(namePrefix))
                .toList();
    }

    private static void assertPoint(
            final RecordedEvent e,
            final String eventName,
            final long selfId,
            final long parentId,
            final Point point,
            final long epochNanos) {
        assertEquals(eventName, e.getEventType().getName());
        assertEquals(selfId, e.getLong("selfId"));
        assertEquals(parentId, e.getLong("parentId"));
        assertEquals(point.code(), e.getByte("point"));
        assertEquals(epochNanos, e.getLong("epochNanos"));
        assertEquals(Thread.currentThread().threadId(), e.getThread().getJavaThreadId());
    }

    /** Every registered point, collected with {@link Point#forEach}. */
    private static List<Point> registeredPoints() {
        final List<Point> points = new ArrayList<>();
        Point.forEach(points::add);
        return points;
    }
}
