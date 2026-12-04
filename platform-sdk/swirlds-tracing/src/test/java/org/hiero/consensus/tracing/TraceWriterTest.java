// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraceWriterTest {

    /**
     * Pins the on-disk wire contract that the Python parser hardcodes in
     * {@code performance-test/trace/parse_binary.py} ({@code RECORD_SIZE = 33} with big-endian
     * fields {@code selfId} at 0, {@code parentId} at 8, {@code point} at 16, {@code timestampNanos}
     * at 17, {@code threadId} at 25). If this test forces a change here, {@code parse_binary.py} must be updated in lockstep
     * or every trace it decodes will be silently corrupt.
     */
    @Test
    void recordLayoutMatchesTheBinaryWireContract(@TempDir final Path tempDir) throws IOException {
        assertEquals(
                33, TraceWriter.RECORD_SIZE_BYTES, "record size is a cross-language contract with parse_binary.py");

        final TraceRingBuffer ring = new TraceRingBuffer(16);
        ring.publish(0x0102030405060708L, 0x1112131415161718L, (byte) 0x7F, 0x2122232425262728L, 7L);

        final Path outputFile = tempDir.resolve("trace.bin");
        try (final TraceWriter writer = new TraceWriter(ring, outputFile)) {
            assertTrue(writer.drainAndFlushOnce());
        }

        final byte[] bytes = Files.readAllBytes(outputFile);
        assertEquals(TraceWriter.RECORD_SIZE_BYTES, bytes.length, "one record must be exactly RECORD_SIZE_BYTES");

        final ByteBuffer buf = ByteBuffer.wrap(bytes); // ByteBuffer defaults to big-endian, matching parse_binary.py
        assertEquals(0x0102030405060708L, buf.getLong(0), "selfId is a big-endian i64 at offset 0");
        assertEquals(0x1112131415161718L, buf.getLong(8), "parentId is a big-endian i64 at offset 8");
        assertEquals((byte) 0x7F, buf.get(16), "point is a u8 at offset 16");
        assertEquals(0x2122232425262728L, buf.getLong(17), "timestampNanos is a big-endian i64 at offset 17");
        assertEquals(7L, buf.getLong(25), "threadId is a big-endian i64 at offset 25");
    }

    @Test
    void drainAndFlushWritesRecordsInBinaryFormat(@TempDir final Path tempDir) throws IOException {
        final TraceRingBuffer ring = new TraceRingBuffer(16);
        ring.publish(11L, 22L, (byte) 3, 1_000L, 7L);
        ring.publish(44L, 0L, (byte) 5, 2_000L, 7L);

        final Path outputFile = tempDir.resolve("trace.bin");
        try (final TraceWriter writer = new TraceWriter(ring, outputFile)) {
            assertTrue(writer.drainAndFlushOnce());
            assertFalse(writer.drainAndFlushOnce(), "nothing left to drain on the second call");
        }

        final byte[] bytes = Files.readAllBytes(outputFile);
        assertEquals(2 * TraceWriter.RECORD_SIZE_BYTES, bytes.length);

        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        assertEquals(11L, buf.getLong());
        assertEquals(22L, buf.getLong());
        assertEquals((byte) 3, buf.get());
        assertEquals(1_000L, buf.getLong());
        assertEquals(7L, buf.getLong(), "threadId closes the first record");
        assertEquals(44L, buf.getLong());
        assertEquals(0L, buf.getLong());
        assertEquals((byte) 5, buf.get());
        assertEquals(2_000L, buf.getLong());
    }

    @Test
    void backgroundThreadDrainsPublishedRecords(@TempDir final Path tempDir) throws IOException, InterruptedException {
        final TraceRingBuffer ring = new TraceRingBuffer(16);
        final Path outputFile = tempDir.resolve("trace.bin");
        try (final TraceWriter writer = new TraceWriter(ring, outputFile)) {
            writer.start();
            ring.publish(1L, 0L, (byte) 1, 100L, 7L);
            // Give the background thread a moment to drain; it polls every ~100 microseconds.
            Thread.sleep(50);
        }
        final byte[] bytes = Files.readAllBytes(outputFile);
        assertEquals(TraceWriter.RECORD_SIZE_BYTES, bytes.length);
    }
}
