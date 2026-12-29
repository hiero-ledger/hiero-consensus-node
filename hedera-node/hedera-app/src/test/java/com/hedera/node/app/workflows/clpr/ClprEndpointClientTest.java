// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprBundleResponse;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition;
import com.hedera.node.app.workflows.clpr.ClprEndpointClient.ClprSyncException;
import com.hedera.node.app.workflows.clpr.ClprEndpointClientImpl.ClientException;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.UnknownFieldException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Deadline;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import io.netty.handler.ssl.SslContextBuilder;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies that {@link ClprEndpointClient} establishes a TLS channel against a peer's HAPI TLS listener only when the
 * peer presents exactly the certificate its manifest endpoint lists, whatever that certificate's subject: the test
 * server presents a self-signed certificate whose subject does not match the host it is dialed on, as an
 * operator-provisioned HAPI TLS certificate may, and a client pinned to another certificate is refused.
 *
 * <p>Tests spin up a real Netty gRPC server so a successful round-trip proves the TLS handshake actually works.
 */
class ClprEndpointClientTest {

    private static Deadline deadline() {
        return Deadline.after(10, TimeUnit.SECONDS);
    }

    /** How long to wait for the peer to observe a cancellation — well under the RPC deadline, so a call left
     * pinned until its deadline fails this wait rather than satisfying it. */
    private static final long CANCEL_TIMEOUT_SECONDS = 5;

    private static final Bytes CHANNEL_ID =
            Bytes.fromHex("01000000000000000000000000000000000000000000000000000000000000ab");

    /** The server's self-signed HAPI TLS certificate; its subject deliberately does not match {@code 127.0.0.1}. */
    private static ClprTestTlsCert serverCert;

    /** {@link #serverCert}, DER-encoded, as the server's manifest endpoint lists it. */
    private static Bytes serverCertificate;

    /** Another certificate with the same subject, which the server does not present. */
    private static Bytes otherCertificate;

    /** A simple byte-array marshaller mirroring the one used by {@link ClprEndpointClient}. */
    private static final MethodDescriptor.Marshaller<byte[]> BYTE_MARSHALLER = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(final byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(final InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (final Exception e) {
                throw new RuntimeException(e);
            }
        }
    };

    private Server server;

    @BeforeAll
    static void generateTestCerts() throws Exception {
        serverCert = new ClprTestTlsCert("unrelated-host.example");
        serverCertificate = Bytes.wrap(serverCert.der());
        otherCertificate = Bytes.wrap(new ClprTestTlsCert("unrelated-host.example").der());
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        if (server != null) {
            server.shutdownNow().awaitTermination();
            server = null;
        }
    }

    @Nested
    class StreamingSync {

        @Test
        void dnsEnabledCacheSyncsWithLocalhostOverTls() throws Exception {
            final var config = HederaTestConfigBuilder.create()
                    .withValue("clpr.allowDnsPeerEndpoints", "true")
                    .withValue("clpr.additionalPeerEndpointCidrs", "127.0.0.1/32,::1/128")
                    .getOrCreateConfig();
            final var cache = new ClprEndpointClientCache(() -> new VersionedConfigImpl(config, 1));
            final var reply = buildStreamingSyncPayload(null, null);
            final int port = startStreamingServer(new ClprStreamingSyncPayload[] {reply}, new CopyOnWriteArrayList<>());
            final var deadline = deadline();
            try (final var call = cache.clientFor("localhost", port, serverCertificate, deadline)
                    .sync(deadline)) {
                call.write(buildStreamingSyncPayload(8, null));
                call.halfClose();
                assertThat(call.read()).isEqualTo(reply);
            } finally {
                cache.close();
            }
        }

        @Test
        void rejectsResponseWithUnknownFields() throws Exception {
            final var bytes = ClprStreamingSyncPayload.PROTOBUF
                    .toBytes(buildStreamingSyncPayload(null, null))
                    .append(Bytes.fromHex("c03e01"))
                    .toByteArray();
            final int port = startStreamingServer(observer -> new StreamObserver<>() {
                @Override
                public void onNext(final byte[] value) {
                    observer.onNext(bytes);
                    observer.onCompleted();
                }

                @Override
                public void onError(final Throwable error) {}

                @Override
                public void onCompleted() {}
            });

            final var client = newTlsClient(port);
            try (final var call = client.sync(deadline())) {
                call.write(buildStreamingSyncPayload(0, null));
                call.halfClose();
                assertThatThrownBy(call::read)
                        .isInstanceOf(ClprSyncException.class)
                        .hasRootCauseInstanceOf(UnknownFieldException.class);
            } finally {
                client.shutdownChannel();
            }
        }

