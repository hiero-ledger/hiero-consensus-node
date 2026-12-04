// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordingGateTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long POLL = 100_000_000L;

    @Test
    void discardsUntilTheStartFileAppears(@TempDir Path dir) throws IOException {
        var clock = new AtomicLong(0);
        var start = dir.resolve("start");
        var gate = new RecordingGate(start, 60, POLL, clock::get);

        assertFalse(gate.shouldKeep());
        clock.addAndGet(POLL);
        assertFalse(gate.shouldKeep());

        Files.writeString(start, "");
        clock.addAndGet(POLL);
        assertTrue(gate.shouldKeep());
    }

    @Test
    void recordsForTheSecondsInTheFileThenStopsForGood(@TempDir Path dir) throws IOException {
        var clock = new AtomicLong(0);
        var start = dir.resolve("start");
        Files.writeString(start, "5\n");
        var gate = new RecordingGate(start, 60, POLL, clock::get);

        assertTrue(gate.shouldKeep());
        clock.addAndGet(5 * SECOND - 1);
        assertTrue(gate.shouldKeep());
        clock.addAndGet(1);
        assertFalse(gate.shouldKeep());
        assertTrue(gate.isDone());

        // The file is still there, but the window does not reopen.
        clock.addAndGet(POLL);
        assertFalse(gate.shouldKeep());
    }

    @Test
    void usesTheDefaultLengthWhenTheFileHoldsNoNumber(@TempDir Path dir) throws IOException {
        var clock = new AtomicLong(0);
        var start = dir.resolve("start");
        Files.writeString(start, "soon");
        var gate = new RecordingGate(start, 7, POLL, clock::get);

        assertTrue(gate.shouldKeep());
        clock.addAndGet(7 * SECOND - 1);
        assertTrue(gate.shouldKeep());
        clock.addAndGet(1);
        assertFalse(gate.shouldKeep());
    }

    @Test
    void looksForTheFileAtMostOncePerPoll(@TempDir Path dir) throws IOException {
        var clock = new AtomicLong(0);
        var start = dir.resolve("start");
        var gate = new RecordingGate(start, 60, POLL, clock::get);

        assertFalse(gate.shouldKeep()); // polls now; next poll at POLL
        Files.writeString(start, "");
        clock.addAndGet(POLL - 1);
        assertFalse(gate.shouldKeep(), "must not look before the poll interval has passed");
        clock.addAndGet(1);
        assertTrue(gate.shouldKeep());
    }

    @Test
    void noStartFilePropertyMeansNoGate() {
        System.clearProperty("entente.tracing.startFile");
        assertNull(RecordingGate.fromSystemProperties());
    }

    @Test
    void writerDiscardsWhileTheGateIsShutAndWritesOnceItOpens(@TempDir Path dir) throws IOException {
        var clock = new AtomicLong(0);
        var start = dir.resolve("start");
        var gate = new RecordingGate(start, 60, POLL, clock::get);
        var ring = new TraceRingBuffer(16);
        var out = dir.resolve("trace.bin");

        try (var writer = new TraceWriter(ring, out, gate)) {
            ring.publish(1, 0, (byte) 2, 10, 1);
            assertTrue(writer.drainAndFlushOnce(), "a discarded batch still counts as drained");
            assertEquals(0, Files.size(out));

            Files.writeString(start, "");
            clock.addAndGet(POLL);
            ring.publish(2, 0, (byte) 2, 20, 1);
            assertTrue(writer.drainAndFlushOnce());
        }
        assertEquals(TraceWriter.RECORD_SIZE_BYTES, Files.size(out));
    }
}
