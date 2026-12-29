// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition.MAX_SYNC_BYTES;
import static java.util.Objects.requireNonNull;

import com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.netty.handler.ssl.SslContext;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.X509ExtendedTrustManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * gRPC-backed {@link ClprEndpointClient}. Uses Netty for HTTP/2 transport and grpc-java
 * {@link ClientCalls} for the bidirectional-streaming {@code sync}.
 *
 * <p>Each instance targets a single peer endpoint address and owns the {@link ManagedChannel} it
 * builds for the lifetime of the instance.
 */
class ClprEndpointClientImpl implements ClprEndpointClient {
    private static final Logger logger = LogManager.getLogger(ClprEndpointClientImpl.class);

    /** How long to wait for in-flight calls to drain when shutting the channel down. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    /** The gRPC service name. */
    private static final String SERVICE_NAME = ClprEndpointServiceDefinition.SERVICE_NAME;

    /** A simple byte-array marshaller for protobuf-encoded messages. */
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
                throw new RuntimeException("Failed to read gRPC response", e);
            }
        }
    };

    /** The grpc-java method descriptor for the bidirectional-streaming {@code sync} RPC. */
    private static final MethodDescriptor<byte[], byte[]> SYNC_METHOD_DESCRIPTOR =
            MethodDescriptor.<byte[], byte[]>newBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName(ClprEndpointServiceDefinition.SYNC_FULL_METHOD_NAME)
                    .setRequestMarshaller(BYTE_MARSHALLER)
                    .setResponseMarshaller(BYTE_MARSHALLER)
                    .build();

    private final Channel channel;

    /**
     * Represents an exception specific to client operations within the CLPR endpoint client module.
     * <p>
     * This exception is typically used to encapsulate errors that occur during client-side operations,
     * such as communication issues, improper payload formatting, or other unexpected conditions
     * encountered while interacting with the peer endpoint.
     */
    public static class ClientException extends RuntimeException {
        public ClientException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Constructor for a non-TLS (plain-text) client.
     *
     * @param host the peer's IP address
     * @param port the peer's gRPC port
     */
    ClprEndpointClientImpl(@NonNull final String host, final int port) {
        this(host, port, Bytes.EMPTY);
    }

    /**
     * Creates a client targeting the given peer address.
     *
     * <p>When {@code tlsCertificate} is non-empty, the channel is encrypted with TLS against the peer's TLS port, and
     * the handshake succeeds only if the peer presents exactly that certificate, the one its proven endpoint manifest
     * lists. When it is empty, the channel is plaintext — expected during local development and in test networks
     * without a TLS certificate.
     *
     * @param host the peer's IP address
     * @param port the peer's gRPC port (the TLS port when {@code tlsCertificate} is non-empty, the plaintext port
     *     otherwise)
     * @param tlsCertificate the DER encoding of the certificate the peer must present, or empty for plaintext
     */
    ClprEndpointClientImpl(@NonNull final String host, final int port, @NonNull final Bytes tlsCertificate) {
        this(ClprEndpointAddressPolicy.addressFor(host, port, Set.of()), tlsCertificate);
    }

    /** Creates a client for a destination already checked against the node's endpoint policy. */
    ClprEndpointClientImpl(@NonNull final InetSocketAddress address, @NonNull final Bytes tlsCertificate) {
        this.channel = newChannel(address, tlsCertificate);
    }

    /**
     * Builds the {@link ManagedChannel} backing this client, using the same TLS/plaintext rules as the
     * constructors.
     *
     * @param address the peer's resolved IP address and gRPC port
     * @param tlsCertificate the DER encoding of the certificate the peer must present, or empty for plaintext
     * @return a new managed channel owned by this client instance
     */
    @NonNull
    static ManagedChannel newChannel(@NonNull final InetSocketAddress address, @NonNull final Bytes tlsCertificate) {
        requireNonNull(address);
        requireNonNull(tlsCertificate);
        if (address.isUnresolved() || address.getPort() == 0) {
            throw new ClientException("CLPR peer endpoint must have a resolved address and nonzero port", null);
        }
        final var builder = NettyChannelBuilder.forAddress(address).maxInboundMessageSize(MAX_SYNC_BYTES);
        if (tlsCertificate.length() == 0) {
            return builder.usePlaintext().build();
        }
        try {
            return builder.sslContext(buildClientSslContext(tlsCertificate)).build();
        } catch (final SSLException e) {
            throw new ClientException(
                    "Failed to build TLS channel for CLPR peer " + address + ": " + e.getMessage(), e);
        }
    }

    /**
     * Builds the client-side {@link SslContext} for the TLS sync channel. It accepts only a server whose certificate
     * is {@code pinnedCertificate}, byte for byte, and skips hostname verification: peers are dialed by IP address
     * and their TLS certificates are operator-provisioned, so no certificate authority vouches for them, but the
     * proven endpoint manifest names the exact certificate each endpoint serves. The handshake proves that the server
     * holds that certificate's private key.
     *
     * @param pinnedCertificate the DER encoding of the only certificate to accept
     */
    @NonNull
    static SslContext buildClientSslContext(@NonNull final Bytes pinnedCertificate) throws SSLException {
        return GrpcSslContexts.forClient()
                .trustManager(new PinnedCertificateTrustManager(pinnedCertificate))
                .endpointIdentificationAlgorithm(null)
                .build();
    }

    /**
     * Trusts a server only if the first certificate of its chain is the pinned one. Extends
     * {@link X509ExtendedTrustManager}, so the JDK applies no checks of its own around it, such as hostname
     * verification. Never trusts a client.
     */
    static final class PinnedCertificateTrustManager extends X509ExtendedTrustManager {
        private static final X509Certificate[] NO_ISSUERS = new X509Certificate[0];

        private final Bytes pinnedCertificate;

        PinnedCertificateTrustManager(@NonNull final Bytes pinnedCertificate) {
            this.pinnedCertificate = requireNonNull(pinnedCertificate);
            if (pinnedCertificate.length() == 0) {
                throw new IllegalArgumentException("A pinned certificate must not be empty");
            }
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("CLPR peer presented no certificate");
            }
            if (!pinnedCertificate.equals(Bytes.wrap(chain[0].getEncoded()))) {
                throw new CertificateException(
                        "CLPR peer presented a certificate other than the one its endpoint manifest lists");
            }
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final Socket socket)
                throws CertificateException {
            checkServerTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine)
                throws CertificateException {
            checkServerTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            throw new CertificateException("A CLPR sync client trusts no client certificate");
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final Socket socket)
                throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine)
                throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return NO_ISSUERS;
        }
    }

    @Override
    @NonNull
    public ClprStreamingSyncCall sync(@NonNull final Deadline deadline) {
        final var callOptions = CallOptions.DEFAULT.withDeadline(requireNonNull(deadline));
        final var call = ClientCalls.blockingBidiStreamingCall(channel, SYNC_METHOD_DESCRIPTOR, callOptions);
        logger.debug("Streaming sync initiated with peer {}", channel.authority());
        return new ClprStreamingSyncCall(call, channel.authority());
    }

    /**
     * Starts a graceful shutdown without waiting: calls already running finish within their own deadline,
     * and no new call starts. The cache uses this when a newer client replaces this one, so another thread's
     * sync on this channel is not cut short and the cache lock is not held while the channel drains.
     */
    void retireChannel() {
        if (channel != null) {
            ((ManagedChannel) channel).shutdown();
        }
    }

    /**
     * Shuts down the channel this client owns. Package-private and absent from the
     * {@link ClprEndpointClient} interface: only {@link ClprEndpointClientCache} — the sole holder of a
     * reference typed to this concrete class — may tear a client down, on a destination-policy change or node stop.
     */
    void shutdownChannel() {
        if (channel == null) {
            return;
        }
        final var managedChannel = (ManagedChannel) channel;
        try {
            managedChannel.shutdown();
            if (!managedChannel.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                managedChannel.shutdownNow();
            }
        } catch (final InterruptedException e) {
            managedChannel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
