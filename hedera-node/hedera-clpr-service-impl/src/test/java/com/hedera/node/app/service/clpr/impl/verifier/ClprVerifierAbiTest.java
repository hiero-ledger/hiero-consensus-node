// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static org.assertj.core.api.Assertions.assertThat;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.math.BigInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Unit tests for the shared metadata tuple helpers on {@link ClprVerifierAbi}. */
class ClprVerifierAbiTest {

    @Test
    @DisplayName("absentMetadataTuple is the zero sentinel with full 32-byte hashes, recognised as absent")
    void absentMetadataTupleIsRecognisedAsAbsent() {
        final Tuple absent = ClprVerifierAbi.absentMetadataTuple();
        assertThat((BigInteger) absent.get(0)).isEqualTo(BigInteger.ZERO);
        // Full 32-byte zero arrays (not empty) so the sentinel encodes against the bytes32 members.
        assertThat((byte[]) absent.get(1)).hasSize(32);
        assertThat((byte[]) absent.get(3)).hasSize(32);
        // Round-trips through the return tuple's encoder.
        assertThat(ClprVerifierAbi.VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                        absent,
                        new byte[0][],
                        new byte[0],
                        new byte[0],
                        ClprVerifierAbi.manifestStructTuple(
                                com.hedera.hapi.node.state.clpr.ClprEndpointManifest.DEFAULT))))
                .isNotNull();
        assertThat(ClprVerifierAbi.isMetadataAbsent(absent)).isTrue();
    }

    @Test
    @DisplayName("isMetadataAbsent keys only on nextMessageId — any non-zero value is a real bundle")
    void isMetadataAbsentKeysOnNextMessageId() {
        final Tuple present = Tuple.of(BigInteger.ONE, new byte[32], BigInteger.ZERO, new byte[32], 0, BigInteger.ZERO);
        assertThat(ClprVerifierAbi.isMetadataAbsent(present)).isFalse();
        // The other members being zero does NOT make it absent — only nextMessageId is the discriminator.
        final Tuple genesisReal =
                Tuple.of(BigInteger.valueOf(5L), new byte[32], BigInteger.ZERO, new byte[32], 0, BigInteger.ZERO);
        assertThat(ClprVerifierAbi.isMetadataAbsent(genesisReal)).isFalse();
    }

    @Test
    @DisplayName("metadataTuple encodes all six members, including endpoint_manifest_version")
    void metadataTupleEncodesAllSixMembers() {
        final var meta = ClprQueueMetadata.newBuilder()
                .nextMessageId(3L)
                .sentRunningHash(Bytes.wrap(new byte[32]))
                .receivedMessageId(2L)
                .receivedRunningHash(Bytes.wrap(new byte[32]))
                .status(ClprChannelStatus.ACTIVE)
                .endpointManifestVersion(4L)
                .build();

        final Tuple tuple = ClprVerifierAbi.metadataTuple(meta);

        assertThat(tuple).isNotNull();
        assertThat(tuple.size()).isEqualTo(6);
        assertThat((BigInteger) tuple.get(0)).isEqualTo(BigInteger.valueOf(3L));
        assertThat((BigInteger) tuple.get(2)).isEqualTo(BigInteger.valueOf(2L));
        assertThat((Integer) tuple.get(4)).isEqualTo(ClprChannelStatus.ACTIVE.protoOrdinal());
        assertThat((BigInteger) tuple.get(5)).isEqualTo(BigInteger.valueOf(4L));
    }

    @Test
    @DisplayName("metadataTuple rejects metadata the ABI encoder cannot represent")
    void metadataTupleRejectsUnencodableMetadata() {
        final var valid = ClprQueueMetadata.newBuilder()
                .nextMessageId(3L)
                .sentRunningHash(Bytes.wrap(new byte[32]))
                .receivedRunningHash(Bytes.wrap(new byte[32]))
                .status(ClprChannelStatus.ACTIVE)
                .build();

        // A proto uint64 >= 2^63 parses to a negative long.
        assertThat(ClprVerifierAbi.metadataTuple(
                        valid.copyBuilder().endpointManifestVersion(-1L).build()))
                .isNull();
        assertThat(ClprVerifierAbi.metadataTuple(
                        valid.copyBuilder().nextMessageId(-1L).build()))
                .isNull();
        // Running hashes must be exactly 32 bytes (bytes32).
        assertThat(ClprVerifierAbi.metadataTuple(
                        valid.copyBuilder().sentRunningHash(Bytes.EMPTY).build()))
                .isNull();
    }

    @Test
    @DisplayName("encodeVerifyConfigReturn binds the channel and round-trips every config field")
    void encodeVerifyConfigReturnRoundTrips() {
        final byte[] channelId = new byte[32];
        channelId[0] = 1;
        final byte[] serviceAddress = new byte[20];
        serviceAddress[0] = 2;
        final var config = ClprLedgerConfiguration.newBuilder()
                .chainId("peer")
                .serviceAddress(Bytes.wrap(serviceAddress))
                .timestamp(Timestamp.newBuilder().seconds(3L).nanos(4))
                .throttles(ClprThrottles.newBuilder().maxMessagesPerBundle(5).maxSyncBytes(6L))
                .initialTrustAnchor(Bytes.wrap(new byte[] {7}))
                .initialTrustAnchorId(Bytes.wrap(new byte[] {8}))
                .build();

        final var encoded = ClprVerifierAbi.encodeVerifyConfigReturn(channelId, config, ClprEndpointManifest.DEFAULT);

        assertThat(encoded).isNotNull();
        final Tuple out = ClprVerifierAbi.VERIFY_CONFIG_RETURN.decode(encoded.array());
        final byte[] channelContext = out.get(0);
        assertThat(channelContext)
                .startsWith(channelId)
                .endsWith(serviceAddress)
                .hasSize(52);
        assertThat((String) out.get(1)).isEqualTo("peer");
        assertThat((BigInteger) out.get(3)).isEqualTo(BigInteger.valueOf(3_000_000_004L));
        final Tuple throttles = out.get(4);
        assertThat((Long) throttles.get(0)).isEqualTo(5L);
        assertThat((BigInteger) throttles.get(4)).isEqualTo(BigInteger.valueOf(6L));
        assertThat((byte[]) out.get(5)).containsExactly(7);
        assertThat((byte[]) out.get(6)).containsExactly(8);
    }

    @Test
    @DisplayName("an absent timestamp encodes as zero")
    void absentTimestampIsZero() {
        assertThat(ClprVerifierAbi.timestampNanos(null)).isEqualTo(BigInteger.ZERO);
    }

    @Test
    @DisplayName("timestamps that cannot be read back as a long of nanoseconds are rejected")
    void unencodableTimestampsAreRejected() {
        assertThat(ClprVerifierAbi.timestampNanos(
                        Timestamp.newBuilder().seconds(-1L).build()))
                .isNull();
        assertThat(ClprVerifierAbi.timestampNanos(
                        Timestamp.newBuilder().nanos(-1).build()))
                .isNull();
        assertThat(ClprVerifierAbi.timestampNanos(
                        Timestamp.newBuilder().nanos(1_000_000_000).build()))
                .isNull();
        assertThat(ClprVerifierAbi.timestampNanos(Timestamp.newBuilder()
                        .seconds(Long.MAX_VALUE / 1_000_000_000L + 1)
                        .build()))
                .isNull();
        assertThat(ClprVerifierAbi.timestampNanos(Timestamp.newBuilder()
                        .seconds(Long.MAX_VALUE / 1_000_000_000L)
                        .nanos((int) (Long.MAX_VALUE % 1_000_000_000L) + 1)
                        .build()))
                .isNull();
        assertThat(ClprVerifierAbi.timestampNanos(Timestamp.newBuilder()
                        .seconds(Long.MAX_VALUE / 1_000_000_000L)
                        .nanos((int) (Long.MAX_VALUE % 1_000_000_000L))
                        .build()))
                .isEqualTo(BigInteger.valueOf(Long.MAX_VALUE));
    }

    @Test
    @DisplayName("encodeVerifyConfigReturn rejects a config whose timestamp cannot be encoded")
    void encodeVerifyConfigReturnRejectsUnencodableTimestamp() {
        final var config = ClprLedgerConfiguration.newBuilder()
                .serviceAddress(Bytes.wrap(new byte[20]))
                .timestamp(Timestamp.newBuilder().seconds(-1L))
                .build();

        assertThat(ClprVerifierAbi.encodeVerifyConfigReturn(new byte[32], config, ClprEndpointManifest.DEFAULT))
                .isNull();
    }

    @Test
    @DisplayName("encodeVerifyConfigReturn rejects a channel id that is not 32 bytes")
    void encodeVerifyConfigReturnRejectsWrongLengthChannelId() {
        final var config = ClprLedgerConfiguration.newBuilder()
                .serviceAddress(Bytes.wrap(new byte[20]))
                .build();

        assertThat(ClprVerifierAbi.encodeVerifyConfigReturn(new byte[31], config, ClprEndpointManifest.DEFAULT))
                .isNull();
        assertThat(ClprVerifierAbi.encodeVerifyConfigReturn(new byte[33], config, ClprEndpointManifest.DEFAULT))
                .isNull();
    }

    @Test
    @DisplayName("manifestStructTuple encodes the version and ports as unsigned")
    void manifestStructTupleIsUnsigned() {
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(-1L)
                .serviceAddress(Bytes.wrap(new byte[20]))
                .endpoints(ClprEndpoint.newBuilder()
                        .serviceEndpoint(
                                ClprServiceEndpoint.newBuilder().ipAddress("h").port(-1))
                        .build())
                .build();

        final Tuple tuple = ClprVerifierAbi.manifestStructTuple(manifest);

        assertThat((BigInteger) tuple.get(0))
                .isEqualTo(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE));
        final Tuple[] endpoints = tuple.get(2);
        assertThat((Long) endpoints[0].get(1)).isEqualTo(0xFFFF_FFFFL);
        assertThat(ClprVerifierAbi.VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                        ClprVerifierAbi.absentMetadataTuple(), new byte[0][], new byte[0], new byte[0], tuple)))
                .isNotNull();
    }
}
