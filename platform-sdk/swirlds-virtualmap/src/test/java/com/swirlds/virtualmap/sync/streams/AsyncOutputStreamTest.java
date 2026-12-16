// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;
import static org.hiero.base.utility.test.fixtures.assertions.AssertionUtils.assertEventuallyEquals;
import static org.hiero.base.utility.test.fixtures.assertions.AssertionUtils.assertEventuallyTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import com.swirlds.virtualmap.test.fixtures.sync.BlockingOutputStream;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.hiero.base.concurrent.pool.ParallelExecutionException;
import org.hiero.base.concurrent.pool.StandardWorkGroup;
import org.hiero.base.utility.test.fixtures.tags.TestComponentTags;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag(TestComponentTags.RECONNECT)
class AsyncOutputStreamTest {

    private static final Codec<byte[]> BYTES = new BytesCodec();

    private static final int DEFAULT_QUEUE_SIZE = 100;
    private static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofMillis(50);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    /// A frame with a long: a one-byte length and the long.
    private static final int LONG_FRAME_SIZE = 1 + Long.BYTES;

    /**
     * Tests to validate constructor, basic properties and methods without starting background thread.
     */
    @Nested
    class BasicsWithoutStart {

        @Test
        @DisplayName("Constructor rejects null outputStream")
        @SuppressWarnings("DataFlowIssue")
        void constructorRejectsNullOutputStream() {
            assertThrows(
                    NullPointerException.class,
                    () -> new AsyncOutputStream<>(
                            null, BYTES, DEFAULT_QUEUE_SIZE, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT));
        }

        @Test
        @DisplayName("Constructor rejects null flushInterval")
        @SuppressWarnings("DataFlowIssue")
        void constructorRejectsNullFlushInterval() {
            assertThrows(
                    NullPointerException.class,
                    () -> new AsyncOutputStream<>(
                            mock(DataOutputStream.class), BYTES, DEFAULT_QUEUE_SIZE, null, DEFAULT_TIMEOUT));
        }

        @Test
        @DisplayName("Constructor rejects null codec")
        @SuppressWarnings("DataFlowIssue")
        void constructorRejectsNullCodec() {
            assertThrows(
                    NullPointerException.class,
                    () -> new AsyncOutputStream<byte[]>(
                            mock(DataOutputStream.class),
                            null,
                            DEFAULT_QUEUE_SIZE,
                            DEFAULT_FLUSH_INTERVAL,
                            DEFAULT_TIMEOUT));
        }

        @Test
        @DisplayName("Constructor rejects null timeout")
        @SuppressWarnings("DataFlowIssue")
        void constructorRejectsNullTimeout() {
            assertThrows(
                    NullPointerException.class,
                    () -> new AsyncOutputStream<>(
                            mock(DataOutputStream.class), BYTES, DEFAULT_QUEUE_SIZE, DEFAULT_FLUSH_INTERVAL, null));
        }

