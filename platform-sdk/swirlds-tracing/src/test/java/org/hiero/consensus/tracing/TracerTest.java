// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs in both tracing modes: this module's build runs the whole suite once with {@code hiero.tracing=BINARY} (task
 * {@code test}) and once with {@code hiero.tracing=JFR} (task {@code testJfr}). Tests read what the tracer produced
 * through {@link Capture}, which hides the difference between the binary file and a JFR recording.
 *
 * <p>The point registry is shared by every test in the JVM, so the application points here use codes 230-239.
 */
class TracerTest {

    private static final Point APP_POINT = Point.application(230, "TRACER_TEST_APP");

    private static final String EVENT_PREFIX = "org.hiero.consensus.tracing.";
    private static final List<String> POINT_EVENT_NAMES = List.of(
            EVENT_PREFIX + "TransactionPoint",
            EVENT_PREFIX + "EventPoint",
            EVENT_PREFIX + "RoundPoint",
            EVENT_PREFIX + "SystemPoint",
            EVENT_PREFIX + "ApplicationPoint");
    private static final String POINT_NAME_EVENT = EVENT_PREFIX + "PointName";

    @Test
    void modeReflectsTestJvmSystemProperty() {
        // Set by this module's build.gradle.kts: BINARY for task 'test', JFR for task 'testJfr'
        final TracingFlags.Mode expected = TracingFlags.parseMode(System.getProperty(Tracer.MODE_PROPERTY));
        assertNotEquals(TracingFlags.Mode.OFF, expected, "the test tasks must set " + Tracer.MODE_PROPERTY);
        assertEquals(expected, Tracer.MODE);
        assertTrue(Tracer.ENABLED);
        assertEquals(expected == TracingFlags.Mode.BINARY, Tracer.BINARY);
        assertEquals(expected == TracingFlags.Mode.JFR, Tracer.JFR);
    }

    @Test
    void initializeRecordAndShutdownProducesExpectedRecords(@TempDir final Path tempDir) throws IOException {
        final List<Captured> records;
        try (Capture capture = new Capture(tempDir)) {
            Tracer.initialize(capture.file(), 16);
            try {
                Tracer.transaction(1L, 2L, Point.CN_INGEST_ARRIVAL);
                Tracer.event(3L, 4L, Point.EVENT_CREATED);
                Tracer.round(5L, Point.ROUND_HANDLE_START);
                Tracer.system(6L, Point.EVENT_CREATION_STATUS);
                Tracer.application(7L, 8L, APP_POINT);
            } finally {
                Tracer.shutdown();
            }
            records = capture.records();
        }

        final long threadId = Thread.currentThread().threadId();
        assertEquals(5, records.size());
        assertRecord(records.get(0), 1L, 2L, Point.CN_INGEST_ARRIVAL, threadId);
        assertRecord(records.get(1), 3L, 4L, Point.EVENT_CREATED, threadId);
        assertRecord(records.get(2), 5L, 0L, Point.ROUND_HANDLE_START, threadId);
        assertRecord(records.get(3), 6L, 0L, Point.EVENT_CREATION_STATUS, threadId);
        assertRecord(records.get(4), 7L, 8L, APP_POINT, threadId);
        for (int i = 1; i < records.size(); i++) {
            assertTrue(records.get(i).epochNanos() >= records.get(i - 1).epochNanos(), "timestamps don't go back");
        }
    }

    @Test
    void initializeCalledTwiceWithoutShutdownThrows(@TempDir final Path tempDir) throws IOException {
        final Path outputFile = tempDir.resolve("trace.bin");
        Tracer.initialize(outputFile, 16);
        try {
            assertThrows(
                    IllegalStateException.class,
                    () -> Tracer.initialize(outputFile, 16),
                    "second initialize() without an intervening shutdown() must throw");
        } finally {
            Tracer.shutdown();
        }
    }

    @Test
    void shutdownWithoutInitializeIsNoOp() {
        assertDoesNotThrow(Tracer::shutdown);
    }

    @Test
    void recordsBeforeInitializeAndAfterShutdownAreDropped(@TempDir final Path tempDir) throws IOException {
        final List<Captured> records;
        try (Capture capture = new Capture(tempDir)) {
            Tracer.transaction(1L, 0L, Point.CN_INGEST_ARRIVAL);
            Tracer.initialize(capture.file(), 16);
            Tracer.transaction(2L, 0L, Point.CN_INGEST_ACCEPTED);
            Tracer.shutdown();
            Tracer.transaction(3L, 0L, Point.CN_INGEST_ACCEPTED);
            Tracer.transactionAt(4L, 0L, Point.CN_INGEST_ACCEPTED, 7L);
            records = capture.records();
        }

        assertEquals(1, records.size());
        assertEquals(2L, records.getFirst().selfId());
    }

    @Test
    void atVariantsRecordTheGivenTimestamp(@TempDir final Path tempDir) throws IOException {
        final List<Captured> records;
        try (Capture capture = new Capture(tempDir)) {
            Tracer.initialize(capture.file(), 16);
            try {
                Tracer.transactionAt(1L, 2L, Point.CN_INGEST_ARRIVAL, 999_000_000L);
                Tracer.eventAt(3L, 0L, Point.EVENT_GOSSIP_RECEIVED_BROADCAST, 888_000_000L);
                Tracer.applicationAt(5L, 6L, APP_POINT, 777_000_000L);
            } finally {
                Tracer.shutdown();
            }
            records = capture.records();
        }

        assertEquals(3, records.size());
        assertEquals(999_000_000L, records.get(0).epochNanos());
        assertEquals(888_000_000L, records.get(1).epochNanos());
        assertEquals(777_000_000L, records.get(2).epochNanos());
        assertEquals(APP_POINT.code(), records.get(2).point());
    }

