// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;
import static org.hiero.base.concurrent.SpinThenParkBackoff.SPIN_LIMIT;
import static org.hiero.base.concurrent.SpinThenParkBackoff.backOff;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.stream.WritableStreamingData;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.jctools.queues.MpscVarHandleArrayQueue;
import org.hiero.base.concurrent.pool.StandardWorkGroup;

/// Allows producer threads to asynchronously send length-prefixed messages over a stream.
///
/// A background thread continuously dequeues messages from an internal bounded buffer, serializes each one with
/// the [Codec] into a reused buffer, and writes it as a length-prefixed frame to the underlying
/// [DataOutputStream]: the message length as a protobuf varint, then the message. [#END_OF_STREAM] in place of a
/// length ends the stream. Producers only queue messages, so the stream allocates no buffer per message, and a
/// message must not change once it's sent.
/// Producers enqueue messages with [#sendAsync(Object)] (which waits while the buffer is full, and fails once
/// the writer has taken no message for `timeout`) and signal end-of-stream by calling [#done()]. After
/// [#done()], the background thread drains any remaining queued messages, writes the end of stream marker,
/// flushes, and exits.
///
/// This object is thread safe. Multiple producers may call [#sendAsync(Object)] in parallel and
/// messages enqueued by a single producer are written to the stream in submission order. Ordering
/// across producers is not guaranteed beyond what the underlying multi-producer queue provides.
///
/// Lifecycle is tracked by [Status]: [Status#NOT_STARTED] → [Status#RUNNING] (set by
/// [#start(StandardWorkGroup)]) → [Status#FINISHING] (set by [#done()], while the background thread
/// is still draining) → [Status#DONE] (set by the background thread when it exits — drain
/// complete or I/O error). [#done()] only signals; observers wait for actual termination via the
/// [StandardWorkGroup]. [#sendAsync(Object)] only accepts new work while the status is
/// [Status#RUNNING]; any call during [Status#FINISHING] or after fails with
/// [IllegalStateException]. An I/O error is reported through the work group rather than the
/// status, so [Status#DONE] does not distinguish clean shutdown from a failure.
///
/// @param <T> the message type
public class AsyncOutputStream<T> {

    private static final Logger logger = LogManager.getLogger(AsyncOutputStream.class);

    private static final String THREAD_NAME = "async-output-stream";

    /// Written in place of a message length to end the stream. Like any negative protobuf `int32`, it takes
    /// 10 bytes on the wire, once per stream.
    public static final int END_OF_STREAM = -1;

    /// Initial size of the frame buffer. It grows when a frame doesn't fit, see [#writeMessage(Object)].
    private static final int INITIAL_FRAME_BUFFER_SIZE = 1024;

    /// The largest array size the JVM reliably allocates.
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    /// Lifecycle states of the background writer thread. Transitions are monotonic.
    public enum Status {
        /// [#start(StandardWorkGroup)] has not been called yet.
        NOT_STARTED,
        /// The background writer thread is running and [#sendAsync(Object)] accepts new work.
        RUNNING,
        /// [#done()] has been called; the background thread is draining the queue before exit.
        FINISHING,
        /// The background writer thread has exited (drain complete, I/O error, or interrupt).
        DONE
    }

    /// Writes both message lengths and messages. It doesn't buffer, the base stream does. Used only by the
    /// background writer thread.
    private final WritableStreamingData output;

    /// Measures and writes messages on the background writer thread.
    private final Codec<T> codec;

    /// Holds one frame, the message length and the message, so it's written to [#output] in one call. Reused
    /// for all messages and replaced by a larger one when a frame doesn't fit. Used only by the background
    /// writer thread, which [#start] runs at most once, so it needs no synchronization. Callers of [#sendAsync]
    /// only queue messages and never touch it.
    private byte[] frameBytes = new byte[INITIAL_FRAME_BUFFER_SIZE];

    /// Wraps [#frameBytes], to serialize messages into it.
    private BufferedData frameBuffer = BufferedData.wrap(frameBytes);

