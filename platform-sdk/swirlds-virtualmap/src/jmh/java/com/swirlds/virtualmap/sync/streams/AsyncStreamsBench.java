// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeRequest;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import com.swirlds.virtualmap.test.fixtures.sync.PairedStreams;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.hiero.base.concurrent.pool.StandardWorkGroup;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/// Compares where reconnect messages are serialized and parsed: on the threads that send and receive them, as before
/// #28688, or on the background threads of [AsyncOutputStream] and [AsyncInputStream], as now. Both run from the
/// same jar, on the current streams:
/// - `senderThreads`, before #28688: every sender allocates a `byte[]` for its message, serializes the message into
///   it, and queues the array. The streams pass the arrays through as they are. Every receiver parses the arrays it
///   takes. Serialization and parsing run on `threads` threads each side.
/// - `streamThread`, now: senders queue message objects, the writer thread serializes them into its reused frame
///   buffer, and the reader thread parses them from its reused message buffer. Serialization and parsing run on one
///   thread each side.
///
/// One pass is [#MESSAGES] messages from `threads` sender threads, through an [AsyncOutputStream], a loopback socket
/// and an [AsyncInputStream], to `threads` receiver threads. The score is messages per second
/// (`@OperationsPerInvocation`), and `-prof gc` reports `gc.alloc.rate.norm` in bytes per message. The streams use
/// the default reconnect settings, and the receivers wait with [YieldStrategy#SLEEP], as the reconnect tasks do.
///
/// Parameters:
/// - `threads`: sender and receiver threads. 16 is the default number of the learner's send and receive threads and
///   of the teacher's receive threads, so it shows whether one stream thread can keep up with them.
/// - `message`: [Message#REQUEST] (24 bytes), [Message#CLEAN_RESPONSE] (6 bytes), the two most frequent messages,
///   and [Message#LEAF_RESPONSE] (243 bytes, a 32-byte key and a 200-byte value). Paths are near 2^31, as in a
///   state of a billion leaves, so they take 5 bytes.
///
/// `senderThreads` is a replay of the old code on the new streams, not the old streams. It copies each message once
/// more on each side than the old streams did: the writer copies the array into its frame buffer instead of writing
/// it directly, and the reader copies the message out of its buffer into a new array instead of reading into one.
/// The old streams allocated the same arrays, so allocation per message is the same as before. The extra copies are
/// small for these sizes, and make `senderThreads` slightly slower than the old code.
///
/// Messages are built once per trial, so neither side counts their allocation. In production, senders build them in
/// both cases.
///
/// Run, with the jar from `./gradlew :swirlds-virtualmap:jmhJarWithMergedServiceFiles`:
/// ```
/// java -jar platform-sdk/swirlds-virtualmap/build/libs/swirlds-virtualmap-*-jmh-merged.jar \
///     AsyncStreamsBench -prof gc
/// ```
/// To run one case, select its method and parameters, e.g. `'AsyncStreamsBench\.streamThread$' -p threads=16`.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(value = 2, jvmArgsAppend = "-Xmx4g")
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
public class AsyncStreamsBench {

    /// Messages per pass. A constant, because `@OperationsPerInvocation` needs one. Divisible by every `threads`.
    static final int MESSAGES = 1 << 20;

    /// Paths start here, near the leaves of a state of a billion leaves.
    private static final long FIRST_PATH = 1L << 31;

    private static final long FIRST_LEAF_PATH = FIRST_PATH;
    private static final long LAST_LEAF_PATH = 2 * FIRST_PATH;

    /// The default `hashPrefixLength` of the learner.
    private static final int HASH_PREFIX_LENGTH = 16;

    // Default reconnect settings, see VirtualMapLearnerSyncConfig and VirtualMapTeacherSyncConfig
    private static final int BUFFER_SIZE = 10_000;
    private static final Duration FLUSH_INTERVAL = Duration.ofMillis(8);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int MAX_MESSAGE_SIZE = 8_000_000;

    private static final Bytes HASH;
    private static final Bytes KEY;
    private static final Bytes VALUE;

    static {
        final Random random = new Random(28688);
        HASH = randomBytes(random, 32);
        KEY = randomBytes(random, 32);
        VALUE = randomBytes(random, 200);
    }

    public enum Message {
        REQUEST(PullVirtualTreeRequest.CODEC) {
            @Override
            Object create(final long path) {
                return new PullVirtualTreeRequest(path, HASH, HASH_PREFIX_LENGTH);
            }

            @Override
            long pathOf(final Object message) {
                return ((PullVirtualTreeRequest) message).path();
            }
        },
        CLEAN_RESPONSE(PullVirtualTreeResponse.CODEC) {
            @Override
            Object create(final long path) {
                return new PullVirtualTreeResponse(path, true, FIRST_LEAF_PATH, LAST_LEAF_PATH, null);
            }

            @Override
            long pathOf(final Object message) {
                return ((PullVirtualTreeResponse) message).path();
            }
        },
        LEAF_RESPONSE(PullVirtualTreeResponse.CODEC) {
            @Override
            Object create(final long path) {
                return new PullVirtualTreeResponse(
                        path, false, FIRST_LEAF_PATH, LAST_LEAF_PATH, new VirtualLeafBytes<>(path, KEY, VALUE));
            }

            @Override
            long pathOf(final Object message) {
                return ((PullVirtualTreeResponse) message).path();
            }
        };

