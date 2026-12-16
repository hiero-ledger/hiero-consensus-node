// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator.ValidatedBundle;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which validated bundles {@link ClprBundlePrevalidator.Prevalidation#advancesChannel()} counts as moving a channel. */
class ClprBundlePrevalidationTest {
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);
    private static final Timestamp NEWER_CONFIG =
            Timestamp.newBuilder().seconds(200).build();

    private static final ClprChannel AT_FIVE = ClprChannel.newBuilder()
            .channelId(Bytes.wrap(new byte[32]))
            .receivedMessageId(5)
            .ackedMessageId(2)
            .trustAnchorId(Bytes.fromHex("aa"))
            .build();

    @Test
    void newMessagesAdvance() {
        assertThat(withMetadata(List.of(dataPayload()), 2, false).advancesChannel())
                .isTrue();
    }

    @Test
    void anAcknowledgementPastTheAckedIdAdvances() {
        assertThat(withMetadata(List.of(), 3, false).advancesChannel()).isTrue();
    }

    @Test
    void anAcknowledgementThatWaitsForAReplyDoesNotAdvance() {
        final var pureAck = withMetadata(List.of(), 3, false);

        assertThat(new ClprBundlePrevalidator.Prevalidation(AT_FIVE, pureAck.aligned(), true).advancesChannel())
                .isFalse();
    }

    @Test
    void anAcknowledgementThatWaitsForAReplyLeavesTheChannelsAcknowledgement() {
        final var acknowledging = withMetadata(List.of(dataPayload()), 3, false);

        assertThat(acknowledging.acknowledgedThrough()).isEqualTo(3);
        assertThat(new ClprBundlePrevalidator.Prevalidation(AT_FIVE, acknowledging.aligned(), true)
                        .acknowledgedThrough())
                .isEqualTo(AT_FIVE.ackedMessageId());
        assertThat(withoutMetadata(ClprBundleContent.DEFAULT, true).acknowledgedThrough())
                .isEqualTo(AT_FIVE.ackedMessageId());
    }

    @Test
    void messagesTheChannelHasAllReceivedAdvanceAPausedChannelButNotAnActiveOne() {
        // Consensus accepts such a bundle, and resumes a paused channel with every bundle it accepts.
        assertThat(allReceived(AT_FIVE.copyBuilder()
                                .status(ClprChannelStatus.PAUSED)
                                .build())
                        .advancesChannel())
                .isTrue();
        assertThat(allReceived(AT_FIVE.copyBuilder()
                                .status(ClprChannelStatus.ACTIVE)
                                .build())
                        .advancesChannel())
                .isFalse();
    }

    @Test
    void messagesTheChannelHasAllReceivedAdvanceAnActiveChannelWhileAConfigurationUpdateIsPending() {
        // Consensus accepts such a bundle, and sends this ledger's newer configuration to the peer when it does.
        final var active =
                AT_FIVE.copyBuilder().status(ClprChannelStatus.ACTIVE).build();
        final var copy = allReceived(active);

        assertThat(withPendingConfig(copy).advancesChannel()).isTrue();
        assertThat(copy.advancesChannel()).isFalse();
    }

    @Test
    void aPendingConfigurationUpdateDoesNotAdvanceABundleConsensusRejectsAsNoProgress() {
        // Without messages, a bundle whose acknowledgement waits for a reply is rejected, so nothing is sent.
        final var pureAck = withMetadata(List.of(), 3, false);
        final var waiting = new ClprBundlePrevalidator.Prevalidation(AT_FIVE, pureAck.aligned(), true, NEWER_CONFIG);

        assertThat(waiting.advancesChannel()).isFalse();
        assertThat(withPendingConfig(withMetadata(List.of(), 2, false)).advancesChannel())
                .isFalse();
    }

    @Test
    void aPendingConfigurationUpdateDoesNotAdvanceABundleWithoutMetadata() {
        // Consensus applies such a bundle's trust anchor or manifest, and stops before sending a configuration.
        final var content = ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.fromHex("01"))
                .newTrustAnchorId(Bytes.fromHex("aa"))
                .build();

        assertThat(withPendingConfig(withoutMetadata(content, false)).advancesChannel())
                .isFalse();
    }

    @Test
    void stateProgressAdvances() {
        assertThat(withMetadata(List.of(), 2, true).advancesChannel()).isTrue();
    }

    @Test
    void aCopyOfTheLastAppliedBundleDoesNotAdvance() {
        assertThat(withMetadata(List.of(), 2, false).advancesChannel()).isFalse();
        assertThat(withMetadata(List.of(), 1, false).advancesChannel()).isFalse();
    }

    @Test
    void aNewTrustAnchorWithoutMetadataAdvances() {
        final var content = ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.fromHex("01"))
                .newTrustAnchorId(Bytes.fromHex("bb"))
                .build();
        assertThat(withoutMetadata(content, false).advancesChannel()).isTrue();
    }

    @Test
    void theInstalledTrustAnchorWithoutMetadataDoesNotAdvance() {
        final var content = ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.fromHex("01"))
                .newTrustAnchorId(Bytes.fromHex("aa"))
                .build();
        assertThat(withoutMetadata(content, false).advancesChannel()).isFalse();
    }

    @Test
    void aNewerManifestWithoutMetadataAdvances() {
        assertThat(withoutMetadata(ClprBundleContent.DEFAULT, true).advancesChannel())
                .isTrue();
    }

    @Test
    void aBundleAheadOfTheChannelDoesNotAdvanceIt() {
        assertThat(new ClprBundlePrevalidator.Prevalidation(AT_FIVE, null).advancesChannel())
                .isFalse();
    }

    private static ClprBundlePrevalidator.Prevalidation withMetadata(
            final List<ClprMessagePayload> newMessages, final long receivedMessageId, final boolean stateProgress) {
        final var content = ClprBundleContent.newBuilder()
                .messages(newMessages)
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(AT_FIVE.receivedMessageId() + newMessages.size() + 1)
                        .receivedMessageId(receivedMessageId))
                .build();
        return new ClprBundlePrevalidator.Prevalidation(
                AT_FIVE, new ValidatedBundle(content, newMessages, ZERO_HASH, stateProgress, false));
    }

    /** A bundle whose one message {@code channel} has received, and whose acknowledgement it has applied. */
    private static ClprBundlePrevalidator.Prevalidation allReceived(final ClprChannel channel) {
        final var content = ClprBundleContent.newBuilder()
                .messages(List.of(dataPayload()))
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(channel.receivedMessageId() + 1)
                        .receivedMessageId(channel.ackedMessageId()))
                .build();
        return new ClprBundlePrevalidator.Prevalidation(
                channel, new ValidatedBundle(content, List.of(), ZERO_HASH, false, false));
    }

    private static ClprBundlePrevalidator.Prevalidation withPendingConfig(
            final ClprBundlePrevalidator.Prevalidation result) {
        return new ClprBundlePrevalidator.Prevalidation(
                result.channel(), result.aligned(), result.ackWaitsForReply(), NEWER_CONFIG);
    }

    private static ClprBundlePrevalidator.Prevalidation withoutMetadata(
            final ClprBundleContent content, final boolean newerManifest) {
        return new ClprBundlePrevalidator.Prevalidation(
                AT_FIVE, new ValidatedBundle(content, List.of(), ZERO_HASH, true, newerManifest));
    }

    private static ClprMessagePayload dataPayload() {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder().messageData(Bytes.fromHex("01")))
                .build();
    }
}