        @Test
        @DisplayName("sync drives a multi-message exchange over TLS")
        void syncSucceedsOverTls() throws Exception {
            final var mockedResponseMessages = new ClprStreamingSyncPayload[] {
                buildStreamingSyncPayload(9, Bytes.wrap(new byte[4 * 1024 * 1024 - 114])),
                buildStreamingSyncPayload(null, null),
            };
            final var received = new CopyOnWriteArrayList<ClprStreamingSyncPayload>();

            final int port = startStreamingServer(mockedResponseMessages, received);

            final var client = newTlsClient(port);
            try (final var call = client.sync(deadline())) {
                // Msg 1: this ledger sends a bundle request to the peer ledger.
                call.write(buildStreamingSyncPayload(8, null));

                // Msg 2: peer's reply with a bundle + your own bundle request.
                final var response = call.read();
                assertThat(response).isNotNull();
                assertThat(response.channelId()).isEqualTo(CHANNEL_ID);
                assertThat(response.bundleRequest()).isEqualTo(mockedResponseMessages[0].bundleRequest());
                assertThat(response.bundleResponse()).isEqualTo(mockedResponseMessages[0].bundleResponse());

                // Msg 3: this ledger sends its first bundle, without a request.
                call.write(buildStreamingSyncPayload(null, Bytes.wrap("2nd message: bundle response")));
                call.halfClose();

                // Msg 4: peer ledger has nothing to send and closes the stream.
                final var terminal = call.read();
                assertThat(terminal).isNotNull();
                assertThat(terminal.channelId()).isEqualTo(CHANNEL_ID);
                assertThat(terminal.bundleRequest()).isNull();
                assertThat(terminal.bundleResponse()).isNull();

                // The stream is now drained: the next read observes the peer's clean close.
                assertThat(call.read()).isNull();
            } finally {
                client.shutdownChannel();
            }

            // What the peer actually received off the wire, proving write() serialized both messages correctly and that
            // bundle_request really is one-shot per side rather than repeated on every message.
            assertThat(received).hasSize(2);
            assertThat(received.get(0).channelId()).isEqualTo(CHANNEL_ID);
            assertThat(received.get(0).bundleRequest()).isNotNull();
            assertThat(received.get(0).bundleRequest().currentReceivedMessageId())
                    .isEqualTo(8L);
            assertThat(received.get(0).bundleResponse()).isNull();
            assertThat(received.get(1).channelId()).isEqualTo(CHANNEL_ID);
            assertThat(received.get(1).bundleRequest()).isNull();
            assertThat(received.get(1).bundleResponse().bundlePayload())
                    .isEqualTo(Bytes.wrap("2nd message: bundle response"));
        }

        @Test
        @DisplayName("sync write fails on closed the stream")
        void syncWriteRejectedAfterPeerCloses() throws Exception {
            // A peer running the old unary-only server: it answers the first message and closes with OK. The second
            // write must not be silently dropped, or a truncated exchange would look completely healthy.
            final var mockedResponseMessages = new ClprStreamingSyncPayload[] {buildStreamingSyncPayload(null, null)};
            final int port = startStreamingServer(mockedResponseMessages, new CopyOnWriteArrayList<>());

            final var client = newTlsClient(port);
            try (final var call = client.sync(deadline())) {
                call.write(buildStreamingSyncPayload(8, null));

                // Drain until the peer's clean close is observed, so the next write is provably a no-op at the grpc
                // layer.
                while (call.read() != null) {
                    // keep reading
                }

                assertThatThrownBy(() -> call.write(buildStreamingSyncPayload(null, Bytes.wrap("dropped bundle"))))
                        .isInstanceOf(ClprSyncException.class)
                        .hasMessageContaining("peer closed the stream");
            } finally {
                client.shutdownChannel();
            }
        }

