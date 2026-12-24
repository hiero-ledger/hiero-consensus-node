// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import org.hiero.base.concurrent.pool.StandardWorkGroup;

/// Measures the CPU that [AsyncOutputStream] and [AsyncInputStream] threads use while they wait, in the cases a
/// reconnect gets into when one side is slower than the other. This isn't a JMH benchmark: JMH measures the
/// benchmark threads, while here the cost is in the threads that wait. Run one scenario per JVM, so that threads
/// left over from one scenario don't take CPU from the next:
///
/// ```
/// java -cp swirlds-virtualmap-<version>-jmh.jar com.swirlds.virtualmap.sync.streams.AsyncStreamsWaitCpu \
///     STALLED_PRODUCERS [threads] [windows] [windowMillis] [consumerYieldStrategy]
/// ```
///
/// For every window, it prints the CPU time of the waiting threads divided by the window length, in cores, then
/// the mean, min and max. Run it on Linux: on Windows, short parks take a whole timer tick, which hides their cost.
///
/// Scenarios:
/// - `STALLED_PRODUCERS`: the writer is blocked in a socket write, its queue is full, and `threads` producers wait in
///   [AsyncOutputStream#sendAsync(byte[])]. The teacher's receive threads, while the learner is stalled.
/// - `SLOW_WRITER`: like `STALLED_PRODUCERS`, but every write to the socket takes about 1 ms, so the queue is full and
///   the writer still takes a message every few milliseconds.
/// - `IDLE_WRITER`: nothing to send, the writer waits for messages.
/// - `FULL_READER`: messages keep arriving, but no one takes them, so the reader waits while its queue is full. The
///   learner's reader while its receive threads are behind, and the teacher's while its receive threads are stalled.
/// - `IDLE_CONSUMERS`: no messages arrive, and `threads` consumers wait in
///   [AsyncInputStream#readOrWait(YieldStrategy)], with the given strategy, [YieldStrategy#BACK_OFF] by default, like
///   the receive tasks. The teacher's receive threads while the learner is slow to send requests, and the learner's
///   while the teacher is slow.
public final class AsyncStreamsWaitCpu {

    private enum Scenario {
        STALLED_PRODUCERS,
        SLOW_WRITER,
        IDLE_WRITER,
        FULL_READER,
        IDLE_CONSUMERS
    }

    // Same as the default asyncStreamBufferSize of the learner and teacher sync configs
    private static final int QUEUE_SIZE = 10_000;
    private static final int MESSAGE_SIZE = 16;
    private static final Duration FLUSH_INTERVAL = Duration.ofMillis(8);
    // Long enough not to time out during a measurement
    private static final Duration TIMEOUT = Duration.ofHours(1);
    private static final long WARMUP_MILLIS = 3_000;

    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private AsyncStreamsWaitCpu() {}

