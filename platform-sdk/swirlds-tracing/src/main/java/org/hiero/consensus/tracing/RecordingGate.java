// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongSupplier;

/**
 * Decides whether the {@link TraceWriter} keeps the records it drains. Without a gate every record from JVM start to
 * shutdown goes to disk, which is fine for a 10-minute local run but not for a longevity test of several hours on
 * every node: the file would grow by gigabytes an hour, and post-processing loads each node's whole file into memory.
 *
 * <p>With a gate the writer drains and discards until a start file appears, records for the number of seconds written
 * in that file (or {@code defaultSeconds} if it holds no number), then discards again for the rest of the run. A test
 * harness opens the window by creating the file on every node at the moment it wants to capture, such as when the load
 * generator reports a given order count; the window closes on its own, so a harness that dies cannot leave it open.
 *
 * <p>Only the writer thread calls {@link #shouldKeep()}, so no state here needs to be thread-safe. The file is looked
 * for at most once per {@code pollNanos}: a drain loop that runs every 100 microseconds must not stat a file each time.
 */
public final class RecordingGate {

    private enum State {
        WAITING,
        RECORDING,
        DONE
    }

    private final Path startFile;
    private final long defaultSeconds;
    private final long pollNanos;
    private final LongSupplier nanoTime;

    private State state = State.WAITING;
    private long nextPollNanos;
    private long recordUntilNanos;

    public RecordingGate(Path startFile, long defaultSeconds, long pollNanos, LongSupplier nanoTime) {
        this.startFile = startFile;
        this.defaultSeconds = defaultSeconds;
        this.pollNanos = pollNanos;
        this.nanoTime = nanoTime;
        this.nextPollNanos = nanoTime.getAsLong();
    }

    /**
     * The gate the system properties ask for, or {@code null} when {@code entente.tracing.startFile} is not set, which
     * keeps every record as before.
     */
    public static RecordingGate fromSystemProperties() {
        String startFile = System.getProperty("entente.tracing.startFile");
        if (startFile == null || startFile.isBlank()) {
            return null;
        }
        long seconds = Long.getLong("entente.tracing.recordSeconds", 60L);
        return new RecordingGate(Path.of(startFile), seconds, 100_000_000L, System::nanoTime);
    }

    /** Whether the records drained now should be written. */
    public boolean shouldKeep() {
        long now = nanoTime.getAsLong();
        switch (state) {
            case WAITING -> {
                if (now - nextPollNanos < 0) {
                    return false;
                }
                nextPollNanos = now + pollNanos;
                if (!Files.exists(startFile)) {
                    return false;
                }
                recordUntilNanos = now + secondsIn(startFile) * 1_000_000_000L;
                state = State.RECORDING;
                return true;
            }
            case RECORDING -> {
                if (now - recordUntilNanos < 0) {
                    return true;
                }
                state = State.DONE;
                return false;
            }
            default -> {
                return false;
            }
        }
    }

    /** Whether the window has been open and has closed, so nothing more will be written. */
    public boolean isDone() {
        return state == State.DONE;
    }

    private long secondsIn(Path file) {
        try {
            String content = Files.readString(file).trim();
            if (!content.isEmpty()) {
                long seconds = Long.parseLong(content);
                if (seconds > 0) {
                    return seconds;
                }
            }
        } catch (IOException | NumberFormatException e) {
            // An unreadable or non-numeric file still opens the window, for the default length.
        }
        return defaultSeconds;
    }
}