    @Test
    void currentEpochNanosIsZeroUnlessInitialized(@TempDir final Path tempDir) throws IOException {
        assertEquals(0L, Tracer.currentEpochNanos());
        Tracer.initialize(tempDir.resolve("trace.bin"), 16);
        try {
            assertTrue(Tracer.currentEpochNanos() > 0L);
        } finally {
            Tracer.shutdown();
        }
        assertEquals(0L, Tracer.currentEpochNanos());
    }

    @Test
    void binaryModeWritesTheOutputFile(@TempDir final Path tempDir) throws IOException {
        assumeTrue(Tracer.BINARY);
        final Path outputFile = tempDir.resolve("trace.bin");
        Tracer.initialize(outputFile, 16);
        Tracer.shutdown();
        assertTrue(Files.exists(outputFile));
    }

    @Test
    void jfrModeCreatesNoOutputFile(@TempDir final Path tempDir) throws IOException {
        assumeTrue(Tracer.JFR);
        final Path outputFile = tempDir.resolve("trace.bin");
        Tracer.initialize(outputFile, 16);
        try {
            Tracer.transaction(1L, 2L, Point.CN_INGEST_ARRIVAL);
        } finally {
            Tracer.shutdown();
        }
        assertFalse(Files.exists(outputFile), "JFR mode uses no TraceWriter");
    }

    @Test
    void jfrModeWritesPointNamesOnlyWhileInitialized(@TempDir final Path tempDir) throws IOException {
        assumeTrue(Tracer.JFR);
        final List<Point> registered = registeredPoints();
        final List<String> whileInitialized;
        try (Recording recording = new Recording()) {
            recording.enable(POINT_NAME_EVENT).with("period", "endChunk");
            Tracer.initialize(tempDir.resolve("trace.bin"), 16);
            try {
                recording.start();
                recording.stop();
            } finally {
                Tracer.shutdown();
            }
            whileInitialized = pointNames(recording, tempDir.resolve("names1.jfr"));
        }
        final List<String> afterShutdown;
        try (Recording recording = new Recording()) {
            recording.enable(POINT_NAME_EVENT).with("period", "endChunk");
            recording.start();
            recording.stop();
            afterShutdown = pointNames(recording, tempDir.resolve("names2.jfr"));
        }

        for (final Point p : registered) {
            assertTrue(whileInitialized.contains(p.name()), p + " is in the dictionary");
        }
        assertTrue(whileInitialized.contains(APP_POINT.name()), "application points are in the dictionary");
        assertTrue(afterShutdown.isEmpty());
    }

    private static void assertRecord(
            final Captured r, final long selfId, final long parentId, final Point point, final long threadId) {
        assertEquals(selfId, r.selfId());
        assertEquals(parentId, r.parentId());
        assertEquals(point.code(), r.point());
        assertTrue(r.epochNanos() > 0L, "timestamp is set");
        assertEquals(threadId, r.threadId(), "threadId is the emitting thread");
    }

    private static List<String> pointNames(final Recording recording, final Path file) throws IOException {
        recording.dump(file);
        return RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals(POINT_NAME_EVENT))
                .map(e -> e.getString("name"))
                .toList();
    }

    /** One trace point as the tracer wrote it, in either mode. */
    private record Captured(long selfId, long parentId, byte point, long epochNanos, long threadId) {}

    /**
     * Collects what the tracer writes in the current mode. In BINARY mode that is {@link #file()}, which the test
     * passes to {@link Tracer#initialize}. In JFR mode a recording of the trace point events runs from construction
     * until {@link #records()}.
     */
    private static final class Capture implements AutoCloseable {
        private final Path dir;
        private final Recording recording;

        Capture(final Path dir) {
            this.dir = dir;
            if (Tracer.JFR) {
                recording = new Recording();
                POINT_EVENT_NAMES.forEach(recording::enable);
                recording.start();
            } else {
                recording = null;
            }
        }

        Path file() {
            return dir.resolve("trace.bin");
        }

        /** The records in the order they were emitted. In JFR mode, stops the recording. */
        List<Captured> records() throws IOException {
            return recording == null ? readBinary() : readJfr();
        }

        private List<Captured> readBinary() throws IOException {
            final ByteBuffer buf = ByteBuffer.wrap(Files.readAllBytes(file()));
            assertEquals(0, buf.remaining() % TraceWriter.RECORD_SIZE_BYTES, "whole records only");
            final List<Captured> records = new ArrayList<>();
            while (buf.hasRemaining()) {
                records.add(new Captured(buf.getLong(), buf.getLong(), buf.get(), buf.getLong(), buf.getLong()));
            }
            return records;
        }

        private List<Captured> readJfr() throws IOException {
            recording.stop();
            final Path jfrFile = dir.resolve("trace.jfr");
            recording.dump(jfrFile);
            return RecordingFile.readAllEvents(jfrFile).stream()
                    .filter(e -> POINT_EVENT_NAMES.contains(e.getEventType().getName()))
                    // JFR does not keep the commit order in the file; the start time does
                    .sorted(Comparator.comparing(RecordedEvent::getStartTime))
                    .map(e -> new Captured(
                            e.getLong("selfId"),
                            e.getLong("parentId"),
                            e.getByte("point"),
                            e.getLong("epochNanos"),
                            e.getThread().getJavaThreadId()))
                    .toList();
        }

        @Override
        public void close() {
            if (recording != null) {
                recording.close();
            }
        }
    }

    /** Every registered point, collected with {@link Point#forEach}. */
    private static List<Point> registeredPoints() {
        final List<Point> points = new ArrayList<>();
        Point.forEach(points::add);
        return points;
    }
}
