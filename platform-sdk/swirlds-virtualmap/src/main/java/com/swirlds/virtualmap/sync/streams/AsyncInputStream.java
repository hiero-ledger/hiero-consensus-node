// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;
import static org.hiero.base.concurrent.SpinThenParkBackoff.backOff;

import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.stream.ReadableStreamingData;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.time.Duration;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.SpinThenParkBackoff;
import org.hiero.base.concurrent.pool.StandardWorkGroup;

/**
 * <p>
 * Allows a thread to asynchronously read length-prefixed byte array messages from a stream.
 * </p>
 *
 * <p>
 * A background thread continuously reads messages from the underlying {@link DataInputStream}
 * and enqueues them as raw {@code byte[]} arrays. Consumers retrieve messages via
 * {@link #readOrWait(YieldStrategy)}, which blocks (with the caller-chosen yield strategy)
 * until a message is available or the stream is permanently done. There is no timeout for readers,
 * because this class intended to be used with socket input stream, which should have a timeout.
 * </p>
 *
 * <p>
 * This object is thread safe. Multiple consumers may call {@link #readOrWait(YieldStrategy)} in parallel.
 * </p>
 *
 * <p>
 * Lifecycle is tracked by {@link Status}: {@link Status#NOT_STARTED} → {@link Status#RUNNING} (set by a successful
 * {@link #start(StandardWorkGroup)}) → {@link Status#DONE} (set by the background thread when it exits — end of
 * stream marker, read failure, or interrupt). Shutdown is driven by the end of stream marker (see
 * {@link AsyncOutputStream#END_OF_STREAM}), by a read failure (the stream ends early, a socket timeout, a malformed
 * message length, etc.), or by an interrupt
 * delivered through {@link StandardWorkGroup}.
 * A read failure is reported through the work group rather than the status, so {@link Status#DONE} does not
 * distinguish clean shutdown from a failure.
 * </p>
 */
public class AsyncInputStream {

    private static final Logger logger = LogManager.getLogger(AsyncInputStream.class);

    private static final String THREAD_NAME = "async-input-stream";

    /**
     * The reader waits for room in a full queue with {@link SpinThenParkBackoff}: parks grow up to
     * {@code 1µs << 10}, about 1ms. The consumers may be stalled for a long time, for example by the learner's
     * flusher, and the reader shouldn't use a core while they are. A full queue holds plenty of work for the
     * consumers, so reading again up to 1ms late slows nothing down.
     */
    private static final int READER_MAX_PARK_SHIFT = 10;

    /** Lifecycle states of the background reader thread. Transitions are monotonic. */
    public enum Status {
        /** {@link #start(StandardWorkGroup)} has not been called yet. */
        NOT_STARTED,
        /** The background reader thread is running and may be enqueuing messages. */
        RUNNING,
        /** The background reader thread has exited (clean EOF, I/O error, or interrupt). */
        DONE
    }

    // Reads both message lengths and messages. It doesn't buffer, the base stream does
    private final ReadableStreamingData input;

    private final Queue<byte[]> inputQueue = new ConcurrentLinkedQueue<>();

    // Tracking queue size with an atomic avoids the O(n) walk that
    // ConcurrentLinkedQueue.size() performs on every enqueue.
    private final AtomicInteger inputQueueSize = new AtomicInteger(0);

    // Single writer per transition: start() sets RUNNING atomically; the background
    // thread sets DONE on exit.
    private final AtomicReference<Status> status = new AtomicReference<>(Status.NOT_STARTED);

    private final int queueSizeThreshold;

    private final long timeoutNanos;

    private final int maxMessageSizeBytes;

