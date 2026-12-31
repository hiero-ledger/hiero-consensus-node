// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr.ethereum;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.EthereumSyncCommitteeProofVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.NativeBlsSignatureVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.VerifiedBundle;
import com.hederahashgraph.api.proto.java.ClprBundleContent;
import com.hederahashgraph.api.proto.java.ClprMessage;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Checks the bundles of {@link PeerMessageQueue} against the production Ethereum verifier, real BLS included. */
class PeerMessageQueueTest {

    private static final byte[] CHANNEL_ID =
            HexFormat.of().parseHex("3c5b7a99b8d7f61534537291b0cfee0d2c4b6a89a8c7e60524436281a0bfdefd");

    private static final List<ClprMessagePayload> MESSAGES =
            List.of(message("first"), message("second"), message("third"));

    private final PeerMessageQueue queue = new PeerMessageQueue(CHANNEL_ID, MESSAGES);

    @ParameterizedTest(name = "messages {0} to {1}")
    @CsvSource({"1, 2", "2, 2", "1, 3", "3, 3"})
    @DisplayName("given a message range, then the verifier accepts its bundle, which ends at the range's last message")
    void givenMessageRange_thenVerifierAcceptsBundleEndingAtItsLastMessage(
            final int firstMessageId, final int lastMessageId) throws InvalidProtocolBufferException {
        final VerifiedBundle verified = verify(queue.bundleForMessageRange(firstMessageId, lastMessageId));

        assertThat(ClprBundleContent.parseFrom(verified.bundleContentBytes()).getMessagesList())
                .isEqualTo(MESSAGES.subList(firstMessageId - 1, lastMessageId));
        assertThat(verified.queueMetadata().lastBundleMessageId()).isEqualTo(lastMessageId);
        assertThat(verified.queueMetadata().lastMessageRunningHash()).isEqualTo(queue.runningHashAfter(lastMessageId));
        assertThat(verified.queueMetadata().nextMessageId()).isEqualTo(MESSAGES.size() + 1L);
        assertThat(verified.queueMetadata().sentRunningHash()).isEqualTo(queue.runningHashAfter(MESSAGES.size()));
        assertThat(verified.queueMetadata().ackedMessageId()).isZero();
    }

    @Test
    @DisplayName("given an acked message id, then the verifier decodes it from the bundle's proof")
    void givenAckedMessageId_thenVerifierDecodesItFromTheProof() {
        final VerifiedBundle verified = verify(queue.bundleForMessageRange(3, 3, 2));

        assertThat(verified.queueMetadata().ackedMessageId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("given only the first message id, then the bundle runs to the end of the queue")
    void givenOnlyFirstMessageId_thenBundleRunsToTheEndOfTheQueue() {
        assertThat(queue.bundleForMessageRange(2)).isEqualTo(queue.bundleForMessageRange(2, MESSAGES.size()));
    }

    @ParameterizedTest(name = "messages {0} to {1}")
    @CsvSource({"0, 1", "2, 1", "1, 4"})
    @DisplayName("given a range outside the queued messages, then bundleForMessageRange throws")
    void givenRangeOutsideQueuedMessages_thenThrowsIllegalArgumentException(
            final int firstMessageId, final int lastMessageId) {
        assertThatThrownBy(() -> queue.bundleForMessageRange(firstMessageId, lastMessageId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("message range [" + firstMessageId + ", " + lastMessageId
                        + "] is not within the queued messages [1, " + MESSAGES.size() + "]");
    }

    private static VerifiedBundle verify(final byte[] bundle) {
        final var verifier = new EthereumSyncCommitteeProofVerifier(NativeBlsSignatureVerifier.INSTANCE);
        final byte[] anchor = verifier.verifyConfigPayload(SyncCommitteeProofs.configPayload(), new byte[0])
                .ledgerConfiguration()
                .initialTrustAnchor()
                .toByteArray();
        return verifier.verifyBundle(bundle, anchor, channelContext());
    }

    /** {@code channelId(32) || serviceAddress(20)}, as the CLPR service stores it on the Channel record. */
    private static byte[] channelContext() {
        final byte[] context = new byte[CHANNEL_ID.length + SyncCommitteeProofs.SERVICE_ADDRESS.length];
        System.arraycopy(CHANNEL_ID, 0, context, 0, CHANNEL_ID.length);
        System.arraycopy(
                SyncCommitteeProofs.SERVICE_ADDRESS,
                0,
                context,
                CHANNEL_ID.length,
                SyncCommitteeProofs.SERVICE_ADDRESS.length);
        return context;
    }

    private static ClprMessagePayload message(final String data) {
        return ClprMessagePayload.newBuilder()
                .setMessage(ClprMessage.newBuilder()
                        .setConnectorId(ByteString.copyFrom(new byte[32]))
                        .setTargetApplication(ByteString.copyFrom(new byte[20]))
                        .setSender(ByteString.copyFrom(new byte[20]))
                        .setMessageData(ByteString.copyFromUtf8(data)))
                .build();
    }
}