    /// Bounded buffer providing backpressure for [#sendAsync(Object)]. Multi-producer / single-consumer:
    /// any thread may `offer` (via [#sendAsync]); ONLY the background writer thread ([#run()])
    /// may call `poll`/`peek`/`relaxedPoll`/`drain`/`clear`/`iterator`.
    /// A second consumer silently corrupts the queue. `size()` is approximate: metrics only.
    /// Effective capacity is the next power of two `>= bufferSize`, because the lock-free ring buffer
    /// indexes slots with a bit mask. The default `asyncStreamBufferSize` of 10000 therefore gives 16384
    /// slots. That default has no strict derivation, so the larger capacity is accepted instead of
    /// enforcing the exact bound with `offerIfBelowThreshold`.
    private final MpscVarHandleArrayQueue<T> outputQueue;

    // Backoff caps for SpinThenParkBackoff. The values are heuristics, not derived from a model;
    // OutputQueueBench (base-concurrent) was used to check that they don't limit throughput.

    /// Producers waiting for space: parks grow 1µs, 2µs, ... up to `1µs << 7` (128µs). A slot frees up
    /// as soon as the writer takes one message, so producers must notice quickly; 128µs keeps that delay
    /// small while 16 waiting producers don't burn CPU. With this cap the slow-consumer benchmark still runs
    /// the writer at its full rate.
    private static final int PRODUCER_MAX_PARK_SHIFT = 7;
    /// Idle writer: parks grow up to `1µs << 10` (about 1ms). It must stay well below `flushInterval`
    /// (8ms by default), the delay already accepted for buffered data, so waking up to 1ms late adds little
    /// latency; going lower would only add idle wake-ups that burn CPU for nothing.
    private static final int WRITER_MAX_PARK_SHIFT = 10;

    /// Maximum time buffered data waits for a flush while messages keep arriving. When the queue runs dry the
    /// writer flushes right away, before it starts parking.
    private final Duration flushInterval;

    /// Maximum time [#sendAsync(Object)] waits while the buffer is full and the writer takes no message.
    private final long timeoutNanos;

    /// Why the writer stopped, if it failed. Set before the status becomes [Status#DONE], so a producer that sees
    /// `DONE` can report the writer's failure as the cause, even if its own exception reaches the work group first.
    private volatile Throwable writerFailure;

    // Single writer per transition: start() sets RUNNING atomically; done() sets FINISHING atomically
    // (guarded — no-op unless RUNNING); the background thread sets DONE on exit.
    private final AtomicReference<Status> status = new AtomicReference<>(Status.NOT_STARTED);

    /// Constructs a new instance.
    ///
    /// @param outputStream  the stream all serialized messages are written to
    /// @param codec         measures and writes messages on the background writer thread
    /// @param bufferSize    capacity of the internal queue; must be `> 0`. The effective capacity is
    ///                      rounded up to the next power of two
    /// @param flushInterval maximum time the background thread waits for a new message before flushing
    ///                      buffered data; must be non-null and positive
    /// @param timeout       maximum time [#sendAsync(Object)] waits while the buffer is full and the writer
    ///                      takes no message; must be non-null and positive
    public AsyncOutputStream(
            @NonNull final DataOutputStream outputStream,
            @NonNull final Codec<T> codec,
            final int bufferSize,
            @NonNull final Duration flushInterval,
            @NonNull final Duration timeout) {
        this.output = new WritableStreamingData(Objects.requireNonNull(outputStream, "outputStream must not be null"));
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
        Objects.requireNonNull(flushInterval, "flushInterval must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");

        if (bufferSize <= 0) {
            throw new IllegalArgumentException("bufferSize must be greater than 0");
        }
        if (!flushInterval.isPositive()) {
            throw new IllegalArgumentException("flushInterval must be positive");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("timeout must be positive");
        }

        this.outputQueue = new MpscVarHandleArrayQueue<>(bufferSize);
        this.flushInterval = flushInterval;
        this.timeoutNanos = timeout.toNanos();
    }

    /// Start the background writer thread. This method can be called only once.
    ///
    /// @throws IllegalStateException if the stream has already been started or terminated
    /// @throws RuntimeException if the background thread cannot be submitted for execution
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