        @Test
        @DisplayName("given a client pinned to another certificate, when the peer presents its own, then sync fails")
        void givenClientPinnedToAnotherCertificate_whenPeerPresentsItsOwn_thenSyncFails() throws Exception {
            final var received = new CopyOnWriteArrayList<ClprStreamingSyncPayload>();
            final int port = startStreamingServer(
                    new ClprStreamingSyncPayload[] {buildStreamingSyncPayload(null, null)}, received);

            final var client = new ClprEndpointClientImpl(localAddress(port), otherCertificate);
            try (final var call = client.sync(deadline())) {
                // The handshake fails, which may surface on the write or on the read, depending on timing.
                assertThatThrownBy(() -> {
                            call.write(buildStreamingSyncPayload(8, null));
                            call.read();
                        })
                        .isInstanceOf(ClprSyncException.class);
            } finally {
                client.shutdownChannel();
            }
            assertThat(received).isEmpty();
        }

        @Test
        @DisplayName("given a plaintext client, when the peer only serves TLS, then sync fails")
        void givenPlaintextClient_whenPeerOnlyServesTls_thenSyncFails() throws Exception {
            final var mockedResponseMessages = new ClprStreamingSyncPayload[] {buildStreamingSyncPayload(null, null)};
            final int port = startStreamingServer(mockedResponseMessages, new CopyOnWriteArrayList<>());

            final var client = new ClprEndpointClientImpl(localAddress(port), Bytes.EMPTY);
            try (final var call = client.sync(deadline())) {
                // The failure may surface on the write or on the read, depending on timing.
                assertThatThrownBy(() -> {
                            call.write(buildStreamingSyncPayload(8, null));
                            call.read();
                        })
                        .isInstanceOf(ClprSyncException.class);
            } finally {
                client.shutdownChannel();
            }
        }

        @Test
        @DisplayName("sync surfaces a peer error status as a ClprSyncException")
        void syncReadSurfacesPeerError() throws Exception {
            final int port = startStreamingServer(observer -> new StreamObserver<>() {
                @Override
                public void onNext(final byte[] value) {
                    observer.onError(Status.INTERNAL
                            .withDescription("verifier contract reverted")
                            .asRuntimeException());
                }

                @Override
                public void onError(final Throwable t) {
                    // no-op
                }

                @Override
                public void onCompleted() {
                    // no-op
                }
            });

            final var client = newTlsClient(port);
            try (final var call = client.sync(deadline())) {
                call.write(buildStreamingSyncPayload(8, null));

                assertThatThrownBy(call::read)
                        .isInstanceOf(ClprSyncException.class)
                        .hasMessageContaining("Streaming sync read failed");
            } finally {
                client.shutdownChannel();
            }
        }

        @Test
        @DisplayName("sync halfClose, cancel and close are idempotent")
        void syncTerminationIsIdempotent() throws Exception {
            final var mockedResponseMessages = new ClprStreamingSyncPayload[] {buildStreamingSyncPayload(null, null)};
            final int port = startStreamingServer(mockedResponseMessages, new CopyOnWriteArrayList<>());

            final var client = newTlsClient(port);
            try {
                final var call = client.sync(deadline());
                call.write(buildStreamingSyncPayload(8, null));

                // grpc's BlockingClientCall throws IllegalStateException on a repeated halfClose; the wrapper must not.
                assertThatNoException().isThrownBy(() -> {
                    call.halfClose();
                    call.halfClose();
                    call.cancel("first", null);
                    call.cancel("second", null);
                    call.close();
                    call.close();
                });
            } finally {
                client.shutdownChannel();
            }
        }