        final Codec<Object> codec;

        @SuppressWarnings("unchecked")
        Message(final Codec<?> codec) {
            this.codec = (Codec<Object>) codec;
        }

        abstract Object create(long path);

        abstract long pathOf(Object message);
    }

    @Param({"1", "4", "16"})
    public int threads;

    @Param
    public Message message;

    /// The messages of a pass, with paths from [#FIRST_PATH]. The same objects in every pass.
    private Object[] messages;

    /// The loopback socket of every pass. The streams of a pass end with an end of stream marker, so the next pass
    /// starts on a clean connection.
    private PairedStreams streams;

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        messages = new Object[MESSAGES];
        for (int i = 0; i < MESSAGES; i++) {
            messages[i] = message.create(FIRST_PATH + i);
        }
        streams = new PairedStreams();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        streams.close();
    }

    /// Before #28688: serialized by the senders, parsed by the receivers.
    @Benchmark
    @OperationsPerInvocation(MESSAGES)
    public void senderThreads() throws Exception {
        final Codec<Object> codec = message.codec;
        pass(BytesCodec.INSTANCE, m -> serialize(codec, m), bytes -> parse(codec, bytes));
    }

    /// Now: serialized and parsed by the stream threads.
    @Benchmark
    @OperationsPerInvocation(MESSAGES)
    public void streamThread() throws Exception {
        pass(message.codec, Function.identity(), Function.identity());
    }

    /// One pass. Senders take equal slices of [#messages], the last one to finish ends the output stream, and
    /// receivers read until the input stream ends. Checks that every message arrived once.
    ///
    /// @param codec    the codec of the streams
    /// @param toWire   what a sender does to a message before it queues it
    /// @param fromWire what a receiver does to what it takes from the input stream, to get the message
    private <W> void pass(final Codec<W> codec, final Function<Object, W> toWire, final Function<W, Object> fromWire)
            throws Exception {
        final AtomicInteger sendersLeft = new AtomicInteger(threads);
        final AtomicLong received = new AtomicLong();
        final AtomicLong pathOffsetSum = new AtomicLong();
        final int perSender = MESSAGES / threads;

        try (final StandardWorkGroup workGroup = new StandardWorkGroup(getStaticThreadManager(), "async-streams")) {
            final AsyncOutputStream<W> out =
                    new AsyncOutputStream<>(streams.getTeacherOutput(), codec, BUFFER_SIZE, FLUSH_INTERVAL, TIMEOUT);
            final AsyncInputStream<W> in =
                    new AsyncInputStream<>(streams.getLearnerInput(), codec, BUFFER_SIZE, TIMEOUT, MAX_MESSAGE_SIZE);
            out.start(workGroup);
            in.start(workGroup);

            for (int t = 0; t < threads; t++) {
                final int from = t * perSender;
                workGroup.fork("sender", () -> {
                    try {
                        for (int i = from; i < from + perSender; i++) {
                            out.sendAsync(toWire.apply(messages[i]));
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Sender interrupted", e);
                    } finally {
                        // Also on failure, so the streams end, and the pass fails in the check below
                        if (sendersLeft.decrementAndGet() == 0) {
                            out.done();
                        }
                    }
                });
                workGroup.fork("receiver", () -> {
                    long count = 0;
                    long sum = 0;
                    W wire;
                    while ((wire = in.readOrWait(YieldStrategy.SLEEP)) != null) {
                        // Reading the path keeps the parsed message from being optimized away
                        sum += message.pathOf(fromWire.apply(wire)) - FIRST_PATH;
                        count++;
                    }
                    received.addAndGet(count);
                    pathOffsetSum.addAndGet(sum);
                });
            }
            workGroup.join();
        }

        final long expectedSum = (long) MESSAGES * (MESSAGES - 1) / 2;
        if ((received.get() != MESSAGES) || (pathOffsetSum.get() != expectedSum)) {
            throw new IllegalStateException("Expected " + MESSAGES + " messages with path offsets summing to "
                    + expectedSum + ", got " + received.get() + " summing to " + pathOffsetSum.get());
        }
    }

    /// Serializes a message into a new array, as the senders did before #28688.
    private static byte[] serialize(final Codec<Object> codec, final Object message) {
        final byte[] bytes = new byte[codec.measureRecord(message)];
        try {
            codec.write(message, BufferedData.wrap(bytes));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes;
    }

    /// Parses a message from its array, as the receivers did before #28688.
    private static Object parse(final Codec<Object> codec, final byte[] bytes) {
        try {
            return codec.parse(BufferedData.wrap(bytes));
        } catch (final ParseException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Bytes randomBytes(final Random random, final int length) {
        final byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return Bytes.wrap(bytes);
    }

    /// Passes serialized messages through the streams as they are, so the streams carry the same frames as before
    /// #28688.
    private static final class BytesCodec extends MessageCodec<byte[]> {

        static final BytesCodec INSTANCE = new BytesCodec();

        /// Copies the message into a new array, as the old reader thread read every message into a new array.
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