    /// Signal that no more messages will be sent. The background thread drains any remaining queued
    /// messages, writes the end of stream marker, flushes, and exits. This method only signals;
    /// observers wait for actual termination via [StandardWorkGroup#join()].
    ///
    /// Calls made before [#start(StandardWorkGroup)] or after the stream has reached [Status#FINISHING]
    /// or [Status#DONE] are silent no-ops.
    public void done() {
        status.compareAndSet(Status.RUNNING, Status.FINISHING);
    }

    /// Send a message asynchronously. The background writer thread serializes it later, so the message must not
    /// change after this call. Messages from a single producer are written to
    /// the underlying stream in submission order; ordering across producers is not guaranteed. When
    /// the internal buffer is full this call waits for space, and throws once the writer has taken no
    /// message for `timeout`.
    ///
    /// The timeout measures the writer's progress rather than this call's wait, because waiting producers
    /// aren't served in order: one that has backed off to a long park may lose freed slots to producers that
    /// are still spinning or just arrived. Such a producer keeps waiting while the stream is moving, and the
    /// call fails only when the writer is stuck.
    ///
    /// @param message the message
    /// @throws InterruptedException           if the caller is interrupted, on entry or while waiting to enqueue
    /// @throws IllegalStateException          if the stream is not in [Status#RUNNING], either on entry or
    ///                                        while waiting for space because the writer has stopped; if the
    ///                                        writer failed, its failure is the cause
    /// @throws MerkleSynchronizationException if the writer took no message for `timeout` while the buffer
    ///                                        stayed full
    public void sendAsync(@NonNull final T message) throws InterruptedException {
        Objects.requireNonNull(message, "message must not be null");
        final Status initial = status.get();
        if (initial != Status.RUNNING) {
            throw new IllegalStateException("Stream is not running: " + initial, writerFailure);
        }
        // The timeout counts the time since the writer last took a message, not the time this call has waited
        // (see above). The consumer index counts the messages the writer has taken, so whenever it has changed
        // since the last check, the writer has made progress and the deadline is moved. The deadline is first
        // set after the first failed offer, so the fast path doesn't read the clock
        long deadlineNanos = 0;
        long consumerIndex = 0;
        int backoffStep = 0;
        while (true) {
            // Like LinkedBlockingQueue.offer(e, timeout, unit): an interrupt fails the call even if there is room
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            if (outputQueue.offer(message)) {
                return;
            }
            // The writer is the only consumer: once it stops (I/O error, interrupt, or done()), no slot
            // will ever be freed, so fail now instead of waiting for the timeout.
            final Status current = status.get();
            if (current != Status.RUNNING) {
                throw new IllegalStateException("Stream stopped while waiting to send data: " + current, writerFailure);
            }
            final long nowNanos = System.nanoTime();
            final long currentConsumerIndex = outputQueue.currentConsumerIndex();
            if (backoffStep == 0 || currentConsumerIndex != consumerIndex) {
                consumerIndex = currentConsumerIndex;
                deadlineNanos = nowNanos + timeoutNanos;
            } else if (nowNanos - deadlineNanos >= 0) {
                throw new MerkleSynchronizationException(
                        "Timed out waiting to send data: the writer took no message for "
                                + Duration.ofNanos(timeoutNanos));
            }
            backoffStep = backOff(backoffStep, PRODUCER_MAX_PARK_SHIFT);
        }
    }

    /// @return current lifecycle status of the background writer thread. Visible for tests.
    Status getStatus() {
        return status.get();
    }

    /// @return current output queue size
    int getQueueSize() {
        return outputQueue.size();
    }

