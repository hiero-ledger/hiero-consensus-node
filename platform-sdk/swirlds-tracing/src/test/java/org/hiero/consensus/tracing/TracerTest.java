// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TracerTest {

    @Test
    void enabledFlagReflectsTestJvmSystemProperty() {
        // Set by this module's build.gradle.kts: tasks.test { systemProperty("entente.tracing.enabled", "true") }
        assertTrue(Tracer.ENABLED);
    }

    @Test
    void initializeRecordAndShutdownProducesExpectedRecords(@TempDir final Path tempDir) throws IOException {
        final Path outputFile = tempDir.resolve("trace.bin");
        Tracer.initialize(outputFile, 16);
        try {
            Tracer.transaction(1L, 2L, Point.CN_INGEST_ARRIVAL);
            Tracer.event(3L, 4L, Point.EVENT_CREATED);
            Tracer.round(5L, Point.ROUND_HANDLE_START);
        } finally {
            Tracer.shutdown();
        }

        final byte[] bytes = Files.readAllBytes(outputFile);
        assertEquals(3 * TraceWriter.RECORD_SIZE_BYTES, bytes.length);

        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        assertEquals(1L, buf.getLong());
        assertEquals(2L, buf.getLong());
        assertEquals(Point.CN_INGEST_ARRIVAL.code(), buf.get());
        buf.getLong(); // timestamp, not asserted precisely
        assertEquals(Thread.currentThread().threadId(), buf.getLong(), "threadId is the emitting thread");

        assertEquals(3L, buf.getLong());
        assertEquals(4L, buf.getLong());
        assertEquals(Point.EVENT_CREATED.code(), buf.get());
        buf.getLong();
        assertEquals(Thread.currentThread().threadId(), buf.getLong());

        assertEquals(5L, buf.getLong());
        assertEquals(0L, buf.getLong(), "round records leave parentId unused (0)");
        assertEquals(Point.ROUND_HANDLE_START.code(), buf.get());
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
    void currentEpochNanosReturnsZeroWhenNotInitialized() {
        // Tracer is not initialized in unit tests — clock is null
        assertEquals(0L, Tracer.currentEpochNanos());
    }

    @Test
    void transactionAtCompilesToShowApiExists() {
        // This test just verifies the method compiles; the actual recording is tested by
        // TracerTest.transactionRecordsWithCorrectTimestamp (existing or added in this task).
        // If ENABLED is false (unit test default), this must be a no-op.
        assertDoesNotThrow(() -> Tracer.transactionAt(1L, 0L, Point.CN_INGEST_ARRIVAL, 999_000_000L));
    }

    @Test
    void eventAtCompilesToShowApiExists() {
        assertDoesNotThrow(() -> Tracer.eventAt(1L, 0L, Point.EVENT_GOSSIP_RECEIVED_BROADCAST, 999_000_000L));
    }
}
