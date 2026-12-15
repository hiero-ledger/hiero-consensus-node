// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl.netty;

import static com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition.parseSyncPayload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.grpc.impl.ClprStreamingSyncMethod;
import com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition;
import com.hedera.node.app.workflows.clpr.ClprEndpointClient.ClprSyncException;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import com.hedera.node.app.workflows.clpr.ClprStreamingSyncSession;
import com.hedera.node.app.workflows.clpr.ClprSyncCloseReason;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.BlockingClientCall;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Exercises the inbound CLPR sync limits over a real Netty server built as in production: handlers run directly on a
 * single worker event loop, which a HAPI method shares with the sync method.
 */
class ClprInboundSyncServerLimitsTest {
    private static final Bytes CHANNEL_ID =
            Bytes.fromHex("01000000000000000000000000000000000000000000000000000000000000ab");

    private static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(final byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(final InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }
    };

    private static final MethodDescriptor<byte[], byte[]> PING = MethodDescriptor.<byte[], byte[]>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Hapi/ping")
            .setRequestMarshaller(BYTES)
            .setResponseMarshaller(BYTES)
            .build();

    private static final MethodDescriptor<byte[], byte[]> SYNC = MethodDescriptor.<byte[], byte[]>newBuilder()
            .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
            .setFullMethodName(ClprEndpointServiceDefinition.SYNC_FULL_METHOD_NAME)
            .setRequestMarshaller(BYTES)
            .setResponseMarshaller(BYTES)
            .build();

    /** Streams whose sessions block, one for each of the sync method's two workers. */
    private static final int BUSY_STREAMS = 2;

    private final List<ManagedChannel> channels = new ArrayList<>();
    private final AtomicInteger sessionsOpened = new AtomicInteger();

    @Nullable
    private Server server;

    @Nullable
    private EventLoopGroup boss;

    @Nullable
    private EventLoopGroup worker;

