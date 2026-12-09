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
 */
final class StreamFileMonitor {
    private static final Logger log = LogManager.getLogger(StreamFileMonitor.class);

    private final long intervalMs;
    private final List<Observer> observers = new CopyOnWriteArrayList<>();
    private Thread thread;

    private static final class Observer {
        private final File root;
        private final Consumer<File> onFileCreate;
        private Set<File> known = Set.of();

        private Observer(@NonNull final File root, @NonNull final Consumer<File> onFileCreate) {
            this.root = requireNonNull(root);
            this.onFileCreate = requireNonNull(onFileCreate);
        }

        private void initialize() {
            final Set<File> current = new HashSet<>();
            scan(root, current, file -> {});
            known = current;
        }

        private void checkAndNotify() {
            final Set<File> current = new HashSet<>();
            final Set<File> previous = known;
            scan(root, current, file -> {
                if (!previous.contains(file)) {
                    try {
                        onFileCreate.accept(file);
                    } catch (final RuntimeException e) {
                        log.error("Failed to process new file {}", file, e);
                    }
                }
            });
            known = current;
        }

        private static void scan(
                @NonNull final File dir, @NonNull final Set<File> seen, @NonNull final Consumer<File> onFile) {
            final File[] children = dir.listFiles();
            if (children == null) {
                return;
            }
            Arrays.sort(children);
            for (final File child : children) {
                if (child.isDirectory()) {
                    scan(child, seen, onFile);
                } else if (child.isFile()) {
                    seen.add(child);
                    onFile.accept(child);
                }
            }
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
        if (thread != null) {
            throw new IllegalStateException("Monitor is already running");
        }
        observers.forEach(Observer::initialize);
        thread = new Thread(this::run, "stream-file-monitor");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Stops the polling thread and waits for it to finish.
     *
     * @throws IllegalStateException if the monitor is not running
     */
    synchronized void stop() {
        if (thread == null) {
            throw new IllegalStateException("Monitor is not running");
        }
        final var running = thread;
        thread = null;
        running.interrupt();
        try {
            running.join(intervalMs);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        while (!Thread.currentThread().isInterrupted()) {
            observers.forEach(Observer::checkAndNotify);
            try {
                Thread.sleep(intervalMs);
            } catch (final InterruptedException e) {
                return;
            }
        }
    }
}
