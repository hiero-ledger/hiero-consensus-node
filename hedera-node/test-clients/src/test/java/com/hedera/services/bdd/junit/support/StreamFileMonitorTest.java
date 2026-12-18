// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.support;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StreamFileMonitorTest {
    private static final long INTERVAL_MS = 10L;
    private static final long TIMEOUT_MS = 10_000L;
    /** Long enough for many polling cycles, used to check that something does not happen. */
    private static final long QUIET_PERIOD_MS = 20 * INTERVAL_MS;

    @TempDir
    private Path dir;

    @TempDir
    private Path staging;

    private final StreamFileMonitor monitor = new StreamFileMonitor(INTERVAL_MS);
    private final List<String> reported = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopMonitor() {
        try {
            monitor.stop();
        } catch (final IllegalStateException ignore) {
            // already stopped by the test
        }
    }

    @Test
    void reportsOnlyFilesCreatedAfterStart() throws Exception {
        write("existing.txt");
        monitor.addObserver(dir.toFile(), this::record);
        monitor.start();

        write("new.txt");
        Files.createDirectories(dir.resolve("sub"));
        write("sub/nested.txt");

        awaitReported("new.txt", "nested.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("new.txt", "nested.txt"), List.copyOf(reported));
    }

    @Test
    void stopAndRestartLifecycle() throws Exception {
        monitor.addObserver(dir.toFile(), this::record);
        assertThrows(IllegalStateException.class, monitor::stop);
        monitor.start();
        assertThrows(IllegalStateException.class, monitor::start);

        write("first.txt");
        awaitReported("first.txt");
        monitor.stop();

        write("whileStopped.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("first.txt"), List.copyOf(reported));

        // Restarting snapshots the files present at start, so the file written while stopped is not reported
        monitor.start();
        write("afterRestart.txt");
        awaitReported("first.txt", "afterRestart.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("first.txt", "afterRestart.txt"), List.copyOf(reported));
    }

    @Test
    void observerAddedWhileRunningReportsExistingFiles() throws Exception {
        final Path other = Files.createDirectories(dir.resolve("other"));
        Files.writeString(other.resolve("preexisting.txt"), "x");
        monitor.addObserver(Files.createDirectories(dir.resolve("first")).toFile(), this::record);
        monitor.start();

        monitor.addObserver(other.toFile(), this::record);

        awaitReported("preexisting.txt");
    }

    @Test
    void throwingCallbackDoesNotStopPolling() throws Exception {
        monitor.addObserver(dir.toFile(), file -> {
            record(file);
            if (file.getName().equals("bad.txt")) {
                throw new IllegalStateException("callback failure");
            }
        });
        monitor.start();

        write("bad.txt");
        awaitReported("bad.txt");
        write("good.txt");
        awaitReported("bad.txt", "good.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("bad.txt", "good.txt"), List.copyOf(reported));
    }

    @Test
    void callbackSwallowingInterruptDoesNotKeepOldWorkerAlive() throws Exception {
        final var inCallback = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        monitor.addObserver(dir.toFile(), file -> {
            record(file);
            if (file.getName().equals("a-block.txt")) {
                inCallback.countDown();
                // Swallow the interrupt from stop() without restoring the flag, as a careless callback might
                while (true) {
                    try {
                        release.await();
                        return;
                    } catch (final InterruptedException ignore) {
                        // deliberately not restoring the interrupt flag
                    }
                }
            }
        });
        monitor.start();

        // Move both files in at once so they appear in the same scan; "a-block.txt" sorts first and blocks the worker
        final Path batch = Files.createDirectories(staging.resolve("batch"));
        Files.writeString(batch.resolve("a-block.txt"), "a");
        Files.writeString(batch.resolve("b-later.txt"), "b");
        Files.move(batch, dir.resolve("batch"), StandardCopyOption.ATOMIC_MOVE);
        assertTrue(inCallback.await(TIMEOUT_MS, MILLISECONDS));
        monitor.stop();
        release.countDown();

        // The stopped worker must neither finish its scan nor keep polling
        write("c-afterStop.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("a-block.txt"), List.copyOf(reported));

        // A restart runs a single new worker, so new files are reported exactly once
        monitor.start();
        write("d-afterRestart.txt");
        awaitReported("a-block.txt", "d-afterRestart.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("a-block.txt", "d-afterRestart.txt"), List.copyOf(reported));
    }

    @Test
    void stoppedWorkerDoesNotOverwriteSnapshotTakenOnRestart() throws Exception {
        final var inCallback = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        // The same observer stays registered across stop() and start(), so start() takes a new snapshot of it
        monitor.addObserver(dir.toFile(), file -> {
            record(file);
            if (file.getName().equals("last.txt")) {
                inCallback.countDown();
                // Keep blocking through the interrupt from stop(), so the old worker finishes only after start()
                boolean interrupted = false;
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (final InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        monitor.start();

        // The only new file, so the worker blocks in the callback for the last entry of its scan
        write("last.txt");
        assertTrue(inCallback.await(TIMEOUT_MS, MILLISECONDS));
        monitor.stop();
        write("whileStopped.txt");
        // The restart snapshot includes "whileStopped.txt"; the stopped worker must not replace it with its own
        monitor.start();
        release.countDown();

        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("last.txt"), List.copyOf(reported));
        write("afterRestart.txt");
        awaitReported("last.txt", "afterRestart.txt");
        MILLISECONDS.sleep(QUIET_PERIOD_MS);
        assertEquals(List.of("last.txt", "afterRestart.txt"), List.copyOf(reported));
    }

    private void record(final File file) {
        reported.add(file.getName());
    }

    private void write(final String relativePath) throws IOException {
        Files.writeString(dir.resolve(relativePath), relativePath);
    }

    private void awaitReported(final String... names) throws InterruptedException {
        final var expected = List.of(names);
        awaitCondition(() -> reported.containsAll(expected), "files " + expected + " to be reported, got " + reported);
    }

    private static void awaitCondition(final BooleanSupplier condition, final String description)
            throws InterruptedException {
        final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out waiting for " + description);
            }
            MILLISECONDS.sleep(INTERVAL_MS);
        }
    }
}