    @AfterEach
    void tearDown() throws InterruptedException {
        channels.forEach(ManagedChannel::shutdownNow);
        if (server != null) {
            server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        }
        if (boss != null) {
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
        if (worker != null) {
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a HAPI call on the same event loop is answered while a sync session is busy")
    void hapiCallIsNotBlockedBySessionWork() throws Exception {
        final var sessionEntered = new CountDownLatch(1);
        final var releaseSession = new CountDownLatch(1);
        startServer(
                HederaTestConfigBuilder.createConfigProvider(), () -> blockingSession(sessionEntered, releaseSession));
        try {
            final var stream = openStream();
            assertThat(stream.write(bytes(opening()))).isTrue();
            assertThat(sessionEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // The session is stuck in onMessage. Before this fix it was stuck on the only event loop, so the ping
            // below waited for it and failed at its deadline.
            final long start = System.nanoTime();
            ClientCalls.blockingUnaryCall(
                    newChannel(), PING, CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), new byte[] {0});
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5_000);
        } finally {
            releaseSession.countDown();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream beyond the node-wide limit is refused before any session is opened")
    void refusesStreamsBeyondTheNodeLimit() throws Exception {
        startServer(configWith("clpr.inboundSyncMaxStreams", "1"), ClprInboundSyncServerLimitsTest::openSession);

        final var first = openStream();
        assertThat(first.write(bytes(opening()))).isTrue();
        assertThat(read(first)).isNotNull();

        final var second = openStream();
        assertThatThrownBy(() -> read(second))
                .isInstanceOf(StatusException.class)
                .satisfies(e -> thenClosedFor((StatusException) e, ClprSyncCloseReason.BUSY));
        assertThat(sessionsOpened).hasValue(1);
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream's slot is released when it completes")
    void releasesTheSlotOnCompletion() throws Exception {
        startServer(configWith("clpr.inboundSyncMaxStreams", "1"), ClprInboundSyncServerLimitsTest::openSession);

        final var first = openStream();
        assertThat(first.write(bytes(opening()))).isTrue();
        assertThat(read(first)).isNotNull();
        first.halfClose();
        assertThat(read(first)).isNull();

        assertAdmittedEventually();
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream's slot is released when the caller cancels it")
    void releasesTheSlotOnCancel() throws Exception {
        startServer(configWith("clpr.inboundSyncMaxStreams", "1"), ClprInboundSyncServerLimitsTest::openSession);

        final var first = openStream();
        assertThat(first.write(bytes(opening()))).isTrue();
        assertThat(read(first)).isNotNull();
        first.cancel("test", null);

        assertAdmittedEventually();
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream whose caller goes quiet is closed at the idle deadline")
    void closesAnIdleStream() throws Exception {
        startServer(configWith("clpr.inboundSyncIdleTimeout", "300ms"), ClprInboundSyncServerLimitsTest::openSession);

        final var stream = openStream();
        assertThat(stream.write(bytes(opening()))).isTrue();
        assertThat(read(stream)).isNotNull();

        assertThatThrownBy(() -> read(stream))
                .isInstanceOf(StatusException.class)
                .satisfies(e -> thenClosedFor((StatusException) e, ClprSyncCloseReason.IDLE_DEADLINE));
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream is closed once it has been open for clpr.syncTimeoutSeconds")
    void closesAStreamAtItsLifetime() throws Exception {
        startServer(
                configWith("clpr.syncTimeoutSeconds", "1", "clpr.inboundSyncFirstFrameTimeout", "30s"),
                ClprInboundSyncServerLimitsTest::openSession);

        final var stream = openStream();
        assertThatThrownBy(() -> read(stream))
                .isInstanceOf(StatusException.class)
                .satisfies(e -> thenClosedFor((StatusException) e, ClprSyncCloseReason.LIFETIME_DEADLINE));
    }

    @Test
    @Timeout(60)
    @DisplayName(
            "a silent stream is closed at its first-frame deadline, and its slot returned, while every worker is busy")
    void closesASilentStreamWhileTheWorkersAreBusy() throws Exception {
        final var entered = new CountDownLatch(BUSY_STREAMS);
        final var release = new CountDownLatch(1);
        startServer(
                configWith("clpr.inboundSyncFirstFrameTimeout", "300ms", "clpr.inboundSyncMaxStreams", "3"),
                () -> sessionsOpened.get() <= BUSY_STREAMS ? blockingSession(entered, release) : openSession());
        try {
            occupyEveryWorker(entered);

            final var quiet = openStream(5);
            final long start = System.nanoTime();
            assertThatThrownBy(() -> read(quiet))
                    .isInstanceOf(StatusException.class)
                    .satisfies(e -> thenClosedFor((StatusException) e, ClprSyncCloseReason.FIRST_FRAME_DEADLINE));
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5_000);

            // Its slot went back, so another stream is admitted although both workers are still busy.
            openStream();
            awaitSessionsOpened(BUSY_STREAMS + 2);
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a cancelled stream's queued frame is dropped, and its slot held until the workers reach it")
    void cancelledStreamHoldsItsSlotUntilItsQueuedFrameIsDropped() throws Exception {
        final var entered = new CountDownLatch(BUSY_STREAMS);
        final var release = new CountDownLatch(1);
        final var cancelledSession = openSession();
        final var probe = new ListenerProbe();
        startServer(
                configWith("clpr.inboundSyncMaxStreams", "3"),
                () -> {
                    final int n = sessionsOpened.get();
                    if (n <= BUSY_STREAMS) {
                        return blockingSession(entered, release);
                    }
                    return n == BUSY_STREAMS + 1 ? cancelledSession : openSession();
                },
                probe);
        try {
            occupyEveryWorker(entered);
            await().atMost(Duration.ofSeconds(10)).until(() -> probe.messagesReturned.get() == BUSY_STREAMS);

            // This stream's frame waits for a worker: the server has queued it once its listener's onMessage returns.
            final var cancelled = openStream();
            assertThat(cancelled.write(bytes(opening()))).isTrue();
            await().atMost(Duration.ofSeconds(10)).until(() -> probe.messagesReturned.get() == BUSY_STREAMS + 1);

            // Then its caller cancels; the server has handled that once its listener's onCancel returns.
            cancelled.cancel("test", null);
            await().atMost(Duration.ofSeconds(10)).until(() -> probe.cancelsReturned.get() == 1);

            // Both workers are still blocked, so the cancelled stream still holds its slot.
            final var next = openStream(5);
            assertThatThrownBy(() -> read(next))
                    .isInstanceOf(StatusException.class)
                    .satisfies(e -> assertThat(((StatusException) e).getStatus().getCode())
                            .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
        } finally {
            release.countDown();
        }

        assertAdmittedEventually();
        verify(cancelledSession, never()).onMessage(any());
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream past its source address's limit is refused as source-address-busy before a session opens")
    void refusesStreamsBeyondTheSourceAddressLimit() throws Exception {
        startServer(
                configWith("clpr.inboundSyncMaxStreams", "4", "clpr.inboundSyncMaxStreamsPerSourceAddress", "1"),
                ClprInboundSyncServerLimitsTest::openSession,
                new RemoteAddressOverride(new InetSocketAddress("192.0.2.1", 50211)));

        final var first = openStream();
        assertThat(first.write(bytes(opening()))).isTrue();
        assertThat(read(first)).isNotNull();

        final var second = openStream();
        second.write(bytes(opening()));
        final var failure = catchFailure(second);
        thenClosedFor(failure, ClprSyncCloseReason.SOURCE_ADDRESS_BUSY);
        assertThat(ClprSyncCloseReason.of(new ClprSyncException("Streaming sync read failed", failure)))
                .contains(ClprSyncCloseReason.SOURCE_ADDRESS_BUSY);
        assertThat(sessionsOpened).hasValue(1);
    }

    @Test
    @Timeout(60)
    @DisplayName("a refusal reaches a client wrapped as the sync client wraps it, and is recognized as a close reason")
    void refusalIsRecognizedThroughTheClientsWrapping() throws Exception {
        startServer(configWith("clpr.inboundSyncMaxStreams", "0"), ClprInboundSyncServerLimitsTest::openSession);

        final var refused = openStream();
        StatusException failure;
        try {
            refused.write(bytes(opening()));
            failure = catchFailure(refused);
        } catch (final StatusException e) {
            // The refusal can reach the client before its first write, which then fails with it
            failure = e;
        }

        assertThat(ClprSyncCloseReason.of(new ClprSyncException("Streaming sync read failed", failure)))
                .contains(ClprSyncCloseReason.BUSY);
        assertThat(sessionsOpened).hasValue(0);
    }

    @Test
    @Timeout(60)
    @DisplayName("a deadline the client reaches on its own names no close reason, so it still counts against the peer")
    void clientDeadlineNamesNoCloseReason() throws Exception {
        startServer(
                configWith("clpr.inboundSyncFirstFrameTimeout", "30s", "clpr.inboundSyncIdleTimeout", "30s"),
                ClprInboundSyncServerLimitsTest::openSession);

        final var stream = openStream(1);
        final var failure = catchFailure(stream);

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(ClprSyncCloseReason.of(new ClprSyncException("Streaming sync read failed", failure)))
                .isEmpty();
    }

    /** Reads {@code call} until it fails, and returns the failure. */
    @NonNull
    private static StatusException catchFailure(@NonNull final BlockingClientCall<byte[], byte[]> call) {
        try {
            read(call);
        } catch (final StatusException e) {
            return e;
        } catch (final Exception e) {
            throw new AssertionError("expected a StatusException", e);
        }
        throw new AssertionError("expected the call to fail");
    }

    /** Asserts that the server closed the call with {@code reason}'s status, naming it in the trailers. */
    private static void thenClosedFor(@NonNull final StatusException e, @NonNull final ClprSyncCloseReason reason) {
        assertThat(e.getStatus().getCode()).isEqualTo(reason.status().getCode());
        assertThat(e.getStatus().getDescription()).isEqualTo(reason.status().getDescription());
        assertThat(e.getTrailers()).isNotNull();
        assertThat(e.getTrailers().get(ClprSyncCloseReason.TRAILER)).isEqualTo(reason.wireName());
    }

    /**
     * Reports every call as coming from {@code remoteAddress}: the transport attribute the server reads a caller's
     * source address from. The test's own calls arrive over loopback, which per-source-address limits skip.
     */
    private record RemoteAddressOverride(@NonNull SocketAddress remoteAddress) implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                final ServerCall<ReqT, RespT> call, final Metadata headers, final ServerCallHandler<ReqT, RespT> next) {
            final var attributes = call.getAttributes().toBuilder()
                    .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, remoteAddress)
                    .build();
            return next.startCall(
                    new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                        @Override
                        public Attributes getAttributes() {
                            return attributes;
                        }
                    },
                    headers);
        }
    }

    /** Counts the sync handler's listener callbacks once they return, so a test can wait for the server's side. */
    private static final class ListenerProbe implements ServerInterceptor {
        private final AtomicInteger messagesReturned = new AtomicInteger();
        private final AtomicInteger cancelsReturned = new AtomicInteger();

        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                final ServerCall<ReqT, RespT> call, final Metadata headers, final ServerCallHandler<ReqT, RespT> next) {
            return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(
                    next.startCall(call, headers)) {
                @Override
                public void onMessage(final ReqT message) {
                    super.onMessage(message);
                    messagesReturned.incrementAndGet();
                }

                @Override
                public void onCancel() {
                    super.onCancel();
                    cancelsReturned.incrementAndGet();
                }
            };
        }
    }

    /** Opens {@link #BUSY_STREAMS} streams whose sessions block, and waits until each holds a worker. */
    private void occupyEveryWorker(@NonNull final CountDownLatch entered) throws Exception {
        for (int i = 0; i < BUSY_STREAMS; i++) {
            assertThat(openStream().write(bytes(opening()))).isTrue();
        }
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private void awaitSessionsOpened(final int expected) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sessionsOpened.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(sessionsOpened).hasValueGreaterThanOrEqualTo(expected);
    }

    /** Opens new streams until one is admitted, as the server releases a slot after the client sees the end. */
    private void assertAdmittedEventually() throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final var next = openStream();
            next.write(bytes(opening()));
            try {
                if (read(next) != null) {
                    return;
                }
            } catch (final StatusException e) {
                assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
            }
            Thread.sleep(50);
        }
        fail("no stream was admitted after the first one ended");
    }

    private void startServer(@NonNull final ConfigProvider configProvider, @NonNull final SessionFactory sessions)
            throws Exception {
        startServer(configProvider, sessions, null);
    }

    private void startServer(
            @NonNull final ConfigProvider configProvider,
            @NonNull final SessionFactory sessions,
            @Nullable final ServerInterceptor syncInterceptor)
            throws Exception {
        final var workflow = new ClprSyncWorkflow() {
            @NonNull
            @Override
            public ClprStreamingSyncSession openStreamingSync(
                    @NonNull final String correlationId, @NonNull final ClprInboundSyncLimits.Permit permit) {
                sessionsOpened.incrementAndGet();
                return sessions.create();
            }
        };
        final var metrics = new NoOpMetrics();
        final var syncMethod = new ClprStreamingSyncMethod(
                workflow, new ClprInboundSyncLimits(configProvider, metrics), configProvider, metrics);
        final var hapi = ServerServiceDefinition.builder("test.Hapi")
                .addMethod(PING, ServerCalls.asyncUnaryCall((request, observer) -> {
                    observer.onNext(new byte[] {1});
                    observer.onCompleted();
                }))
                .build();
        final var syncService = NettyGrpcServerManager.addClprStreamingSync(
                ServerServiceDefinition.builder(ClprEndpointServiceDefinition.SERVICE_NAME)
                        .build(),
                syncMethod);
        final var sync =
                syncInterceptor == null ? syncService : ServerInterceptors.intercept(syncService, syncInterceptor);
        boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        server = NettyServerBuilder.forPort(0)
                .channelType(NioServerSocketChannel.class)
                .bossEventLoopGroup(boss)
                .workerEventLoopGroup(worker)
                .directExecutor()
                .addService(hapi)
                .addService(sync)
                .build()
                .start();
    }

    @NonNull
    private BlockingClientCall<byte[], byte[]> openStream() {
        return openStream(30);
    }

    @NonNull
    private BlockingClientCall<byte[], byte[]> openStream(final long deadlineSeconds) {
        return ClientCalls.blockingBidiStreamingCall(
                newChannel(), SYNC, CallOptions.DEFAULT.withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS));
    }

    @NonNull
    private ManagedChannel newChannel() {
        final var channel = NettyChannelBuilder.forAddress("localhost", server.getPort())
                .usePlaintext()
                .build();
        channels.add(channel);
        return channel;
    }

    @Nullable
    private static ClprStreamingSyncPayload read(@NonNull final BlockingClientCall<byte[], byte[]> call)
            throws Exception {
        final var response = call.read();
        return response == null ? null : parseSyncPayload(Bytes.wrap(response));
    }

    @NonNull
    private static ClprStreamingSyncPayload opening() {
        return ClprStreamingSyncPayload.newBuilder()
                .channelId(CHANNEL_ID)
                .bundleRequest(ClprBundleRequest.newBuilder().currentReceivedMessageId(0L))
                .build();
    }

    @NonNull
    private static byte[] bytes(@NonNull final ClprStreamingSyncPayload payload) {
        return ClprStreamingSyncPayload.PROTOBUF.toBytes(payload).toByteArray();
    }

    @FunctionalInterface
    private interface SessionFactory {
        @NonNull
        ClprStreamingSyncSession create();
    }

    /** A session that answers every message with a terminal reply and never completes on its own. */
    @NonNull
    private static ClprStreamingSyncSession openSession() {
        final var session = mock(ClprStreamingSyncSession.class);
        given(session.onMessage(any())).willAnswer(inv -> terminal());
        given(session.isComplete()).willReturn(false);
        return session;
    }

    /** A session whose first message blocks until released, standing in for slow verification. */
    @NonNull
    private static ClprStreamingSyncSession blockingSession(
            @NonNull final CountDownLatch entered, @NonNull final CountDownLatch release) {
        final var session = mock(ClprStreamingSyncSession.class);
        given(session.onMessage(any())).willAnswer(inv -> {
            entered.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) {
                throw new StatusRuntimeException(Status.DEADLINE_EXCEEDED);
            }
            return terminal();
        });
        given(session.isComplete()).willReturn(false);
        return session;
    }

    @NonNull
    private static ClprStreamingSyncPayload terminal() {
        return ClprStreamingSyncPayload.newBuilder().channelId(CHANNEL_ID).build();
    }

    /** A configuration with each property in {@code keysAndValues}, given as a key followed by its value. */
    private static ConfigProvider configWith(@NonNull final String... keysAndValues) {
        final var builder = HederaTestConfigBuilder.create();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            builder.withValue(keysAndValues[i], keysAndValues[i + 1]);
        }
        final var versioned = new VersionedConfigImpl(builder.getOrCreateConfig(), 1);
        return () -> versioned;
    }
}