        @Test
        @DisplayName("sync close cancels an exchange abandoned part-way")
        void syncCloseReleasesAbandonedExchange() throws Exception {
            final var cancelObservedByPeer = new CountDownLatch(1);
            final int port = startStreamingServer(responseObserver -> {
                ((ServerCallStreamObserver<byte[]>) responseObserver)
                        .setOnCancelHandler(cancelObservedByPeer::countDown);
                return new StreamObserver<>() {
                    @Override
                    public void onNext(final byte[] value) {
                        // deliberately unanswered: the peer is mid-exchange when the client walks out
                    }

                    @Override
                    public void onError(final Throwable t) {
                        // no-op
                    }

                    @Override
                    public void onCompleted() {
                        // no-op
                    }
                };
            });

            final var client = newTlsClient(port);
            try {
                final ClprStreamingSyncCall abandonedCall;
                try (final var call = client.sync(deadline())) {
                    abandonedCall = call;
                    call.write(buildStreamingSyncPayload(8, null));
                    // Walk out mid-exchange without half-closing.
                    // After leaving this block, close() is called on the streaming call.
                }

                // The peer saw the stream torn down on the way out rather than left pinned until the deadline.
                assertThat(cancelObservedByPeer.await(CANCEL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        .isTrue();

                // And the handle itself is spent, so a caller that keeps going gets an exception instead of a silent
                // drop.
                assertThatThrownBy(() -> abandonedCall.write(buildStreamingSyncPayload(null, Bytes.wrap("too late"))))
                        .isInstanceOf(ClprSyncException.class);
            } finally {
                client.shutdownChannel();
            }
        }
    }

    @Test
    @DisplayName("given no TLS, then the client is constructed for plaintext")
    void givenNoTls_thenClientIsConstructedForPlaintext() {
        assertThatNoException()
                .isThrownBy(() -> new ClprEndpointClientImpl(localAddress(50211), Bytes.EMPTY).shutdownChannel());
    }

    @Nested
    @DisplayName("PinnedCertificateTrustManager")
    class PinnedCertificate {
        private final ClprEndpointClientImpl.PinnedCertificateTrustManager subject =
                new ClprEndpointClientImpl.PinnedCertificateTrustManager(serverCertificate);

        @Test
        @DisplayName("trusts a server presenting exactly the pinned certificate")
        void trustsThePinnedCertificate() {
            assertThatNoException()
                    .isThrownBy(() -> subject.checkServerTrusted(new X509Certificate[] {serverCert.cert()}, "ECDHE"));
        }

        @Test
        @DisplayName("refuses another certificate, no certificate, and every client certificate")
        void refusesEverythingElse() throws Exception {
            final var other = new ClprTestTlsCert("unrelated-host.example").cert();

            assertThatThrownBy(() -> subject.checkServerTrusted(new X509Certificate[] {other}, "ECDHE"))
                    .isInstanceOf(CertificateException.class);
            assertThatThrownBy(() -> subject.checkServerTrusted(new X509Certificate[0], "ECDHE"))
                    .isInstanceOf(CertificateException.class);
            assertThatThrownBy(() -> subject.checkClientTrusted(new X509Certificate[] {serverCert.cert()}, "ECDHE"))
                    .isInstanceOf(CertificateException.class);
            assertThat(subject.getAcceptedIssuers()).isEmpty();
        }

        @Test
        @DisplayName("cannot be built without a certificate to pin")
        void requiresACertificate() {
            assertThatThrownBy(() -> new ClprEndpointClientImpl.PinnedCertificateTrustManager(Bytes.EMPTY))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1", "10.0.0.1", "169.254.169.254", "::1", "fd00::1"})
    void stringConstructorRequiresPublicNumericAddress(final String host) {
        assertThatThrownBy(() -> new ClprEndpointClientImpl(host, 50211, Bytes.EMPTY))
                .isInstanceOf(ClientException.class);
    }

    @Test
    void resolvedTransportRejectsUnresolvedAddress() {
        final var unresolved = InetSocketAddress.createUnresolved("peer.example", 50211);

        assertThatThrownBy(() -> new ClprEndpointClientImpl(unresolved, Bytes.EMPTY))
                .isInstanceOf(ClientException.class);
    }

    @Test
    void resolvedTransportRejectsZeroPort() {
        final var address = localAddress(50211);
        final var zeroPort = new InetSocketAddress(address.getAddress(), 0);

        assertThatThrownBy(() -> new ClprEndpointClientImpl(zeroPort, Bytes.EMPTY))
                .isInstanceOf(ClientException.class);
    }

    /**
     * Constructs a ClprStreamingSyncPayload object using the provided message ID and bundle payload.
     * If the message ID is null, the bundle request will also be null.
     * If the bundle payload is null, the bundle response will also be null.
     */
    private static ClprStreamingSyncPayload buildStreamingSyncPayload(
            @Nullable final Integer receivedMessageId, @Nullable final Bytes bundlePayload) {
        final var bundleRequest = receivedMessageId == null
                ? null
                : ClprBundleRequest.newBuilder()
                        .currentReceivedMessageId(receivedMessageId)
                        .build();
        final var bundleResponse = bundlePayload == null
                ? null
                : ClprBundleResponse.newBuilder().bundlePayload(bundlePayload).build();
        return ClprStreamingSyncPayload.newBuilder()
                .channelId(CHANNEL_ID)
                .bundleRequest(bundleRequest)
                .bundleResponse(bundleResponse)
                .build();
    }

    /**
     * Starts a Netty gRPC server exposing only the bidi-streaming sync RPC. Replies to the client's messages with the provided {@code responseMessages}
     * in the sequence they are provided, recording every message the client sent into {@code received}.
     * Once the last response has been sent the server closes its side with OK; any further client message
     * is recorded but not answered.
     */
    private int startStreamingServer(
            final ClprStreamingSyncPayload[] responseMessages, final List<ClprStreamingSyncPayload> received)
            throws Exception {
        return startStreamingServer(exchangeMessages(responseMessages, received));
    }

    /**
     * Starts a Netty gRPC server exposing only the bidi-streaming sync RPC, backed by the given handler. Like the HAPI
     * TLS listener, the server terminates TLS with its own certificate and does not authenticate clients.
     */
    private int startStreamingServer(final ServerCalls.BidiStreamingMethod<byte[], byte[]> handler) throws Exception {
        final var sslContext = GrpcSslContexts.configure(
                        SslContextBuilder.forServer(serverCert.privateKey(), serverCert.cert()))
                .protocols("TLSv1.2", "TLSv1.3")
                .build();

        final var service = ServerServiceDefinition.builder(ClprEndpointServiceDefinition.SERVICE_NAME)
                .addMethod(
                        streamingMethod(ClprEndpointServiceDefinition.SYNC_FULL_METHOD_NAME),
                        ServerCalls.asyncBidiStreamingCall(handler))
                .build();

        server = NettyServerBuilder.forPort(0)
                .sslContext(sslContext)
                .addService(service)
                .build()
                .start();
        return server.getPort();
    }

    private static MethodDescriptor<byte[], byte[]> streamingMethod(final String fullMethodName) {
        return MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                .setFullMethodName(fullMethodName)
                .setRequestMarshaller(BYTE_MARSHALLER)
                .setResponseMarshaller(BYTE_MARSHALLER)
                .build();
    }

    /**
     * Records every client message into {@code received} and answers each one with the next of
     * {@code responseMessages}, closing the stream with OK after the last. Messages arriving after that are still
     * recorded but go unanswered — which is exactly the truncated-exchange shape an old unary-only peer produces.
     * gRPC serializes {@code onNext} per call, so the index needs no synchronization.
     */
    private static ServerCalls.BidiStreamingMethod<byte[], byte[]> exchangeMessages(
            final ClprStreamingSyncPayload[] responseMessages, final List<ClprStreamingSyncPayload> received) {
        return responseObserver -> new StreamObserver<>() {
            private int nextMessageIdx = 0;

            @Override
            public void onNext(final byte[] value) {
                try {
                    received.add(ClprStreamingSyncPayload.PROTOBUF.parse(Bytes.wrap(value)));
                } catch (final Exception e) {
                    throw new AssertionError("Client sent an unparseable ClprStreamingSyncPayload", e);
                }
                if (nextMessageIdx >= responseMessages.length) {
                    return;
                }
                final var nextMessageAsBytes = ClprStreamingSyncPayload.PROTOBUF
                        .toBytes(responseMessages[nextMessageIdx])
                        .toByteArray();
                responseObserver.onNext(nextMessageAsBytes);

                if (++nextMessageIdx == responseMessages.length) {
                    responseObserver.onCompleted();
                }
            }

            @Override
            public void onError(final Throwable t) {
                // no-op: test server does not need to react to client-side errors
            }

            @Override
            public void onCompleted() {
                // client half-closed; the last onNext already sent the terminal message and closed this side.
            }
        };
    }

    private static ClprEndpointClientImpl newTlsClient(final int port) {
        return new ClprEndpointClientImpl(localAddress(port), serverCertificate);
    }

    private static InetSocketAddress localAddress(final int port) {
        return ClprEndpointAddressPolicy.addressFor("127.0.0.1", port, Set.of("127.0.0.1/32"));
    }
}
