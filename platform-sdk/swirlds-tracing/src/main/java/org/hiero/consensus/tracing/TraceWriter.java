// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

/**
 * Drains a {@link TraceRingBuffer} and writes records to a binary file in fixed 33-byte
 * ({@link #RECORD_SIZE_BYTES}) layout: {@code selfId (long), parentId (long), point (byte),
 * timestampNanos (long), threadId (long)}.
 *
 * <p>{@code threadId} is {@link Thread#threadId()} of whichever thread emitted the point. Without
 * it, post-processing can only guess which thread executed a stage by matching thread names against
 * a prefix, which covers dedicated scheduler threads and nothing else -- so the stages that run on
 * shared pools (ingest on the gRPC event loops, prehandle and event creation on the platform
 * ForkJoin pool) have no thread attributable to them at all. Runs its own background daemon thread once {@link #start()} is called;
 * {@link #drainAndFlushOnce()} is also usable directly (e.g. in tests) without starting the thread.
 */
public final class TraceWriter implements AutoCloseable {

    public static final int RECORD_SIZE_BYTES = 33;
    private static final int BATCH_RECORDS = 4096;
    private static final long IDLE_BACKOFF_NANOS = 100_000L; // 100 microseconds

    private final TraceRingBuffer ringBuffer;
    private final FileChannel channel;
    private final ByteBuffer batchBuffer;
    private final Thread thread;
    private final RecordingGate gate;
    private volatile boolean running = true;
    private volatile boolean started = false;

    public TraceWriter(final TraceRingBuffer ringBuffer, final Path outputFile) throws IOException {
        this(ringBuffer, outputFile, null);
    }

    /**
     * @param gate decides which drained records are written; {@code null} writes every record
     */
    public TraceWriter(TraceRingBuffer ringBuffer, Path outputFile, RecordingGate gate) throws IOException {
        this.ringBuffer = ringBuffer;
        this.gate = gate;
        this.channel = FileChannel.open(
                outputFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        this.batchBuffer = ByteBuffer.allocateDirect(RECORD_SIZE_BYTES * BATCH_RECORDS);
        this.thread = new Thread(this::runLoop, "trace-writer");
        this.thread.setDaemon(true);
    }

    /** Starts the background draining thread. Optional — tests may call {@link #drainAndFlushOnce()} directly instead. */
    public void start() {
        started = true;
        thread.start();
    }

    private void runLoop() {
        while (running) {
            if (!drainAndFlushOnce()) {
                LockSupport.parkNanos(IDLE_BACKOFF_NANOS);
            }
        }
        // Final drain of anything published just before shutdown; loop since more than one
        // batch (BATCH_RECORDS) may be pending.
        while (drainAndFlushOnce()) {
            // keep draining until the ring buffer is empty
        }
    }

    /** Drains up to one batch and flushes it to disk. Returns whether any record was drained. */
    boolean drainAndFlushOnce() {
        batchBuffer.clear();
        final int drained = ringBuffer.drainTo(this::appendRecord, BATCH_RECORDS);
        if (drained == 0) {
            return false;
        }
        if (gate != null && !gate.shouldKeep()) {
            // Drained so the ring buffer never fills and producers keep publishing without loss; just not written.
            return true;
        }
        batchBuffer.flip();
        try {
            while (batchBuffer.hasRemaining()) {
                channel.write(batchBuffer);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return true;
    }

    private void appendRecord(
            final long selfId, final long parentId, final byte point, final long timestampNanos, final long threadId) {
        batchBuffer.putLong(selfId);
        batchBuffer.putLong(parentId);
        batchBuffer.put(point);
        batchBuffer.putLong(timestampNanos);
        // Appended last so the existing field offsets are unchanged; the stride is what moves.
        batchBuffer.putLong(threadId);
    }

    @Override
    public void close() throws IOException {
        running = false;
        if (started) {
            try {
                thread.join(Duration.ofSeconds(5).toMillis());
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else {
            // Never started: drain synchronously here, looping since more than one batch
            // (BATCH_RECORDS) may be pending.
            while (drainAndFlushOnce()) {
                // keep draining until the ring buffer is empty
            }
        }
        channel.close();
    }
}
