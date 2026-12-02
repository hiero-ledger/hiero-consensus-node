// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static java.util.Objects.requireNonNull;

import com.google.common.base.CharMatcher;
import com.google.common.net.InetAddresses;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.node.app.service.clpr.impl.roster.ClprEndpointBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;

/** Bounds peer-controlled manifest state before it is stored or seeded into the endpoint cache. */
public final class ClprPeerManifestPolicy {
    /** Maximum serialized bytes retained per channel, including certificates and manifest framing. */
    public static final int MAX_STORED_MANIFEST_BYTES = 16_384;
    /** Maximum characters in a peer chain id. */
    public static final int MAX_CHAIN_ID_LENGTH = 128;

    /** Characters allowed in peer hosts and chain ids: basic Latin letters, digits and punctuation. */
    private static final CharMatcher VALID_CHARACTERS = CharMatcher.inRange('!', '~');

    private ClprPeerManifestPolicy() {}

    /**
     * Drops endpoints whose host fails {@link #hasValidHost}, then keeps the prefix of the rest, in manifest order, that
     * fits both the local endpoint-count policy and the storage-byte ceiling. A zero count limit removes only the count
     * restriction; the byte ceiling always applies.
     *
     * <p>A malformed host never rejects the manifest. Rejecting it would also reject the bundle that carries it,
     * including its messages, and whether a manifest is applied depends on the channel's version, which a node can
     * only read stale before consensus.
     *
     * @param manifest the authenticated peer manifest
     * @param maxPeerEndpoints the local count limit, or zero for no count restriction
     * @return the bounded manifest, retaining its authenticated version and service address
     * @throws IllegalArgumentException if the manifest framing alone exceeds the storage ceiling
     */
    @NonNull
    public static ClprEndpointManifest boundedManifest(
            @NonNull final ClprEndpointManifest manifest, final int maxPeerEndpoints) {
        requireNonNull(manifest);
        final var empty = manifest.copyBuilder().endpoints(List.of()).build();
        long storedBytes = ClprEndpointManifest.PROTOBUF.measureRecord(empty);
        if (storedBytes > MAX_STORED_MANIFEST_BYTES) {
            throw new IllegalArgumentException("Peer manifest framing exceeds storage limit");
        }
        final var endpoints = wellFormedEndpoints(manifest.endpoints());
        final int countLimit = maxPeerEndpoints > 0 ? Math.min(maxPeerEndpoints, endpoints.size()) : endpoints.size();
        int retained = 0;
        while (retained < countLimit) {
            final int endpointBytes = ClprEndpoint.PROTOBUF.measureRecord(endpoints.get(retained));
            // Field 3 uses one tag byte followed by a varint length and the endpoint message.
            final long framedBytes = 1L + varintSize(endpointBytes) + endpointBytes;
            if (storedBytes + framedBytes > MAX_STORED_MANIFEST_BYTES) {
                break;
            }
            storedBytes += framedBytes;
            retained++;
        }
        return retained == manifest.endpoints().size()
                ? manifest
                : manifest.copyBuilder()
                        .endpoints(List.copyOf(endpoints.subList(0, retained)))
                        .build();
    }

    /**
     * Whether a peer endpoint host may be stored: empty, a numeric IPv4 or IPv6 address without a scope, or a DNS
     * hostname. An empty host marks an endpoint that only initiates syncs. Rejects control characters such as NUL,
     * which downstream consumers of the block stream cannot store.
     *
     * @param host the peer-supplied host
     * @return whether the host is well formed
     */
    public static boolean isValidHost(@NonNull final String host) {
        requireNonNull(host);
        if (host.isEmpty()) {
            return true;
        }
        if (!VALID_CHARACTERS.matchesAllOf(host) || host.indexOf('%') >= 0) {
            return false;
        }
        return InetAddresses.isInetAddress(host) || ClprEndpointBuilder.isDnsHostname(host);
    }

    /**
     * Whether an endpoint's host may be stored. An endpoint without a service endpoint only initiates syncs and has no
     * host to check. Local publications use the same rule, so this ledger never publishes a manifest that its peers
     * reject.
     *
     * @param endpoint the endpoint
     * @return whether the endpoint has no service endpoint or its host passes {@link #isValidHost}
     */
    public static boolean hasValidHost(@NonNull final ClprEndpoint endpoint) {
        requireNonNull(endpoint);
        final var serviceEndpoint = endpoint.serviceEndpoint();
        return serviceEndpoint == null || isValidHost(serviceEndpoint.ipAddress());
    }

    /**
     * Whether a peer chain id may be stored: non-empty, at most {@value #MAX_CHAIN_ID_LENGTH} characters, and
     * basic Latin letters, digits and punctuation only.
     *
     * @param chainId the peer-supplied chain id
     * @return whether the chain id is well formed
     */
    public static boolean isValidChainId(@NonNull final String chainId) {
        requireNonNull(chainId);
        return !chainId.isEmpty() && chainId.length() <= MAX_CHAIN_ID_LENGTH && VALID_CHARACTERS.matchesAllOf(chainId);
    }

    /**
     * Counts the endpoints that {@link #boundedManifest} drops for a malformed host.
     *
     * @param manifest the peer manifest
     * @return the number of endpoints whose host fails {@link #hasValidHost}
     */
    public static long malformedEndpointCount(@NonNull final ClprEndpointManifest manifest) {
        requireNonNull(manifest);
        return manifest.endpoints().stream()
                .filter(endpoint -> !hasValidHost(endpoint))
                .count();
    }

    /** Returns the endpoints whose host passes {@link #hasValidHost}, in manifest order. */
    private static List<ClprEndpoint> wellFormedEndpoints(@NonNull final List<ClprEndpoint> endpoints) {
        return endpoints.stream().allMatch(ClprPeerManifestPolicy::hasValidHost)
                ? endpoints
                : endpoints.stream()
                        .filter(ClprPeerManifestPolicy::hasValidHost)
                        .toList();
    }

    private static int varintSize(int value) {
        int size = 1;
        while ((value >>>= 7) != 0) {
            size++;
        }
        return size;
    }
}