    /// Background thread loop. Polls the queue without blocking (backing off while nothing is available) and
    /// writes each message as a length-prefixed frame. Buffered data is flushed in two cases: when the queue
    /// runs dry (nothing arrived during the spin phase of the backoff, so the burst is over), and when
    /// `flushInterval` has elapsed since the last flush. The second is a wall-clock check independent of
    /// polling, so a continuously-populated queue still gets periodic flushes. On shutdown, drains remaining
    /// messages, writes the end of stream marker, and flushes. If interrupted, returns without draining and
    /// without the end of stream marker.
    private void run() {
        logger.debug(RECONNECT.getMarker(), "Background writer thread started");
        final long flushIntervalNanos = flushInterval.toNanos();
        long lastFlushNanos = System.nanoTime();
        boolean dirty = false;
        int backoffStep = 0;
        try {
            while (status.get() == Status.RUNNING && !Thread.currentThread().isInterrupted()) {
                // relaxedPoll(): returns null instead of spinning when a producer has claimed a slot but not yet
                // published its message; the loop simply retries, and the final drain below uses poll().
                final T msg = outputQueue.relaxedPoll();
                if (msg != null) {
                    writeMessage(msg);
                    dirty = true;
                    backoffStep = 0;
                }
                if (dirty) {
                    // Flush when the queue ran dry: nothing arrived while spinning, so the burst is over, and the
                    // buffered data shouldn't wait up to flushInterval. Bursts still get batched. Otherwise flush
                    // once flushInterval has elapsed, so a queue that never runs dry still gets flushed.
                    final boolean drained = (msg == null) && (backoffStep >= SPIN_LIMIT);
                    if (drained || (System.nanoTime() - lastFlushNanos) >= flushIntervalNanos) {
                        output.flush();
                        dirty = false;
                        lastFlushNanos = System.nanoTime();
                    }
                }
                if (msg == null) {
                    backoffStep = backOff(backoffStep, WRITER_MAX_PARK_SHIFT);
                }
            }

            if (Thread.currentThread().isInterrupted()) {
                // Aborting: no drain, no terminator, so the peer doesn't see a graceful end. Flag stays set.
                logger.debug(RECONNECT.getMarker(), "Background writer thread interrupted");
                return;
            }

            // Drain any remaining queued messages submitted before done() was called.
            // poll(), not relaxedPoll(): returns null only when the queue is truly empty.
            T msg;
            while ((msg = outputQueue.poll()) != null) {
                writeMessage(msg);
            }

            output.writeVarInt(END_OF_STREAM, false);
            output.flush();
        } catch (final IOException e) {
            // Recorded before finally sets DONE, so producers that see DONE can report it, see writerFailure
            writerFailure = e;
            logger.warn(RECONNECT.getMarker(), "Async output stream failed due to I/O error", e);
            throw new UncheckedIOException(e);
        } catch (final UncheckedIOException e) {
            // Thrown by output, which wraps I/O errors on writes
            writerFailure = e.getCause();
            logger.warn(RECONNECT.getMarker(), "Async output stream failed due to I/O error", e.getCause());
            throw e;
        } catch (final RuntimeException | Error e) {
            writerFailure = e;
            throw e;
        } finally {
            status.set(Status.DONE);
            logger.debug(RECONNECT.getMarker(), "Background writer thread stopped");
        }
    }

    /// Serializes a message as a length-prefixed frame into the frame buffer and writes the frame to the
    /// underlying output stream. Called on the **writer thread** for each dequeued message. Exposed as
    /// `protected` so test doubles (e.g. simulated network latency) can override per-message behavior.
    ///
    /// @param message the message
    /// @throws IOException if the codec or an overriding implementation fails to write
    /// @throws UncheckedIOException if writing to the stream fails
    /// @throws IllegalStateException if the codec writes a different number of bytes than it measures
    protected void writeMessage(@NonNull final T message) throws IOException {
        final int messageSize = codec.measureRecord(message);
        final int frameSize = ProtoWriterTools.sizeOfUnsignedVarInt32(messageSize) + messageSize;
        if (frameSize > frameBytes.length) {
            // Grows rarely: most messages are small, and only large leaves need a larger buffer
            frameBytes = new byte[Math.max(frameSize, (int) Math.min(MAX_ARRAY_SIZE, 2L * frameBytes.length))];
            frameBuffer = BufferedData.wrap(frameBytes);
        }
        final BufferedData frame = frameBuffer;
        frame.reset();
        frame.writeVarInt(messageSize, false);
        codec.write(message, frame);
        if (frame.position() != frameSize) {
            // The peer would read the frame boundaries wrong, so fail rather than send it
            throw new IllegalStateException("Codec measured " + messageSize + " bytes, but wrote "
                    + (frame.position() - (frameSize - messageSize)));
        }
        // From the array: writing the BufferedData to a stream would allocate per frame
        output.writeBytes(frameBytes, 0, frameSize);
    }
}