    public static void main(final String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: AsyncStreamsWaitCpu <scenario> [threads=16] [windows=5] [windowMillis=2000]"
                    + " [consumerYieldStrategy=BACK_OFF]");
            System.err.println("Scenarios: " + List.of(Scenario.values()));
            System.exit(2);
        }
        final Scenario scenario = Scenario.valueOf(args[0].toUpperCase(Locale.ROOT));
        final int threads = (args.length > 1) ? Integer.parseInt(args[1]) : 16;
        final int windows = (args.length > 2) ? Integer.parseInt(args[2]) : 5;
        final long windowMillis = (args.length > 3) ? Long.parseLong(args[3]) : 2_000;
        final YieldStrategy consumerYield =
                (args.length > 4) ? YieldStrategy.valueOf(args[4].toUpperCase(Locale.ROOT)) : YieldStrategy.BACK_OFF;
        if (!THREADS.isThreadCpuTimeSupported()) {
            throw new IllegalStateException("Thread CPU time isn't supported");
        }
        THREADS.setThreadCpuTimeEnabled(true);

        final List<Thread> waiting = new ArrayList<>();
        final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "wait-cpu");
        switch (scenario) {
            case STALLED_PRODUCERS -> startProducers(workGroup, new BlockedOutput(), threads, waiting);
            case SLOW_WRITER -> startProducers(workGroup, new SlowOutput(), threads, waiting);
            case IDLE_WRITER -> startWriter(workGroup, OutputStream.nullOutputStream());
            case FULL_READER -> startReader(workGroup, new EndlessMessages());
            case IDLE_CONSUMERS -> startConsumers(workGroup, threads, consumerYield, waiting);
        }
        Thread.sleep(WARMUP_MILLIS);
        // The stream's own thread runs in the work group's pool. It's found by its task name once it's running
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            final String name = thread.getName();
            if (name.contains("async-output-stream") || name.contains("async-input-stream")) {
                waiting.add(thread);
            }
        }

        System.out.printf(
                "%s: threads=%d, consumer yield=%s, waiting threads measured=%d, %d windows of %d ms%n",
                scenario, threads, consumerYield, waiting.size(), windows, windowMillis);
        final double[] cores = new double[windows];
        for (int i = 0; i < windows; i++) {
            final long cpuBefore = cpuNanos(waiting);
            final long wallBefore = System.nanoTime();
            Thread.sleep(windowMillis);
            final long cpu = cpuNanos(waiting) - cpuBefore;
            final long wall = System.nanoTime() - wallBefore;
            cores[i] = (double) cpu / wall;
            System.out.printf("  window %d: %.4f cores%n", i + 1, cores[i]);
        }
        double sum = 0;
        double min = Double.MAX_VALUE;
        double max = 0;
        for (final double c : cores) {
            sum += c;
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        System.out.printf(
                "RESULT %s threads=%d: mean %.4f cores (min %.4f, max %.4f)%n",
                scenario, threads, sum / windows, min, max);
        // The streams wait forever by design, so there is no clean way to stop them
        System.exit(0);
    }

    private static long cpuNanos(final List<Thread> threads) {
        long sum = 0;
        for (final Thread thread : threads) {
            final long cpu = THREADS.getThreadCpuTime(thread.threadId());
            if (cpu > 0) {
                sum += cpu;
            }
        }
        return sum;
    }

    private static AsyncOutputStream startWriter(final StandardWorkGroup workGroup, final OutputStream output) {
        final AsyncOutputStream out =
                new AsyncOutputStream(new DataOutputStream(output), QUEUE_SIZE, FLUSH_INTERVAL, TIMEOUT);
        out.start(workGroup);
        return out;
    }

    private static void startProducers(
            final StandardWorkGroup workGroup,
            final OutputStream output,
            final int threads,
            final List<Thread> waiting) {
        final AsyncOutputStream out = startWriter(workGroup, output);
        for (int i = 0; i < threads; i++) {
            final Thread producer = new Thread(
                    () -> {
                        try {
                            while (true) {
                                out.sendAsync(new byte[MESSAGE_SIZE]);
                            }
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    "producer-" + i);
            producer.setDaemon(true);
            producer.start();
            waiting.add(producer);
        }
    }

    private static AsyncInputStream startReader(final StandardWorkGroup workGroup, final InputStream input) {
        final AsyncInputStream in =
                new AsyncInputStream(new DataInputStream(input), QUEUE_SIZE, TIMEOUT, Integer.MAX_VALUE);
        in.start(workGroup);
        return in;
    }

    private static void startConsumers(
            final StandardWorkGroup workGroup,
            final int threads,
            final YieldStrategy yield,
            final List<Thread> waiting) {
        final AsyncInputStream in = startReader(workGroup, new BlockedInput());
        for (int i = 0; i < threads; i++) {
            final Thread consumer = new Thread(
                    () -> {
                        while (in.readOrWait(yield) != null) {
                            // No messages arrive
                        }
                    },
                    "consumer-" + i);
            consumer.setDaemon(true);
            consumer.start();
            waiting.add(consumer);
        }
    }

    /// A socket whose peer doesn't read: every write blocks.
    private static final class BlockedOutput extends OutputStream {
        private final CountDownLatch never = new CountDownLatch(1);

        @Override
        public void write(final int b) throws InterruptedIOException {
            block();
        }

        @Override
        public void write(final byte[] b, final int off, final int len) throws InterruptedIOException {
            block();
        }

        private void block() throws InterruptedIOException {
            try {
                never.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
    }

    /// A socket whose peer reads slowly: every write takes about 1 ms.
    private static final class SlowOutput extends OutputStream {
        @Override
        public void write(final int b) {
            LockSupport.parkNanos(1_000_000);
        }

        @Override
        public void write(final byte[] b, final int off, final int len) {
            LockSupport.parkNanos(1_000_000);
        }
    }

    /// A socket whose peer sends nothing: every read blocks.
    private static final class BlockedInput extends InputStream {
        private final CountDownLatch never = new CountDownLatch(1);

        @Override
        public int read() throws InterruptedIOException {
            try {
                never.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            return -1;
        }
    }

    /// A socket that delivers messages of [#MESSAGE_SIZE] bytes, endlessly: a one-byte varint length, then zeros.
    private static final class EndlessMessages extends InputStream {
        private int position = 0;

        @Override
        public int read() {
            final int b = (position == 0) ? MESSAGE_SIZE : 0;
            position = (position + 1) % (MESSAGE_SIZE + 1);
            return b;
        }

        @Override
        public int read(final byte[] b, final int off, final int len) {
            for (int i = 0; i < len; i++) {
                b[off + i] = (byte) read();
            }
            return len;
        }
    }
}