    /**
     * Create a new async input stream.
     *
     * @param inputStream           the base stream to read from
     * @param queueSizeThreshold    max size of the queue for reader thread backpressure
     * @param timeout               maximum time {@link #readOrWait(YieldStrategy)} will wait when the buffer is full;
     *                              must be non-null and positive
     */
    public AsyncInputStream(
            @NonNull final DataInputStream inputStream,
            final int queueSizeThreshold,
            @NonNull final Duration timeout,
            final int maxMessageSizeBytes) {
        this.input = new ReadableStreamingData(Objects.requireNonNull(inputStream, "inputStream must not be null"));
        Objects.requireNonNull(timeout, "timeout must not be null");

        if (queueSizeThreshold <= 0) {
            throw new IllegalArgumentException("queueSizeThreshold must be greater than 0");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (maxMessageSizeBytes <= 0) {
            throw new IllegalArgumentException("maxMessageSizeBytes must be greater than 0");
        }

        this.queueSizeThreshold = queueSizeThreshold;
        this.timeoutNanos = timeout.toNanos();
        this.maxMessageSizeBytes = maxMessageSizeBytes;
    }

    /**
     * Start the background thread that reads from the input stream and populates the internal queue.
     * This method can be called only once.
     *
     * @throws IllegalStateException if background thread is already started or terminated
     * @throws RuntimeException if background thread cannot be submitted for execution
     */
    public void start(final @NonNull StandardWorkGroup workGroup) {
        Objects.requireNonNull(workGroup, "workGroup must not be null");

        if (!status.compareAndSet(Status.NOT_STARTED, Status.RUNNING)) {
            throw new IllegalStateException("Stream status has already been set: " + status.get());
        }

        try {
            workGroup.fork(THREAD_NAME, this::run);
        } catch (Exception e) {
            status.set(Status.DONE);
            throw e;
        }
    }

    /**
     * Background thread loop. Continuously reads length-prefixed messages from the stream and
     * enqueues them, until {@link AsyncOutputStream#END_OF_STREAM}. See {@link AsyncOutputStream} for the frame
     * format.
     */
    private void run() {
        logger.debug(RECONNECT.getMarker(), "Background reader thread started");

        try {
            while (!Thread.currentThread().isInterrupted()) {
                final int len = readLength();
                if (len == AsyncOutputStream.END_OF_STREAM) {
                    logger.info(RECONNECT.getMarker(), "Async input stream is done");
                    return;
                } else if (len < 0) {
                    throw new MerkleSynchronizationException("Wrong message size: " + len);
                } else if (len > maxMessageSizeBytes) {
                    throw new MerkleSynchronizationException(
                            "Message size exceeds maximum size of " + maxMessageSizeBytes + " bytes");
                }

                final byte[] messageBytes = new byte[len];
                // PBJ returns fewer bytes, rather than throwing, when the stream ends
                if (input.readBytes(messageBytes) < len) {
                    throw new EOFException("Stream ended inside a message of " + len + " bytes");
                }
                inputQueue.add(messageBytes);

                if (inputQueueSize.incrementAndGet() >= queueSizeThreshold) {
                    int backoffStep = 0;
                    while (inputQueueSize.get() >= queueSizeThreshold
                            && !Thread.currentThread().isInterrupted()) {
                        backoffStep = backOff(backoffStep, READER_MAX_PARK_SHIFT);
                    }
                }
            }
        } catch (final IOException e) {
            logger.warn(RECONNECT.getMarker(), "Async input stream failed due to I/O error", e);
            throw new UncheckedIOException(e);
        } catch (final UncheckedIOException e) {
            logger.warn(RECONNECT.getMarker(), "Async input stream failed due to I/O error", e);
            throw e;
        } catch (final DataEncodingException e) {
            logger.warn(RECONNECT.getMarker(), "Async input stream read a malformed message length", e);
            throw e;
        } finally {
            status.set(Status.DONE);
            logger.debug(RECONNECT.getMarker(), "Background reader thread stopped");
        }
    }

    /**
     * Reads a message length, a protobuf varint, or {@link AsyncOutputStream#END_OF_STREAM}.
     *
     * @return the message length or the end of stream marker. Other values are invalid
     * @throws EOFException if the stream ends inside the length
     * @throws DataEncodingException if the length isn't a varint
     */
    private int readLength() throws EOFException {
        try {
            return input.readVarInt(false);
        } catch (final BufferUnderflowException e) {
            // PBJ signals the end of the data with an unchecked exception that has no message
            final EOFException eof = new EOFException("Stream ended inside a message length");
            eof.initCause(e);
            throw eof;
        }
    }

    /**
     * @return current lifecycle status of the background reader thread. Visible for tests.
     */
    Status getStatus() {
        return status.get();
    }

    /**
     * @return current input queue size
     */
    int getQueueSize() {
        return inputQueueSize.get();
    }

    /**
     * Non-blocking poll of the internal queue.
     *
     * @return the next message bytes, or {@code null} if the queue is empty
     */
    @Nullable
    private byte[] readOrNull() {
        final byte[] msg = inputQueue.poll();
        if (msg != null) {
            inputQueueSize.decrementAndGet();
        }
        return msg;
    }

    /**
     * Read the next raw message bytes from the queue, waiting with the given yield strategy until
     * a message is available, the background reader has finished and drained, or the calling
     * thread is interrupted.
     *
     * @param yield how the calling thread should wait between polls
     * @return the next message bytes, or {@code null} if the caller was interrupted or the stream is permanently done and no messages available in the queue
     * @throws MerkleSynchronizationException if timeout on waiting for the message when buffer is empty
     */
    @Nullable
    public byte[] readOrWait(@NonNull final YieldStrategy yield) {
        final long start = System.nanoTime();
        int yieldStep = 0;
        while (!Thread.currentThread().isInterrupted()) {
            final byte[] msg = readOrNull();
            if (msg != null) {
                return msg;
            }
            if (status.get() != Status.RUNNING) {
                // Drain race: the producer may have enqueued one final message
                // between our last poll and the background reader transitioning to done as it exits.
                return readOrNull();
            }
            yieldStep = yield.yield(yieldStep);
            if (System.nanoTime() - start > timeoutNanos) {
                throw new MerkleSynchronizationException("Timed out waiting for message from the input stream");
            }
        }
        return null;
    }
}
