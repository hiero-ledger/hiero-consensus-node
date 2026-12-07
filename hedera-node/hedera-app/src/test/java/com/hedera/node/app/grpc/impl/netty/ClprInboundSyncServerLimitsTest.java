// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl.netty;

import static com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition.parseSyncPayload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.grpc.impl.ClprStreamingSyncMethod;
import com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import com.hedera.node.app.workflows.clpr.ClprStreamingSyncSession;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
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
                .satisfies(e -> assertThat(((StatusException) e).getStatus().getCode())
                        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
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
                .satisfies(e -> {
                    final var status = ((StatusException) e).getStatus();
                    assertThat(status.getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                    assertThat(status.getDescription()).contains("idle");
                });
    }

    @Test
    @Timeout(60)
    @DisplayName("a stream is closed once it has been open for clpr.syncTimeoutSeconds")
    void closesAStreamAtItsLifetime() throws Exception {
        startServer(configWith("clpr.syncTimeoutSeconds", "1"), ClprInboundSyncServerLimitsTest::openSession);

        final var stream = openStream();
        assertThatThrownBy(() -> read(stream))
                .isInstanceOf(StatusException.class)
                .satisfies(e -> {
                    final var status = ((StatusException) e).getStatus();
                    assertThat(status.getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                    assertThat(status.getDescription()).contains("lifetime");
                });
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
        final var workflow = new ClprSyncWorkflow() {
            @NonNull
            @Override
            public ClprStreamingSyncSession openStreamingSync() {
                throw new UnsupportedOperationException();
            }

            @NonNull
            @Override
            public ClprStreamingSyncSession openStreamingSync(
                    @NonNull final String correlationId, @NonNull final ClprInboundSyncLimits.Permit permit) {
                sessionsOpened.incrementAndGet();
                return sessions.create();
            }
        };
        final var syncMethod = new ClprStreamingSyncMethod(
                workflow, new ClprInboundSyncLimits(configProvider, new NoOpMetrics()), configProvider);
        final var hapi = ServerServiceDefinition.builder("test.Hapi")
                .addMethod(PING, ServerCalls.asyncUnaryCall((request, observer) -> {
                    observer.onNext(new byte[] {1});
                    observer.onCompleted();
                }))
                .build();
        final var sync = NettyGrpcServerManager.addClprStreamingSync(
                ServerServiceDefinition.builder(ClprEndpointServiceDefinition.SERVICE_NAME)
                        .build(),
                syncMethod);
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
        return ClientCalls.blockingBidiStreamingCall(
                newChannel(), SYNC, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS));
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

    private static ConfigProvider configWith(@NonNull final String key, @NonNull final String value) {
        final var config =
                HederaTestConfigBuilder.create().withValue(key, value).getOrCreateConfig();
        final var versioned = new VersionedConfigImpl(config, 1);
        return () -> versioned;
    }
}