        @ParameterizedTest
        @ValueSource(ints = {-1, 0})
        @DisplayName("Constructor rejects non-positive bufferSize")
        void constructorRejectsBadBufferSize(int bufferSize) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new AsyncOutputStream<>(
                            mock(DataOutputStream.class), BYTES, bufferSize, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT));
        }

        @ParameterizedTest
        @ValueSource(ints = {-1, 0})
        @DisplayName("Constructor rejects non-positive flushInterval")
        void constructorRejectsBadFlushInterval(int flushIntervalMs) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new AsyncOutputStream<>(
                            mock(DataOutputStream.class),
                            BYTES,
                            DEFAULT_QUEUE_SIZE,
                            Duration.ofMillis(flushIntervalMs),
                            DEFAULT_TIMEOUT));
        }

        @ParameterizedTest
        @ValueSource(longs = {-1L, 0L})
        @DisplayName("Constructor rejects non-positive timeout")
        void constructorRejectsBadTimeout(long timeoutMs) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new AsyncOutputStream<>(
                            mock(DataOutputStream.class),
                            BYTES,
                            DEFAULT_QUEUE_SIZE,
                            DEFAULT_FLUSH_INTERVAL,
                            Duration.ofMillis(timeoutMs)));
        }

        @Test
        @DisplayName("Start rejects null workGroup")
        @SuppressWarnings("DataFlowIssue")
        void startRejectsNullWorkGroup() {
            AsyncOutputStream<byte[]> stream = new AsyncOutputStream<>(
                    mock(DataOutputStream.class), BYTES, DEFAULT_QUEUE_SIZE, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT);
            assertThrows(NullPointerException.class, () -> stream.start(null));
        }

        @Test
        @DisplayName("Status is NOT_STARTED and queue is empty before start")
        void notStartedAndEmptyBeforeStart() {
            final AsyncOutputStream<byte[]> out = newOut(mock(DataOutputStream.class));
            assertEquals(AsyncOutputStream.Status.NOT_STARTED, out.getStatus());
            assertEquals(0, out.getQueueSize(), "queue size should be empty");
        }

        @Test
        @DisplayName("sendAsync before start throws IllegalStateException")
        void sendAsyncBeforeStartThrows() {
            final AsyncOutputStream<byte[]> out = newOut(mock(DataOutputStream.class));
            assertThrows(IllegalStateException.class, () -> out.sendAsync(serializeLong(1)));
        }

        @Test
        @DisplayName("done() before start is a no-op")
        void doneBeforeStartIsNoOp() {
            final AsyncOutputStream<byte[]> out = newOut(mock(DataOutputStream.class));
            out.done(); // should not throw
            assertEquals(AsyncOutputStream.Status.NOT_STARTED, out.getStatus());
        }
    }

    /**
     * Tests to validate normal work with single thread and no exceptions.
     */
    @Nested
    class SingleThreadBasics {

        @Test
        @DisplayName("done() with no messages writes only the end of stream marker")
        void doneWithNoMessagesWritesOnlyMarker() throws IOException, ParallelExecutionException, InterruptedException {
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(byteOut));
                out.start(workGroup);

                assertEquals(AsyncOutputStream.Status.RUNNING, out.getStatus());

                out.done();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());
                verifyOrderedMessages(0, byteOut.toByteArray());
            }
        }

        @Test
        @DisplayName("Less than queue size messages drain in order followed by the end of stream marker")
        void lessMessagesThanQueueSize() throws IOException, InterruptedException, ParallelExecutionException {
            final int count = DEFAULT_QUEUE_SIZE - 1;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(byteOut));
                out.start(workGroup);

                for (int i = 0; i < count; i++) {
                    out.sendAsync(serializeLong(i));
                }
                out.done();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());
                verifyOrderedMessages(count, byteOut.toByteArray());
            }
        }

        @Test
        @DisplayName("More than buffer size messages — backpressure works, all messages delivered")
        void moreMessagesThanBuffer() throws IOException, InterruptedException, ParallelExecutionException {
            final int bufferSize = 16;
            final int count = bufferSize * 100;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final BlockingOutputStream blockingOut = new BlockingOutputStream(byteOut);
            blockingOut.lock();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(blockingOut), BYTES, bufferSize, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT);
                out.start(workGroup);

                final AtomicInteger messagesSent = new AtomicInteger(0);
                final Thread producer = new Thread(() -> {
                    for (int i = 0; i < count; i++) {
                        try {
                            out.sendAsync(serializeLong(i));
                            messagesSent.incrementAndGet();
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                });
                producer.setDaemon(true);
                producer.start();

                // Producer must be blocked by backpressure: one message polled from the queue and blocked on writing
                // to output while bufferSize messages sit in the queue.
                assertBlockedByBackpressureAt(bufferSize + 1, messagesSent, producer);

                // Release the writer; all messages should drain.
                blockingOut.unlock();
                assertEventuallyEquals(count, messagesSent::get, Duration.ofSeconds(5), "all messages should be sent");

                out.done();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());

                verifyOrderedMessages(count, byteOut.toByteArray());
            }
        }

        @Test
        @DisplayName("Non-power-of-two bufferSize is rounded up: backpressure kicks in at the next power of two")
        void backpressureWithNonPowerOfTwoBufferSize()
                throws IOException, InterruptedException, ParallelExecutionException {
            final int bufferSize = 5;
            final int capacity = 8; // next power of two >= bufferSize
            final int count = 100;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final BlockingOutputStream blockingOut = new BlockingOutputStream(byteOut);
            blockingOut.lock();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(blockingOut), BYTES, bufferSize, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT);
                out.start(workGroup);

                final AtomicInteger messagesSent = new AtomicInteger(0);
                final Thread producer = new Thread(() -> {
                    for (int i = 0; i < count; i++) {
                        try {
                            out.sendAsync(serializeLong(i));
                            messagesSent.incrementAndGet();
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                });
                producer.setDaemon(true);
                producer.start();

                // One message is held by the blocked writer, `capacity` messages sit in the queue.
                assertBlockedByBackpressureAt(capacity + 1, messagesSent, producer);

                blockingOut.unlock();
                assertEventuallyEquals(count, messagesSent::get, Duration.ofSeconds(5), "all messages should be sent");

                out.done();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());
                verifyOrderedMessages(count, byteOut.toByteArray());
            }
        }

        @Test
        @DisplayName("Zero-length payload round-trips as an empty length-prefixed frame")
        void zeroLengthPayloadRoundTrips() throws IOException, InterruptedException, ParallelExecutionException {
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(byteOut));
                out.start(workGroup);

                out.sendAsync(new byte[0]);
                out.done();
                workGroup.join();

                final BufferedData dataIn = BufferedData.wrap(byteOut.toByteArray());
                assertEquals(0, dataIn.readVarInt(false), "zero length should be present");
                assertEquals(AsyncOutputStream.END_OF_STREAM, dataIn.readVarInt(false), "end of stream should follow");
            }
        }

        @Test
        @DisplayName("Messages are serialized on the writer thread, not by the producer")
        void messagesAreSerializedOnWriterThread()
                throws IOException, InterruptedException, ParallelExecutionException {
            final List<Thread> serializingThreads = new ArrayList<>();
            final Codec<Long> longs = new MessageCodec<>() {
                @NonNull
                @Override
                protected Long parseMessage(@NonNull final ReadableSequentialData input) {
                    return input.readLong();
                }

                @Override
                protected void writeImpl(@NonNull final Long item, @NonNull final WritableSequentialData output) {
                    serializingThreads.add(Thread.currentThread());
                    output.writeLong(item);
                }

                @Override
                public int measureRecord(@NonNull final Long item) {
                    return Long.BYTES;
                }
            };
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<Long> out = new AsyncOutputStream<>(
                        new DataOutputStream(byteOut),
                        longs,
                        DEFAULT_QUEUE_SIZE,
                        DEFAULT_FLUSH_INTERVAL,
                        DEFAULT_TIMEOUT);
                out.start(workGroup);

                final int count = 10;
                for (long i = 0; i < count; i++) {
                    out.sendAsync(i);
                }
                out.done();
                workGroup.join();

                verifyOrderedMessages(count, byteOut.toByteArray());
                assertEquals(count, serializingThreads.size(), "every message should be serialized once");
                assertTrue(
                        serializingThreads.stream().noneMatch(thread -> thread == Thread.currentThread()),
                        "the producer should not serialize messages");
                assertEquals(1, serializingThreads.stream().distinct().count(), "one writer thread serializes all");
            }
        }

        @Test
        @DisplayName("Large message (1 MiB) round-trips byte-exact")
        void largeMessageRoundTrip() throws IOException, InterruptedException, ParallelExecutionException {
            final byte[] payload = new byte[1 << 20];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (i & 0xFF);
            }
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(byteOut));
                out.start(workGroup);

                out.sendAsync(payload);
                out.done();
                workGroup.join();

                final BufferedData dataIn = BufferedData.wrap(byteOut.toByteArray());
                assertEquals(payload.length, dataIn.readVarInt(false), "length should match");
                final byte[] received = new byte[payload.length];
                assertEquals(payload.length, dataIn.readBytes(received), "the whole payload should follow the length");
                for (int i = 0; i < payload.length; i++) {
                    assertEquals(payload[i], received[i], "byte " + i + " must round-trip exactly");
                }
                assertEquals(AsyncOutputStream.END_OF_STREAM, dataIn.readVarInt(false), "end of stream should follow");
            }
        }

        @Test
        @DisplayName("Buffered writes are flushed within flushInterval without further sends")
        void flushIntervalTriggersFlush() throws InterruptedException, ParallelExecutionException {
            final AtomicInteger flushCount = new AtomicInteger();
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final OutputStream flushCounter = new OutputStream() {
                @Override
                public void write(final int b) {
                    byteOut.write(b);
                }

                @Override
                public void write(final byte[] b, final int off, final int len) {
                    byteOut.write(b, off, len);
                }

                @Override
                public void flush() {
                    flushCount.incrementAndGet();
                }
            };
            final Duration flushInterval = Duration.ofMillis(50);

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(flushCounter), BYTES, DEFAULT_QUEUE_SIZE, flushInterval, DEFAULT_TIMEOUT);
                out.start(workGroup);

                out.sendAsync(serializeLong(42));
                // Wait long enough for the writer to wake from poll() and flush at least once.
                assertEventuallyTrue(
                        () -> flushCount.get() >= 1,
                        flushInterval.plus(Duration.ofMillis(100)),
                        "writer should flush within a few flushInterval cycles");

                out.done();
                workGroup.join();
            }
        }

        @Test
        @DisplayName("Buffered data is flushed as soon as the queue runs dry, not only after flushInterval")
        void flushWhenQueueRunsDry() throws InterruptedException, ParallelExecutionException {
            final ByteArrayOutputStream sink = new ByteArrayOutputStream();
            // Buffered like a socket stream in production: bytes reach the sink only when flushed.
            final DataOutputStream buffered = new DataOutputStream(new BufferedOutputStream(sink, 64 * 1024));
            // Far longer than the test: data can only arrive through the flush-when-idle path.
            final Duration flushInterval = Duration.ofMinutes(10);

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out =
                        new AsyncOutputStream<>(buffered, BYTES, DEFAULT_QUEUE_SIZE, flushInterval, DEFAULT_TIMEOUT);
                out.start(workGroup);

                out.sendAsync(serializeLong(42));
                assertEventuallyEquals(
                        LONG_FRAME_SIZE,
                        sink::size,
                        Duration.ofSeconds(2),
                        "the frame should be flushed once the queue is empty");

                out.done();
                workGroup.join();
            }
        }

        @Test
        @DisplayName("Periodic flush still fires when the queue is continuously populated")
        void flushHappensUnderSustainedLoad() throws InterruptedException, ParallelExecutionException {
            // Each underlying byte write sleeps briefly, so writeMessage takes longer than the
            // flushInterval. With a constantly populated queue, poll() always returns immediately,
            // so flushing must be driven by the wall-clock time-since-last-flush check, not by
            // the poll timeout. Without that check, only the final shutdown flush would fire.
            final AtomicInteger flushCount = new AtomicInteger();
            final OutputStream slowOut = new OutputStream() {
                @Override
                public void write(final int b) {
                    sleepUninterruptibly(2);
                }

                @Override
                public void write(final byte[] b, final int off, final int len) {
                    sleepUninterruptibly(2);
                }

                @Override
                public void flush() {
                    flushCount.incrementAndGet();
                }
            };
            final Duration flushInterval = Duration.ofMillis(5);

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(slowOut), BYTES, DEFAULT_QUEUE_SIZE, flushInterval, DEFAULT_TIMEOUT);
                out.start(workGroup);

                // Keep sending so the queue is never empty for the writer.
                final int count = 50;
                for (int i = 0; i < count; i++) {
                    out.sendAsync(serializeLong(i));
                }

                // Expect periodic flushes during the run — at minimum more than the single final flush.
                assertEventuallyTrue(
                        () -> flushCount.get() >= 3,
                        Duration.ofSeconds(5),
                        "writer should flush periodically under sustained load, observed " + flushCount.get());

                out.done();
                workGroup.join();
            }
        }
    }

    /**
     * Tests to validate exception handling and propagation.
     */
    @Nested
    class Exceptions {

        @Test
        @DisplayName("Second start throws an exception")
        void secondStartThrowsAnException() {
            final StandardWorkGroup workGroup = mock(StandardWorkGroup.class);
            final DataOutputStream outputStream = mock(DataOutputStream.class);
            final AsyncOutputStream<byte[]> out = newOut(outputStream);

            out.start(workGroup);
            assertEquals(AsyncOutputStream.Status.RUNNING, out.getStatus(), "Stream should be running");

            assertThrows(
                    IllegalStateException.class, () -> out.start(workGroup), "Second start should throw an exception");

            verify(workGroup, times(1)).fork(eq("async-output-stream"), any(Runnable.class));
            verifyNoMoreInteractions(workGroup);
        }

        @Test
        @DisplayName("Background thread failed to submit")
        void backgroundWriteThreadFailsToBeSubmitted() {
            final RuntimeException cause = new RuntimeException();
            final StandardWorkGroup workGroup = mock(StandardWorkGroup.class);
            final DataOutputStream outputStream = mock(DataOutputStream.class);

            doThrow(cause).when(workGroup).fork(eq("async-output-stream"), any(Runnable.class));

            final AsyncOutputStream<byte[]> out = newOut(outputStream);

            try {
                out.start(workGroup);
                fail("Exception should have been thrown");
            } catch (RuntimeException e) {
                assertSame(cause, e, "Exception thrown by work group should be propagated");
            }
            assertEquals(AsyncOutputStream.Status.DONE, out.getStatus(), "Stream should be done");

            verify(workGroup, times(1)).fork(eq("async-output-stream"), any(Runnable.class));
            verifyNoMoreInteractions(workGroup);
        }

        @Test
        @DisplayName("sendAsync after done() is rejected (status is FINISHING/DONE)")
        void sendAsyncAfterDoneIsRejected() throws InterruptedException, ParallelExecutionException {
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final BlockingOutputStream blockingOut = new BlockingOutputStream(byteOut);
            // Hold the writer in the middle of a write so we can observe FINISHING.
            blockingOut.lock();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(blockingOut));
                out.start(workGroup);

                out.sendAsync(serializeLong(1));
                // Give the writer thread a chance to dequeue and block on the locked stream.
                MILLISECONDS.sleep(50);

                out.done();
                assertEquals(
                        AsyncOutputStream.Status.FINISHING,
                        out.getStatus(),
                        "done() should flip status to FINISHING while writer is still draining");

                assertThrows(
                        IllegalStateException.class,
                        () -> out.sendAsync(serializeLong(2)),
                        "sendAsync during FINISHING must be rejected");

                blockingOut.unlock();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());

                assertThrows(
                        IllegalStateException.class,
                        () -> out.sendAsync(serializeLong(3)),
                        "sendAsync after DONE must also be rejected");
            }
        }

        @Test
        @DisplayName("sendAsync times out with MerkleSynchronizationException when buffer stays full")
        void sendAsyncTimesOutWhenQueueFull() throws InterruptedException, ParallelExecutionException {
            final int bufferSize = 5;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final BlockingOutputStream blockingOut = new BlockingOutputStream(byteOut);
            blockingOut.lock();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(blockingOut),
                        BYTES,
                        bufferSize,
                        Duration.ofMillis(10),
                        Duration.ofMillis(100));
                out.start(workGroup);

                int sent = 0;
                MerkleSynchronizationException caught = null;
                try {
                    for (int i = 0; i < bufferSize * 3; i++) {
                        out.sendAsync(serializeLong(i));
                        sent++;
                    }
                } catch (final MerkleSynchronizationException e) {
                    caught = e;
                }

                assertNotNull(caught, "sendAsync should have timed out once the buffer filled up");
                assertTrue(
                        caught.getMessage().contains("Timed out waiting to send data"),
                        "exception message should mention the timeout, was: " + caught.getMessage());
                assertTrue(sent >= bufferSize, "expected at least bufferSize sends to succeed before the timeout");

                blockingOut.unlock();
                out.done();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus(), "Stream should not be alive");
            }
        }

        @Test
        @DisplayName(
                "sendAsync on an already interrupted thread throws InterruptedException even if the queue has room")
        void sendAsyncPreInterruptedThrows() throws InterruptedException, ParallelExecutionException {
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(byteOut));
                out.start(workGroup);

                Thread.currentThread().interrupt();
                try {
                    assertThrows(InterruptedException.class, () -> out.sendAsync(serializeLong(1)));
                } finally {
                    // sendAsync clears the flag when it throws; make sure it never leaks into other tests
                    Thread.interrupted();
                }
                assertEquals(0, out.getQueueSize(), "nothing should have been enqueued");

                out.done();
                workGroup.join();
            }
        }

        @Test
        @DisplayName("Interrupted writer exits without draining or writing the end of stream marker")
        void interruptedWriterWritesNoTerminator() throws InterruptedException, ParallelExecutionException {
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final AtomicReference<Thread> writerThread = new AtomicReference<>();
            final OutputStream capturingOut = new OutputStream() {
                @Override
                public void write(final int b) {
                    writerThread.compareAndSet(null, Thread.currentThread());
                    byteOut.write(b);
                }

                @Override
                public void write(final byte[] b, final int off, final int len) {
                    writerThread.compareAndSet(null, Thread.currentThread());
                    byteOut.write(b, off, len);
                }
            };

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(capturingOut));
                out.start(workGroup);

                out.sendAsync(serializeLong(7));
                assertEventuallyTrue(
                        () -> writerThread.get() != null, Duration.ofSeconds(5), "writer should write the frame");
                // Wait until the frame is complete (length prefix + payload) before interrupting.
                assertEventuallyEquals(
                        LONG_FRAME_SIZE, byteOut::size, Duration.ofSeconds(5), "frame should be written");

                writerThread.get().interrupt();
                workGroup.join();

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus(), "status must reach DONE");
                assertEquals(
                        LONG_FRAME_SIZE,
                        byteOut.size(),
                        "only the already-written frame, no end of stream marker, may be present");
            }
        }

        @Test
        @DisplayName("Producer waiting on a full buffer fails fast when the writer dies")
        void sendAsyncFailsFastWhenWriterDies() throws InterruptedException {
            final CountDownLatch writeStarted = new CountDownLatch(1);
            final CountDownLatch failWrite = new CountDownLatch(1);
            final OutputStream failingOut = new OutputStream() {
                @Override
                public void write(final int b) throws IOException {
                    writeStarted.countDown();
                    try {
                        failWrite.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("simulated write failure");
                }
            };
            final int bufferSize = 2;
            // Much longer than the test may take: a passing test proves the producer did not wait for it.
            final Duration timeout = Duration.ofSeconds(60);

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(failingOut), BYTES, bufferSize, DEFAULT_FLUSH_INTERVAL, timeout);
                out.start(workGroup);

                // The writer takes the first message and blocks inside write; the next two fill the buffer.
                out.sendAsync(serializeLong(0));
                assertTrue(writeStarted.await(5, TimeUnit.SECONDS), "writer should start writing");
                out.sendAsync(serializeLong(1));
                out.sendAsync(serializeLong(2));

                final AtomicReference<Throwable> outcome = new AtomicReference<>();
                final Thread producer = new Thread(() -> {
                    try {
                        out.sendAsync(serializeLong(3));
                    } catch (final Throwable t) {
                        outcome.set(t);
                    }
                });
                producer.setDaemon(true);
                producer.start();
                // Let the producer reach the full-buffer wait before the writer fails.
                MILLISECONDS.sleep(100);
                assertTrue(producer.isAlive(), "producer should be waiting for space");

                final long failedAtNanos = System.nanoTime();
                failWrite.countDown();
                producer.join(5_000);
                final long waitedMillis = (System.nanoTime() - failedAtNanos) / 1_000_000;

                assertFalse(producer.isAlive(), "producer should give up once the writer is gone");
                assertInstanceOf(
                        IllegalStateException.class,
                        outcome.get(),
                        "producer should fail with IllegalStateException, got: " + outcome.get());
                // The producer's exception may reach the work group before the writer's, so it carries the cause
                assertInstanceOf(
                        IOException.class, outcome.get().getCause(), "the writer's I/O error should be the cause");
                assertEquals("simulated write failure", outcome.get().getCause().getMessage());
                assertTrue(waitedMillis < 5_000, "producer should not wait for the timeout, waited " + waitedMillis);
                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus());

                assertThrows(ParallelExecutionException.class, workGroup::join, "writer I/O error is reported");
            }
        }

        @Test
        @DisplayName("Producers keep waiting past the timeout while the writer makes progress")
        void sendAsyncWaitsWhileWriterMakesProgress()
                throws InterruptedException, BrokenBarrierException, ParallelExecutionException {
            // Many more producers than slots, so calls wait about producers × writeMillis, longer than the timeout.
            // The writer takes a message every writeMillis, a tenth of the timeout, so no call may time out, even if
            // the writer thread is delayed on a busy machine. Such delays only make calls wait longer.
            final int producers = 16;
            final int perProducer = 5;
            final int bufferSize = 2;
            final Duration timeout = Duration.ofMillis(100);
            final long writeMillis = 10;

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out =
                        new AsyncOutputStream<>(
                                new DataOutputStream(new ByteArrayOutputStream()),
                                BYTES,
                                bufferSize,
                                DEFAULT_FLUSH_INTERVAL,
                                timeout) {
                            @Override
                            protected void writeMessage(final byte[] messageBytes) throws IOException {
                                try {
                                    MILLISECONDS.sleep(writeMillis);
                                } catch (final InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IOException(e);
                                }
                                super.writeMessage(messageBytes);
                            }
                        };
                out.start(workGroup);

                final CyclicBarrier start = new CyclicBarrier(producers + 1);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final AtomicLong maxWaitNanos = new AtomicLong();
                final List<Thread> threads = new ArrayList<>();
                for (int p = 0; p < producers; p++) {
                    final int producer = p;
                    final Thread thread = new Thread(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < perProducer; i++) {
                                final long sendStart = System.nanoTime();
                                out.sendAsync(serializeLong(producer * 1_000L + i));
                                maxWaitNanos.accumulateAndGet(System.nanoTime() - sendStart, Math::max);
                            }
                        } catch (final Throwable t) {
                            failure.compareAndSet(null, t);
                        }
                    });
                    thread.setDaemon(true);
                    threads.add(thread);
                    thread.start();
                }
                start.await();
                for (final Thread thread : threads) {
                    thread.join(30_000);
                    assertFalse(thread.isAlive(), "producer should finish");
                }

                assertNull(failure.get(), "no call should fail while the writer makes progress");
                assertTrue(
                        maxWaitNanos.get() > timeout.toNanos(),
                        "the test must make some call wait longer than the timeout, max wait was "
                                + Duration.ofNanos(maxWaitNanos.get()));

                out.done();
                workGroup.join();
            }
        }

        @Test
        @DisplayName("Writer fails without writing the frame when the codec mismeasures the size")
        void codecSizeMismatchFailsWriter() throws InterruptedException {
            // Reports one byte more than it writes, so the frame would be cut short on the wire
            final Codec<byte[]> wrongSize = new BytesCodec() {
                @Override
                public int measureRecord(@NonNull final byte[] item) {
                    return item.length + 1;
                }
            };
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(byteOut),
                        wrongSize,
                        DEFAULT_QUEUE_SIZE,
                        DEFAULT_FLUSH_INTERVAL,
                        DEFAULT_TIMEOUT);
                out.start(workGroup);
                out.sendAsync(serializeLong(1));
                out.done();

                try {
                    workGroup.join();
                    fail("Should have thrown an exception");
                } catch (final ParallelExecutionException e) {
                    assertInstanceOf(IllegalStateException.class, e.getCause(), "the size mismatch should fail");
                }

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus(), "Stream should not be alive");
                assertEquals(0, byteOut.size(), "the bad frame should not be written");
            }
        }

        @Test
        @DisplayName("Writer I/O error is propagated from the work group")
        void writerIoErrorIsPropagated() throws InterruptedException {
            final OutputStream brokenOut = new OutputStream() {
                @Override
                public void write(final int b) throws IOException {
                    throw new IOException("simulated write failure");
                }
            };

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = newOut(new DataOutputStream(brokenOut));
                out.start(workGroup);
                out.sendAsync(serializeLong(1));

                out.done();

                try {
                    workGroup.join();
                    fail("Should have thrown an exception");
                } catch (ParallelExecutionException e) {
                    assertInstanceOf(
                            UncheckedIOException.class,
                            e.getCause(),
                            "UncheckedIOException should be thrown by background reader");
                    assertInstanceOf(
                            IOException.class, e.getCause().getCause(), "cause should be the original IOException");
                    assertEquals(
                            "simulated write failure",
                            e.getCause().getCause().getMessage(),
                            "exception message should match the simulated one");
                }

                assertEquals(AsyncOutputStream.Status.DONE, out.getStatus(), "Stream should not be alive");
            }
        }
    }

    /**
     * Tests for concurrent usage from multiple producer threads.
     */
    @Nested
    class Concurrent {

        @Test
        @DisplayName("Concurrent starts: only one succeeds")
        void concurrentStartsThrowsAnException() throws InterruptedException {
            final StandardWorkGroup workGroup = mock(StandardWorkGroup.class);
            final DataOutputStream outputStream = mock(DataOutputStream.class);
            final AsyncOutputStream<byte[]> out = newOut(outputStream);

            final int threadsCount = 10;
            final AtomicInteger exceptionsCount = new AtomicInteger();
            final CyclicBarrier barrier = new CyclicBarrier(threadsCount);
            final CountDownLatch doneLatch = new CountDownLatch(threadsCount);

            for (int i = 0; i < threadsCount; i++) {
                new Thread(() -> {
                            try {
                                barrier.await();
                                out.start(workGroup);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException("Interrupted", e);
                            } catch (BrokenBarrierException e) {
                                throw new RuntimeException(e);
                            } catch (IllegalStateException e) {
                                exceptionsCount.incrementAndGet();
                            } finally {
                                doneLatch.countDown();
                            }
                        })
                        .start();
            }

            if (!doneLatch.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("Not all starter threads finished");
            }
            assertEquals(threadsCount - 1, exceptionsCount.get(), "Only one thread can start, others should throw");
            verify(workGroup, times(1)).fork(eq("async-output-stream"), any(Runnable.class));
            verifyNoMoreInteractions(workGroup);
        }

        @Test
        @DisplayName("Concurrent sendAsync from many producers preserves per-producer order")
        void concurrentSendPreservesPerProducerOrder()
                throws IOException, ParallelExecutionException, InterruptedException {
            final int producers = 8;
            final int perProducer = 200;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(byteOut),
                        BYTES,
                        DEFAULT_QUEUE_SIZE,
                        DEFAULT_FLUSH_INTERVAL,
                        DEFAULT_TIMEOUT);
                out.start(workGroup);

                final CyclicBarrier barrier = new CyclicBarrier(producers);
                final CountDownLatch doneLatch = new CountDownLatch(producers);

                for (int p = 0; p < producers; p++) {
                    final int producerId = p;
                    final Thread t = new Thread(() -> {
                        try {
                            barrier.await();
                            for (int seq = 0; seq < perProducer; seq++) {
                                out.sendAsync(encodeProducerMsg(producerId, seq));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException("Interrupted", e);
                        } catch (BrokenBarrierException e) {
                            throw new RuntimeException(e);
                        } finally {
                            doneLatch.countDown();
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                }

                if (!doneLatch.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Not all producer threads finished");
                }
                out.done();
                workGroup.join();

                final Map<Integer, List<Integer>> perProducerSeqs = new HashMap<>();
                final BufferedData dataIn = BufferedData.wrap(byteOut.toByteArray());
                int total = 0;
                while (true) {
                    final int len = dataIn.readVarInt(false);
                    if (len == AsyncOutputStream.END_OF_STREAM) {
                        break;
                    }
                    assertEquals(Long.BYTES, len, "every framed message should be a long");
                    final long combined = dataIn.readLong();
                    final int producerId = (int) (combined >>> 32);
                    final int seq = (int) combined;
                    perProducerSeqs
                            .computeIfAbsent(producerId, k -> new ArrayList<>())
                            .add(seq);
                    total++;
                }
                assertEquals(producers * perProducer, total, "every message should have been written");

                for (int p = 0; p < producers; p++) {
                    final List<Integer> seqs = perProducerSeqs.get(p);
                    assertNotNull(seqs, "producer " + p + " should have at least one message");
                    assertEquals(perProducer, seqs.size(), "producer " + p + " should have all its messages");
                    for (int i = 0; i < seqs.size(); i++) {
                        assertEquals(
                                i,
                                seqs.get(i).intValue(),
                                "producer " + p + " message at index " + i + " out of order");
                    }
                }
            }
        }

        @Test
        @DisplayName("sendAsync interrupted while waiting on a full buffer throws InterruptedException")
        void sendAsyncInterruptedOnFullBuffer() throws InterruptedException, ParallelExecutionException {
            final int bufferSize = 2;
            final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
            final BlockingOutputStream blockingOut = new BlockingOutputStream(byteOut);
            blockingOut.lock();

            try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "test")) {
                final AsyncOutputStream<byte[]> out = new AsyncOutputStream<>(
                        new DataOutputStream(blockingOut),
                        BYTES,
                        bufferSize,
                        DEFAULT_FLUSH_INTERVAL,
                        Duration.ofSeconds(60));
                out.start(workGroup);

                // Let the writer pick up the first message and block on the locked stream.
                out.sendAsync(serializeLong(0));
                MILLISECONDS.sleep(50);
                // Fill the buffer.
                out.sendAsync(serializeLong(1));
                out.sendAsync(serializeLong(2));

                final AtomicReference<Object> outcome = new AtomicReference<>();
                final CountDownLatch startedLatch = new CountDownLatch(1);
                final Thread caller = new Thread(() -> {
                    startedLatch.countDown();
                    try {
                        out.sendAsync(serializeLong(3));
                        outcome.set("unexpected-success");
                    } catch (final InterruptedException e) {
                        outcome.set(e);
                        Thread.currentThread().interrupt();
                    } catch (final Throwable t) {
                        outcome.set(t);
                    }
                });
                caller.setDaemon(true);
                caller.start();

                assertTrue(startedLatch.await(2, TimeUnit.SECONDS), "caller thread should have started");
                // Give the caller a moment to enter offer(timeout).
                MILLISECONDS.sleep(50);
                caller.interrupt();
                caller.join(2_000);

                assertFalse(caller.isAlive(), "caller thread should exit after interrupt");
                assertInstanceOf(
                        InterruptedException.class,
                        outcome.get(),
                        "sendAsync should throw InterruptedException, got: " + outcome.get());

                // Cleanup: unblock writer, signal done, drain.
                blockingOut.unlock();
                out.done();
                workGroup.join();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /// Waits until the producer has sent exactly `limit` messages, then checks that it stays there. Waiting for the
    /// limit (instead of sleeping a fixed time) keeps the test reliable on slow machines.
    private static void assertBlockedByBackpressureAt(
            final int limit, final AtomicInteger messagesSent, final Thread producer) throws InterruptedException {
        assertEventuallyEquals(
                limit, messagesSent::get, Duration.ofSeconds(5), "producer should reach the backpressure limit");
        MILLISECONDS.sleep(100);
        assertTrue(producer.isAlive(), "Producer thread should be alive");
        assertEquals(limit, messagesSent.get(), "producer should be blocked by backpressure");
    }

    private static AsyncOutputStream<byte[]> newOut(final DataOutputStream out) {
        return new AsyncOutputStream<>(out, BYTES, DEFAULT_QUEUE_SIZE, DEFAULT_FLUSH_INTERVAL, DEFAULT_TIMEOUT);
    }

    private void verifyOrderedMessages(int messagesCount, byte[] data) throws IOException {
        final BufferedData dataIn = BufferedData.wrap(data);
        for (int i = 0; i < messagesCount; i++) {
            assertEquals(Long.BYTES, dataIn.readVarInt(false), "message length should be Long.BYTES");
            assertEquals(i, dataIn.readLong(), "messages should be drained in send order");
        }
        assertEquals(
                AsyncOutputStream.END_OF_STREAM, dataIn.readVarInt(false), "end of stream should follow all messages");
        assertEquals(0, dataIn.remaining(), "no bytes after the end of stream marker");
    }

    private static byte[] serializeLong(final long value) {
        final byte[] bytes = new byte[Long.BYTES];
        BufferedData.wrap(bytes).writeLong(value);
        return bytes;
    }

    private static byte[] encodeProducerMsg(final int producerId, final int seq) {
        return serializeLong(((long) producerId << 32) | (seq & 0xFFFFFFFFL));
    }

    private static void sleepUninterruptibly(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Writes and reads byte array messages as they are. Tests override single methods to simulate bad codecs. */
    private static class BytesCodec extends MessageCodec<byte[]> {

        @NonNull
        @Override
        protected byte[] parseMessage(@NonNull final ReadableSequentialData input) {
            final byte[] bytes = new byte[Math.toIntExact(input.remaining())];
            input.readBytes(bytes);
            return bytes;
        }

        @Override
        protected void writeImpl(@NonNull final byte[] item, @NonNull final WritableSequentialData output) {
            output.writeBytes(item);
        }

        @Override
        public int measureRecord(@NonNull final byte[] item) {
            return item.length;
        }
    }
}
