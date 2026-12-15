// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.support;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * A minimal polling monitor that reports files newly created under one or more directory trees.
 *
 * <p>Each observed directory is scanned recursively at a fixed interval and every regular file that was not present
 * in the previous scan is passed to the observer's callback. Within a directory, children are visited in name order,
 * so callbacks are delivered in a stable order. Observers present when {@link #start()} is called take a snapshot of
 * the existing files first, so only files created afterwards are reported; observers added while the monitor is
 * running start from an empty snapshot, so their existing files are reported on the first scan.
 *
 * <p>A callback that throws a {@link RuntimeException} is logged and does not stop polling. Once {@link #stop()} has
 * been called, no further callbacks are made, even if a callback swallows the interrupt used to wake the worker.
 */
final class StreamFileMonitor {
    private static final Logger log = LogManager.getLogger(StreamFileMonitor.class);

    private final long intervalMs;
    private final List<Observer> observers = new CopyOnWriteArrayList<>();
    private Worker worker;

    /**
     * A polling thread paired with its own stop flag, so a stopped worker can never be revived by a later
     * {@link #start()}.
     */
    private record Worker(@NonNull Thread thread, @NonNull AtomicBoolean stopped) {}

    private static final class Observer {
        private final File root;
        private final Consumer<File> onFileCreate;
        /**
         * The files seen by the last complete scan. Replaced only by compare-and-set against the snapshot a scan
         * started from, so a worker that was stopped mid-scan can never overwrite a newer snapshot taken by
         * {@link #initialize()} on restart.
         */
        private final AtomicReference<Set<File>> known = new AtomicReference<>(Set.of());

        private Observer(@NonNull final File root, @NonNull final Consumer<File> onFileCreate) {
            this.root = requireNonNull(root);
            this.onFileCreate = requireNonNull(onFileCreate);
        }

        private void initialize() {
            final Set<File> current = new HashSet<>();
            scan(root, current, file -> {}, () -> false);
            known.set(current);
        }

        private void checkAndNotify(@NonNull final BooleanSupplier stopped) {
            final Set<File> current = new HashSet<>();
            final Set<File> previous = known.get();
            final boolean completed = scan(
                    root,
                    current,
                    file -> {
                        if (!previous.contains(file)) {
                            try {
                                onFileCreate.accept(file);
                            } catch (final RuntimeException e) {
                                log.error("Failed to process new file {}", file, e);
                            }
                        }
                    },
                    stopped);
            if (completed) {
                known.compareAndSet(previous, current);
            }
        }

        /**
         * Scans {@code dir} recursively, stopping early once {@code stopped} returns {@code true}.
         *
         * @return {@code true} if the whole tree was scanned, {@code false} if the scan stopped early
         */
        private static boolean scan(
                @NonNull final File dir,
                @NonNull final Set<File> seen,
                @NonNull final Consumer<File> onFile,
                @NonNull final BooleanSupplier stopped) {
            final File[] children = dir.listFiles();
            if (children == null) {
                return true;
            }
            Arrays.sort(children);
            for (final File child : children) {
                if (stopped.getAsBoolean()) {
                    return false;
                }
                if (child.isDirectory()) {
                    if (!scan(child, seen, onFile, stopped)) {
                        return false;
                    }
                } else if (child.isFile()) {
                    seen.add(child);
                    onFile.accept(child);
                }
            }
            // A stop during the last callback also makes the scan incomplete
            return !stopped.getAsBoolean();
        }
    }

    StreamFileMonitor(final long intervalMs) {
        this.intervalMs = intervalMs;
    }

    /**
     * Adds a directory tree to observe.
     *
     * @param root the root directory to observe
     * @param onFileCreate called for each newly created regular file under {@code root}
     */
    void addObserver(@NonNull final File root, @NonNull final Consumer<File> onFileCreate) {
        observers.add(new Observer(root, onFileCreate));
    }

    /** Removes all observers. */
    void removeAllObservers() {
        observers.clear();
    }

    /**
     * Starts the polling thread.
     *
     * @throws IllegalStateException if the monitor is already running
     */
    synchronized void start() {
        if (worker != null) {
            throw new IllegalStateException("Monitor is already running");
        }
        observers.forEach(Observer::initialize);
        final var stopped = new AtomicBoolean();
        final var thread = new Thread(() -> run(stopped), "stream-file-monitor");
        thread.setDaemon(true);
        worker = new Worker(thread, stopped);
        thread.start();
    }

    /**
     * Stops the polling thread and waits up to one polling interval for it to finish. No callbacks are made after
     * this method returns, except for one that was already in progress.
     *
     * @throws IllegalStateException if the monitor is not running
     */
    synchronized void stop() {
        if (worker == null) {
            throw new IllegalStateException("Monitor is not running");
        }
        final var stopping = worker;
        worker = null;
        stopping.stopped().set(true);
        stopping.thread().interrupt();
        try {
            stopping.thread().join(intervalMs);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run(@NonNull final AtomicBoolean stopped) {
        while (!stopped.get()) {
            for (final var observer : observers) {
                if (stopped.get()) {
                    return;
                }
                observer.checkAndNotify(stopped::get);
            }
            try {
                Thread.sleep(intervalMs);
            } catch (final InterruptedException e) {
                // Woken by stop(), which sets the flag first; any other interrupt just ends this sleep early
            }
        }
    }
}
