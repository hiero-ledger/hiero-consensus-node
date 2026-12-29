// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INTERNAL_STATE_CORRUPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_PAYLOAD_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_RUNNING_HASH_MISMATCH;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprConfigUpdate;
import com.hedera.hapi.node.state.clpr.ClprControlMessage;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.ReadableMessageQueueStore;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator.ReplyValidation;
import com.hedera.node.app.service.clpr.impl.ClprHashUtils;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class ClprBundleValidatorTest {
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);
    private static final Bytes ANCHOR = Bytes.wrap(new byte[] {1});
    private static final Bytes ANCHOR_ID = Bytes.wrap(new byte[] {2});
    /** The id of a trust anchor that differs from the channel's installed one. */
    private static final Bytes NEW_ANCHOR_ID = Bytes.wrap(new byte[] {4});

    private static final Timestamp PEER_TIMESTAMP = timestamp(10, 0);
    private static final ClprThrottles THROTTLES = ClprThrottles.newBuilder()
            .maxSyncBytes(1024)
            .maxMessagesPerBundle(10)
            .maxQueueDepth(10)
            .maxMessagePayloadBytes(ClprMessagePayload.PROTOBUF.measureRecord(dataPayload(3)))
            .build();
    private static final ClprThrottles ADVERTISED = ClprThrottles.newBuilder()
            .maxQueueDepth(12000)
            .maxMessagesPerBundle(1500)
            .maxMessagePayloadBytes(90000)
            .maxSyncBytes(5000000)
            .maxGasPerMessage(1000000)
            .build();

    private static final ClprLedgerConfiguration LEDGER_CONFIG = ClprLedgerConfiguration.newBuilder()
            .protocolVersion(1)
            .throttles(THROTTLES)
            .build();
    private static final ClprChannel CHANNEL = ClprChannel.newBuilder()
            .status(ClprChannelStatus.ACTIVE)
            .nextMessageId(1)
            .receivedRunningHash(ZERO_HASH)
            .peerConfigTimestamp(PEER_TIMESTAMP)
            .endpointManifestVersion(2)
            .trustAnchorId(ANCHOR_ID)
            .build();

    /** The same channel after receiving 2 messages, which a prevalidation read may not have caught up with yet. */
    private static final ClprChannel RECEIVED_TWO =
            CHANNEL.copyBuilder().receivedMessageId(2).build();

    private final ClprBundleValidator subject = new ClprBundleValidator();

    @ParameterizedTest
    @CsvSource({"0, 0", "0, 4", "3, 4", "4, 4"})
    void acceptsWirePayloadWithinLimit(final int payloadSize, final long limit) {
        assertThatCode(() -> subject.validatePayloadSize(
                        Bytes.wrap(new byte[payloadSize]),
                        THROTTLES.copyBuilder().maxSyncBytes(limit).build()))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({"1, 0", "5, 4"})
    void rejectsWirePayloadOverLimit(final int payloadSize, final long limit) {
        assertThatThrownBy(() -> subject.validatePayloadSize(
                        Bytes.wrap(new byte[payloadSize]),
                        THROTTLES.copyBuilder().maxSyncBytes(limit).build()))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, true"})
    void acceptsMatchingTrustAnchorAndIdPresence(final boolean hasAnchor, final boolean hasId) {
        assertThatCode(() -> subject.validateTrustAnchor(anchorBundle(hasAnchor, hasId)))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, false"})
    void rejectsMismatchedTrustAnchorAndIdPresence(final boolean hasAnchor, final boolean hasId) {
        final var content = anchorBundle(hasAnchor, hasId);
        assertThatThrownBy(() -> subject.validateTrustAnchor(content))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        assertRejected(CHANNEL, content, CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void returnsValidatedNewTailAndRunningHash() throws PreCheckException {
        final var messages = List.of(dataPayload(3));
        final var content = bundle(CHANNEL, messages);

        final var validated = subject.validate(CHANNEL, content, LEDGER_CONFIG);

        assertThat(validated.content()).isSameAs(content);
        assertThat(validated.newMessages()).containsExactlyElementsOf(messages);
        assertThat(validated.receivedRunningHash())
                .isEqualTo(content.metadataOrThrow().sentRunningHash());
        assertThat(validated.hasProgressOtherThanAck()).isTrue();
        assertThat(validated.shouldUpdateManifest()).isFalse();
    }

    @Test
    void acceptsMetadataLessTrustAnchorUpdate() throws PreCheckException {
        final var validated = subject.validate(CHANNEL, anchorBundle(true, true), LEDGER_CONFIG);

        assertThat(validated.newMessages()).isEmpty();
        assertThat(validated.shouldUpdateManifest()).isFalse();
    }

    @Test
    void acceptsMetadataLessAdvancingManifest() throws PreCheckException {
        final var content =
                ClprBundleContent.newBuilder().newEndpointManifest(manifest(3)).build();

        final var validated = subject.validate(CHANNEL, content, LEDGER_CONFIG);

        assertThat(validated.newMessages()).isEmpty();
        assertThat(validated.shouldUpdateManifest()).isTrue();
    }

    @Test
    void rejectsMetadataLessBundleWithoutMeaningfulStateUpdate() {
        assertRejected(CHANNEL, ClprBundleContent.DEFAULT, CLPR_BUNDLE_VERIFICATION_FAILED);
        assertRejected(
                CHANNEL,
                ClprBundleContent.newBuilder().newEndpointManifest(manifest(2)).build(),
                CLPR_NO_PROGRESS);
        assertRejected(
                CHANNEL,
                anchorBundle(true, true).copyBuilder().messages(dataPayload(1)).build(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsNoProgressAndRestatedAnchorId() {
        final var content = bundle(CHANNEL, List.of());
        assertRejected(CHANNEL, content, CLPR_NO_PROGRESS);
        assertRejected(
                CHANNEL,
                content.copyBuilder()
                        .newTrustAnchor(ANCHOR)
                        .newTrustAnchorId(ANCHOR_ID)
                        .build(),
                CLPR_NO_PROGRESS);
    }

    @Test
    void acceptsAdvancingAnchorOrManifestAsOnlyProgress() throws PreCheckException {
        final var content = bundle(CHANNEL, List.of());
        final var anchorResult = subject.validate(
                CHANNEL,
                content.copyBuilder()
                        .newTrustAnchor(ANCHOR)
                        .newTrustAnchorId(Bytes.wrap(new byte[] {3}))
                        .build(),
                LEDGER_CONFIG);
        final var manifestResult = subject.validate(
                CHANNEL, content.copyBuilder().newEndpointManifest(manifest(3)).build(), LEDGER_CONFIG);

        assertThat(anchorResult.hasProgressOtherThanAck()).isTrue();
        assertThat(manifestResult.hasProgressOtherThanAck()).isTrue();
        assertThat(manifestResult.shouldUpdateManifest()).isTrue();
        assertRejected(
                CHANNEL, content.copyBuilder().newEndpointManifest(manifest(2)).build(), CLPR_NO_PROGRESS);
    }

    @Test
    void distinguishesClaimedAckProgressFromOtherProgress() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        final var content = withPeerAck(bundle(channel, List.of()), 1);

        final var validated = subject.validate(channel, content, LEDGER_CONFIG);

        assertThat(validated.hasProgressOtherThanAck()).isFalse();
        assertThat(validated.newMessages()).isEmpty();
    }

    @Test
    void acceptsPeerClosingAsOnlyProgress() throws PreCheckException {
        final var content = bundle(CHANNEL, List.of());
        final var closing = content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().status(ClprChannelStatus.CLOSING))
                .build();

        assertThat(subject.validate(CHANNEL, closing, LEDGER_CONFIG).hasProgressOtherThanAck())
                .isTrue();
    }

    @Test
    void rejectsMetadataLessBundleRepeatingInstalledTrustAnchor() {
        // Progress criterion 2: the anchor id must differ from the stored one
        final var repeated = ClprBundleContent.newBuilder()
                .newTrustAnchor(ANCHOR)
                .newTrustAnchorId(ANCHOR_ID)
                .build();

        assertRejected(CHANNEL, repeated, CLPR_NO_PROGRESS);
        assertPrevalidationRejected(CHANNEL, repeated, CLPR_NO_PROGRESS);
    }

    @Test
    void rejectsBundleOvertakenByLongerOneAsNoProgress() {
        // A longer bundle landed first, so the channel has received past this bundle's last message. The bundle was
        // valid against the earlier channel, so it is not misbehavior.
        final var shorter = bundle(CHANNEL, List.of(dataPayload(1)));
        final var overtaken = CHANNEL.copyBuilder().receivedMessageId(3).build();

        assertRejected(overtaken, shorter, CLPR_NO_PROGRESS);
        assertPrevalidationRejected(overtaken, shorter, CLPR_NO_PROGRESS);
    }

    @Test
    void closingChannelCountsOnlyBundlesThatCompleteTheDrain() throws PreCheckException {
        // One DATA message is still waiting for its reply, so a bundle that answers nothing does not complete the drain
        final var closing = CHANNEL.copyBuilder()
                .status(ClprChannelStatus.CLOSING)
                .nextMessageId(2)
                .queuedDataMessageCount(1)
                .build();
        final var nothingNew = withStatus(bundle(closing, List.of()), ClprChannelStatus.CLOSING);

        assertRejected(closing, nothingNew, CLPR_NO_PROGRESS);
        assertPrevalidationRejected(closing, nothingNew, CLPR_NO_PROGRESS);
        assertThat(ClprBundleValidator.completesDrain(closing, List.of())).isFalse();

        // A reply to the last DATA message completes it
        assertThat(ClprBundleValidator.completesDrain(closing, List.of(replyPayload(1))))
                .isTrue();
        // With no DATA left waiting, any bundle completes it
        final var drained = closing.copyBuilder().queuedDataMessageCount(0).build();
        assertThat(subject.validate(
                                drained,
                                withStatus(bundle(drained, List.of()), ClprChannelStatus.CLOSING),
                                LEDGER_CONFIG)
                        .hasProgressOtherThanAck())
                .isTrue();
    }

    @Test
    void acceptsMoreMessagesThanMaxMessagesPerBundle() throws PreCheckException {
        // A peer that has not yet received a lowered limit can send more messages than it allows
        final var messages = List.of(dataPayload(1), dataPayload(1), dataPayload(1));
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagesPerBundle(2))
                .build();

        // The handler, not the validator, leaves the new messages past the limit for a later bundle
        assertThat(subject.validate(CHANNEL, bundle(CHANNEL, messages), config).newMessages())
                .isEqualTo(messages);
    }

    @Test
    void enforcesDataPayloadSizeButAllowsUnlimitedZeroLimit() throws PreCheckException {
        final var content = bundle(CHANNEL, List.of(dataPayload(4)));
        assertRejected(CHANNEL, content, CLPR_PAYLOAD_TOO_LARGE);
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagePayloadBytes(0))
                .build();

        assertThat(subject.validate(CHANNEL, content, config).newMessages()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
        "targetApplication, 0",
        "targetApplication, 1",
        "sender, 0",
        "sender, 1",
        "connectorId, 0",
        "connectorId, 1"
    })
    void rejectsOversizedMessageMetadataBeforeSubmissionAndAtConsensus(final String field, final int dataBytes) {
        final var oversized = Bytes.wrap(new byte[128]);
        final var message = ClprMessage.newBuilder().messageData(Bytes.wrap(new byte[dataBytes]));
        switch (field) {
            case "targetApplication" -> message.targetApplication(oversized);
            case "sender" -> message.sender(oversized);
            case "connectorId" -> message.connectorId(oversized);
            default -> throw new IllegalArgumentException(field);
        }
        final var payload = ClprMessagePayload.newBuilder().message(message).build();
        final var content = bundle(CHANNEL, List.of(payload));

        assertRejected(CHANNEL, content, CLPR_PAYLOAD_TOO_LARGE);
        assertPrevalidationRejected(CHANNEL, content, CLPR_PAYLOAD_TOO_LARGE);
    }

    @ParameterizedTest
    @CsvSource({"0, true", "-1, false"})
    void enforcesCompleteSerializedPayloadBoundaryBeforeSubmissionAndAtConsensus(
            final int limitOffset, final boolean accepted) throws PreCheckException {
        final var payload = dataPayload(3);
        final var serializedSize =
                Math.toIntExact(ClprMessagePayload.PROTOBUF.toBytes(payload).length());
        final var content = bundle(CHANNEL, List.of(payload));
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagePayloadBytes(serializedSize + limitOffset))
                .build();

        if (accepted) {
            assertThat(subject.validate(CHANNEL, content, config).newMessages()).containsExactly(payload);
            subject.prevalidate(CHANNEL, content, config);
        } else {
            assertThatThrownBy(() -> subject.validate(CHANNEL, content, config))
                    .isInstanceOf(PreCheckException.class)
                    .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
            assertThatThrownBy(() -> subject.prevalidate(CHANNEL, content, config))
                    .isInstanceOf(PreCheckException.class)
                    .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
        }
    }

    @Test
    void dataPayloadLimitDoesNotApplyToControlMessages() throws PreCheckException {
        final var payload = configPayload(timestamp(11, 0));
        final var content = bundle(CHANNEL, List.of(payload));
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagePayloadBytes(1))
                .build();
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(payload).length()).isGreaterThan(1);

        assertThat(subject.validate(CHANNEL, content, config).newMessages()).containsExactly(payload);
        subject.prevalidate(CHANNEL, content, config);
    }

    @Test
    void keepsOversizedReplyInAttestedRunningHash() throws PreCheckException {
        final var reply = replyPayload(1, 4);
        final var content = bundle(CHANNEL, List.of(reply));
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagePayloadBytes(1))
                .build();
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(reply).length()).isGreaterThan(1);

        final var validated = subject.validate(CHANNEL, content, config);
        assertThat(validated.newMessages()).containsExactly(reply);
        assertThat(validated.receivedRunningHash())
                .isEqualTo(content.metadataOrThrow().sentRunningHash());
        subject.prevalidate(CHANNEL, content, config);
    }

    @Test
    void rejectsGapButTreatsBundleBehindReceivedMessageIdAsNoProgress() {
        final var content = bundle(CHANNEL, List.of(dataPayload(1)));
        assertRejected(
                CHANNEL,
                content.copyBuilder()
                        .metadata(content.metadataOrThrow().copyBuilder().nextMessageId(3))
                        .build(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
        // A bundle entirely behind the received frontier may be an honest bundle that a longer one overtook.
        assertRejected(CHANNEL.copyBuilder().receivedMessageId(2).build(), content, CLPR_NO_PROGRESS);
        assertRejected(
                CHANNEL,
                content.copyBuilder()
                        .metadata(content.metadataOrThrow().copyBuilder().nextMessageId(1))
                        .build(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsBundleOfAlreadyReceivedMessagesAsNoProgress() {
        // The same bundle submitted again after the channel received its message.
        final var replay = replayOfOneReceivedMessage();

        assertRejected(RECEIVED_TWO, replay, CLPR_NO_PROGRESS);
        assertPrevalidationRejected(RECEIVED_TWO, replay, CLPR_NO_PROGRESS);
    }

    @Test
    void acceptsBundleOfAlreadyReceivedMessagesWithAckProgress() throws PreCheckException {
        final var channel = RECEIVED_TWO.copyBuilder().nextMessageId(3).build();

        final var validated = subject.validate(channel, withPeerAck(replayOfOneReceivedMessage(), 1), LEDGER_CONFIG);

        assertThat(validated.newMessages()).isEmpty();
        assertThat(validated.hasProgressOtherThanAck()).isFalse();
    }

    @Test
    void acceptsBundleOfAlreadyReceivedMessagesWithManifestProgress() throws PreCheckException {
        final var content = replayOfOneReceivedMessage()
                .copyBuilder()
                .newEndpointManifest(manifest(3))
                .build();

        final var validated = subject.validate(RECEIVED_TWO, content, LEDGER_CONFIG);

        assertThat(validated.newMessages()).isEmpty();
        assertThat(validated.hasProgressOtherThanAck()).isTrue();
        assertThat(validated.shouldUpdateManifest()).isTrue();
    }

    /** A bundle whose only message is message 2, which {@link #RECEIVED_TWO} has already received. */
    private static ClprBundleContent replayOfOneReceivedMessage() {
        return bundle(RECEIVED_TWO, List.of())
                .copyBuilder()
                .messages(dataPayload(1))
                .build();
    }

    @Test
    void acceptsEmptyInitialRunningHashAsZero() throws PreCheckException {
        final var channel =
                CHANNEL.copyBuilder().receivedRunningHash(Bytes.EMPTY).build();
        final var content = bundle(channel, List.of(dataPayload(1)));

        assertThat(subject.validate(channel, content, LEDGER_CONFIG).receivedRunningHash())
                .isEqualTo(ClprHashUtils.computeRunningHash(ZERO_HASH, dataPayload(1)));
    }

    @Test
    void rejectsMissingRunningHashAfterInitialMessage() {
        final var channel = CHANNEL.copyBuilder()
                .receivedMessageId(1)
                .receivedRunningHash(Bytes.EMPTY)
                .build();

        assertRejected(channel, bundle(channel, List.of(dataPayload(1))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsRunningHashMismatch() {
        final var content = bundle(CHANNEL, List.of(dataPayload(1)));

        assertRejected(
                CHANNEL,
                content.copyBuilder()
                        .metadata(content.metadataOrThrow().copyBuilder().sentRunningHash(ZERO_HASH))
                        .build(),
                CLPR_RUNNING_HASH_MISMATCH);
    }

    @Test
    void rejectsAckRegressionAndAckForUnsentMessage() {
        final var channel =
                CHANNEL.copyBuilder().ackedMessageId(1).nextMessageId(3).build();
        final var content = bundle(channel, List.of(dataPayload(1)));

        assertRejected(channel, withPeerAck(content, 0), CLPR_BUNDLE_VERIFICATION_FAILED);
        assertRejected(channel, withPeerAck(content, 3), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void acceptsUnchangedAckInInitialZeroNextMessageState() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(0).build();

        assertThat(subject.validate(channel, bundle(channel, List.of(dataPayload(1))), LEDGER_CONFIG)
                        .newMessages())
                .hasSize(1);
    }

    @Test
    void acceptsStrictlyAdvancingConfigurationsWithinBundle() throws PreCheckException {
        final var messages = List.of(configPayload(timestamp(11, 0)), configPayload(timestamp(11, 1)));

        assertThat(subject.validate(CHANNEL, bundle(CHANNEL, messages), LEDGER_CONFIG)
                        .newMessages())
                .containsExactlyElementsOf(messages);
    }

    @ParameterizedTest
    @CsvSource({"11, 0", "10, 999999999"})
    void rejectsNonIncreasingConfigurationWithinBundle(final long seconds, final int nanos) {
        final var messages = List.of(configPayload(timestamp(11, 0)), configPayload(timestamp(seconds, nanos)));

        assertRejected(CHANNEL, bundle(CHANNEL, messages), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsConfigurationNotNewerThanStoredTimestamp() {
        assertRejected(
                CHANNEL, bundle(CHANNEL, List.of(configPayload(PEER_TIMESTAMP))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsUnsupportedPeerProtocolVersion() {
        final var peerConfig = LEDGER_CONFIG
                .copyBuilder()
                .protocolVersion(2)
                .timestamp(timestamp(11, 0))
                .build();

        assertRejected(CHANNEL, bundle(CHANNEL, List.of(configPayload(peerConfig))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @ParameterizedTest
    @MethodSource("invalidTimestamps")
    void rejectsInvalidPeerConfigurationTimestamp(final Timestamp timestamp) {
        final var peerConfig = LEDGER_CONFIG.copyBuilder().timestamp(timestamp).build();

        assertRejected(CHANNEL, bundle(CHANNEL, List.of(configPayload(peerConfig))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void replayPrefixDoesNotRevalidateOrRefoldOldConfigurations() throws PreCheckException {
        // The replayed configuration predates stored state and uses an incompatible protocol. It was already
        // processed, so only the new tail participates in configuration validation and the running hash.
        final var replay = configPayload(LEDGER_CONFIG
                .copyBuilder()
                .protocolVersion(2)
                .timestamp(timestamp(1, 0))
                .build());
        final var baseHash = ClprHashUtils.computeRunningHash(ZERO_HASH, replay);
        final var channel = CHANNEL.copyBuilder()
                .receivedMessageId(1)
                .receivedRunningHash(baseHash)
                .build();
        final var newMessage = configPayload(timestamp(11, 0));
        final var content = bundle(channel, List.of(newMessage))
                .copyBuilder()
                .messages(replay, newMessage)
                .build();

        final var validated = subject.validate(channel, content, LEDGER_CONFIG);

        assertThat(validated.newMessages()).containsExactly(newMessage);
        assertThat(validated.receivedRunningHash()).isEqualTo(ClprHashUtils.computeRunningHash(baseHash, newMessage));
    }

    @Test
    void acceptsEmptyConfigUpdateButRejectsUnknownControlVariant() throws PreCheckException {
        final var emptyConfig = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder().configUpdate(ClprConfigUpdate.DEFAULT))
                .build();
        final var unknownControl = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.DEFAULT)
                .build();

        assertThat(subject.validate(CHANNEL, bundle(CHANNEL, List.of(emptyConfig)), LEDGER_CONFIG)
                        .newMessages())
                .containsExactly(emptyConfig);
        assertRejected(CHANNEL, bundle(CHANNEL, List.of(unknownControl)), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void validatesRepliesInOrderAcrossDataAndOneWaySlots() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(5).build();
        final var messages = List.of(dataPayload(1), replyPayload(1), replyPayload(4));
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, messages), 4), LEDGER_CONFIG);
        final var queue = queue(Map.of(
                1L, dataPayload(1),
                2L, configPayload(timestamp(11, 0)),
                3L, replyPayload(10),
                4L, dataPayload(1)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.AckedThrough(
                        4, validated.newMessages().size()));
    }

    @Test
    void acceptsDataAtCapacityWhenALaterReplyInThePrefixFreesSpace() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        final var messages = List.of(dataPayload(1), replyPayload(1));
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, messages), 1), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, dataPayload(1), 2L, dataPayload(1)));

        assertThat(subject.validateReplies(channel, validated, queue, 1))
                .isEqualTo(new ReplyValidation.AckedThrough(1, 2));
    }

    @Test
    void deferredReplyDoesNotAcknowledgeOutboundData() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(5).build();
        final var messages = List.of(dataPayload(1), dataPayload(1), dataPayload(1), replyPayload(2));
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, messages), 2), LEDGER_CONFIG);
        final var queue = queue(Map.of(
                1L, configPayload(timestamp(11, 0)),
                2L, dataPayload(1),
                3L, dataPayload(1),
                4L, dataPayload(1)));

        // The one-way acknowledgement makes room for the first DATA. The later reply is deferred,
        // so its target is still outstanding.
        assertThat(subject.validateReplies(channel, validated, queue, 2))
                .isEqualTo(new ReplyValidation.AckedThrough(1, 1));
    }

    @Test
    void returnsOutOfOrderReplyBeforeAcknowledgingData() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        final var validated = subject.validate(
                channel, withPeerAck(bundle(channel, List.of(replyPayload(2), replyPayload(1))), 2), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, dataPayload(1), 2L, dataPayload(1)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.OrderingViolated(1, 2));
    }

    @Test
    void defersDataAcknowledgementWhenReplyIsMissingButBundleOtherwiseProgresses() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(4).build();
        final var validated = subject.validate(
                channel, withPeerAck(bundle(channel, List.of(replyPayload(2), dataPayload(1))), 3), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, configPayload(timestamp(11, 0)), 2L, dataPayload(1), 3L, dataPayload(1)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.AckedThrough(
                        2, validated.newMessages().size()));
    }

    @Test
    void rejectsAckOnlyBundleWhenDeferredReplyPreventsAnyProgress() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, List.of()), 1), LEDGER_CONFIG);

        assertThatThrownBy(() -> subject.validateReplies(channel, validated, queue(Map.of(1L, dataPayload(1))), 1000))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_NO_PROGRESS));
    }

    @Test
    void acceptsAckOnlyBundleForOneWayMessages() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, List.of()), 2), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, configPayload(timestamp(11, 0)), 2L, replyPayload(10)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.AckedThrough(
                        2, validated.newMessages().size()));
    }

    @Test
    void rejectsRepliesForOneWaySlots() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        final var validated =
                subject.validate(channel, bundle(channel, List.of(replyPayload(1), replyPayload(2))), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, configPayload(timestamp(11, 0)), 2L, replyPayload(10)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.OrderingViolated(1, 1));
    }

    @Test
    void rejectsReplyForReceivedOneWaySlotAfterDataReplies() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(3).build();
        // The peer has received both slots, answers DATA 2, then sends a reply for CONTROL 1
        final var validated = subject.validate(
                channel, withPeerAck(bundle(channel, List.of(replyPayload(2), replyPayload(1))), 2), LEDGER_CONFIG);
        final var queue = queue(Map.of(1L, configPayload(timestamp(11, 0)), 2L, dataPayload(1)));

        assertThat(subject.validateReplies(channel, validated, queue, 1000))
                .isEqualTo(new ReplyValidation.OrderingViolated(3, 1));
    }

    @Test
    void rejectsTrailingReplyForUnacknowledgedDataSlot() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();
        final var validated = subject.validate(channel, bundle(channel, List.of(replyPayload(1))), LEDGER_CONFIG);

        assertThat(subject.validateReplies(channel, validated, queue(Map.of(1L, dataPayload(1))), 1000))
                .isEqualTo(new ReplyValidation.OrderingViolated(1, 1));
    }

    @ParameterizedTest
    @CsvSource({"0", "1", "9"})
    void rejectsTrailingRepliesForMissingOrPreviouslyAcknowledgedSlots(final long replyTarget)
            throws PreCheckException {
        final var channel =
                CHANNEL.copyBuilder().ackedMessageId(1).nextMessageId(3).build();
        final var validated =
                subject.validate(channel, bundle(channel, List.of(replyPayload(replyTarget))), LEDGER_CONFIG);

        assertThat(subject.validateReplies(channel, validated, queue(Map.of()), 1000))
                .isEqualTo(new ReplyValidation.OrderingViolated(2, replyTarget));
    }

    @Test
    void rejectsMissingAssignedOutboundSlotAsInternalCorruption() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();
        final var validated = subject.validate(channel, withPeerAck(bundle(channel, List.of()), 1), LEDGER_CONFIG);

        assertThatThrownBy(() -> subject.validateReplies(channel, validated, queue(Map.of()), 1000))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_INTERNAL_STATE_CORRUPTION));
    }

    @Test
    void replyValidationSkipsAlreadyProcessedReplayPrefixEvenWhenItsPayloadExceedsTheCurrentLimit()
            throws PreCheckException {
        final var replay = replyPayload(1, 4);
        final var channel = CHANNEL.copyBuilder()
                .receivedMessageId(1)
                .receivedRunningHash(ClprHashUtils.computeRunningHash(ZERO_HASH, replay))
                .ackedMessageId(1)
                .nextMessageId(3)
                .build();
        final var newReply = replyPayload(2);
        final var content = withPeerAck(bundle(channel, List.of(newReply)), 2)
                .copyBuilder()
                .messages(replay, newReply)
                .build();
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .throttles(THROTTLES.copyBuilder().maxMessagePayloadBytes(1))
                .build();
        final var validated = subject.validate(channel, content, config);

        assertThat(subject.validateReplies(channel, validated, queue(Map.of(2L, dataPayload(1))), 1000))
                .isEqualTo(new ReplyValidation.AckedThrough(
                        2, validated.newMessages().size()));
    }

    @Test
    void metadataLessBundleNeedsNoReplyValidation() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().ackedMessageId(1).build();
        final var validated = subject.validate(channel, anchorBundle(true, true), LEDGER_CONFIG);

        assertThat(subject.validateReplies(channel, validated, queue(Map.of()), 1000))
                .isEqualTo(new ReplyValidation.AckedThrough(
                        1, validated.newMessages().size()));
    }

    @Test
    void anAcknowledgementPastADataMessageNeedsItsReply() {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();

        assertThat(ClprBundleValidator.acknowledgementNeedsReply(channel, queue(Map.of(1L, dataPayload(1)))))
                .isTrue();
    }

    @Test
    void anAcknowledgementPastAControlOrReplyMessageNeedsNoReply() {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();

        assertThat(ClprBundleValidator.acknowledgementNeedsReply(
                        channel, queue(Map.of(1L, configPayload(timestamp(11, 0))))))
                .isFalse();
        assertThat(ClprBundleValidator.acknowledgementNeedsReply(channel, queue(Map.of(1L, replyPayload(10)))))
                .isFalse();
    }

    @Test
    void onlyTheNextMessageToAcknowledgeDecidesWhetherAReplyIsNeeded() {
        // Message 1, a DATA message, is acknowledged already; message 2, a reply, is next.
        final var channel =
                CHANNEL.copyBuilder().nextMessageId(3).ackedMessageId(1).build();

        assertThat(ClprBundleValidator.acknowledgementNeedsReply(
                        channel, queue(Map.of(1L, dataPayload(1), 2L, replyPayload(10)))))
                .isFalse();
    }

    @Test
    void aMessageMissingFromTheQueueLeavesTheDecisionToConsensus() {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();

        assertThat(ClprBundleValidator.acknowledgementNeedsReply(channel, queue(Map.of())))
                .isFalse();
    }

    @Test
    void aStoredMessageWithoutAPayloadNeedsAReplyAsInValidateReplies() {
        final var channel = CHANNEL.copyBuilder().nextMessageId(2).build();
        final var queue = new ReadableMessageQueueStore() {
            @Override
            public ClprMessageValue getMessage(final Bytes channelId, final long messageId) {
                return messageId == 1 ? ClprMessageValue.DEFAULT : null;
            }

            @Override
            public long sizeOfState() {
                return 1;
            }
        };

        assertThat(ClprBundleValidator.acknowledgementNeedsReply(channel, queue))
                .isTrue();
    }

    private static ReadableMessageQueueStore queue(final Map<Long, ClprMessagePayload> messages) {
        return new ReadableMessageQueueStore() {
            @Override
            public ClprMessageValue getMessage(final Bytes channelId, final long messageId) {
                final var payload = messages.get(messageId);
                return payload == null
                        ? null
                        : ClprMessageValue.newBuilder().payload(payload).build();
            }

            @Override
            public long sizeOfState() {
                return messages.size();
            }
        };
    }

    private static ClprMessagePayload replyPayload(final long messageId) {
        return replyPayload(messageId, 0);
    }

    private static ClprMessagePayload replyPayload(final long messageId, final int payloadBytes) {
        return ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(messageId)
                        .messageReplyData(Bytes.wrap(new byte[payloadBytes])))
                .build();
    }

    private static Stream<Arguments> invalidTimestamps() {
        return Stream.of(
                Arguments.of((Timestamp) null),
                Arguments.of(timestamp(-1, 0)),
                Arguments.of(timestamp(11, -1)),
                Arguments.of(timestamp(11, 1_000_000_000)));
    }

    // ========== prevalidation: what a stale channel read could wrongly reject is left to consensus ==========

    @Test
    void prevalidationAcceptsBundleStartingPastAnOlderReceivedId() throws PreCheckException {
        // Built for a channel that has already received 2 messages; this read is older and has received none
        final var bundleAhead = bundle(RECEIVED_TWO, List.of(dataPayload(1)));

        assertRejected(CHANNEL, bundleAhead, CLPR_BUNDLE_VERIFICATION_FAILED);
        subject.prevalidate(CHANNEL, bundleAhead, LEDGER_CONFIG);
    }

    @Test
    void prevalidationSkipsRunningHashForBundleStartingPastAnOlderReceivedId() throws PreCheckException {
        // From this older read, the hash of the 2 messages in between is unknown
        final var bundleAhead = withSentRunningHash(bundle(RECEIVED_TWO, List.of(dataPayload(1))), ANCHOR);

        subject.prevalidate(CHANNEL, bundleAhead, LEDGER_CONFIG);
    }

    @Test
    void prevalidationSkipsStoredConfigurationTimestampForBundleStartingPastAnOlderReceivedId()
            throws PreCheckException {
        // Not newer than this read's stored timestamp, which a configuration in between may have replaced
        final var bundleAhead = bundle(RECEIVED_TWO, List.of(configPayload(PEER_TIMESTAMP)));

        subject.prevalidate(CHANNEL, bundleAhead, LEDGER_CONFIG);
    }

    @Test
    void prevalidationAcceptsAckOfMessageNotYetSentInAnOlderRead() throws PreCheckException {
        // This read has sent nothing yet; the current channel may have sent 3 messages
        final var ackOfUnsent = withPeerAck(bundle(CHANNEL, List.of(dataPayload(1))), 3);

        assertRejected(CHANNEL, ackOfUnsent, CLPR_BUNDLE_VERIFICATION_FAILED);
        subject.prevalidate(CHANNEL, ackOfUnsent, LEDGER_CONFIG);
    }

    // ========== prevalidation: what no newer channel could accept is rejected ==========

    @Test
    void prevalidationRejectsRunningHashMismatchWhenBundleContinuesTheChannel() {
        final var badHash = withSentRunningHash(bundle(CHANNEL, List.of(dataPayload(1))), ANCHOR);

        assertPrevalidationRejected(CHANNEL, badHash, CLPR_RUNNING_HASH_MISMATCH);
    }

    @Test
    void prevalidationRejectsRunningHashMismatchOfTheNewTailWhenBundleRepeatsReceivedMessages() {
        final var channel = CHANNEL.copyBuilder()
                .receivedMessageId(1)
                .receivedRunningHash(ClprHashUtils.computeRunningHash(ZERO_HASH, dataPayload(1)))
                .build();
        // Repeats message 1 and carries message 2, but attests a hash that is not the chain through 2
        final var content = bundle(CHANNEL, List.of(dataPayload(1), dataPayload(2)));
        final var badHash = withSentRunningHash(content, ANCHOR);

        assertPrevalidationRejected(channel, badHash, CLPR_RUNNING_HASH_MISMATCH);
    }

    @Test
    void prevalidationRejectsConfigurationNotNewerThanStoredWhenBundleContinuesTheChannel() {
        assertPrevalidationRejected(
                CHANNEL, bundle(CHANNEL, List.of(configPayload(PEER_TIMESTAMP))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsNoProgress() {
        assertPrevalidationRejected(CHANNEL, bundle(CHANNEL, List.of()), CLPR_NO_PROGRESS);
    }

    @Test
    void prevalidationRejectsBundleOfAlreadyReceivedMessagesOnly() {
        assertPrevalidationRejected(RECEIVED_TWO, bundle(CHANNEL, List.of(dataPayload(1))), CLPR_NO_PROGRESS);
    }

    @Test
    void prevalidationRejectsBundleClaimingFewerSentMessagesThanItCarries() {
        final var content = bundle(CHANNEL, List.of(dataPayload(1)));

        assertPrevalidationRejected(
                CHANNEL,
                content.copyBuilder()
                        .metadata(content.metadataOrThrow().copyBuilder().nextMessageId(1))
                        .build(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsAckBelowTheChannelAck() {
        final var channel =
                CHANNEL.copyBuilder().ackedMessageId(1).nextMessageId(3).build();

        assertPrevalidationRejected(
                channel, withPeerAck(bundle(channel, List.of(dataPayload(1))), 0), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationAcceptsMoreMessagesThanMaxMessagesPerBundle() throws PreCheckException {
        final var messages = Collections.nCopies(THROTTLES.maxMessagesPerBundle() + 1, dataPayload(1));

        subject.prevalidate(CHANNEL, bundle(CHANNEL, messages), LEDGER_CONFIG);
    }

    @Test
    void prevalidationRejectsDataPayloadOverLimit() {
        assertPrevalidationRejected(CHANNEL, bundle(CHANNEL, List.of(dataPayload(4))), CLPR_PAYLOAD_TOO_LARGE);
    }

    @Test
    void prevalidationRejectsUnknownControlVariant() {
        final var unknown = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.DEFAULT)
                .build();

        assertPrevalidationRejected(CHANNEL, bundle(CHANNEL, List.of(unknown)), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsUnsupportedPeerProtocolVersion() {
        final var peerConfig = LEDGER_CONFIG
                .copyBuilder()
                .protocolVersion(2)
                .timestamp(timestamp(11, 0))
                .build();

        assertPrevalidationRejected(
                CHANNEL, bundle(CHANNEL, List.of(configPayload(peerConfig))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @ParameterizedTest
    @MethodSource("invalidTimestamps")
    void prevalidationRejectsInvalidPeerConfigurationTimestamp(final Timestamp timestamp) {
        final var peerConfig = LEDGER_CONFIG.copyBuilder().timestamp(timestamp).build();

        assertPrevalidationRejected(
                CHANNEL, bundle(CHANNEL, List.of(configPayload(peerConfig))), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsNonIncreasingConfigurationsEvenForBundleStartingPastAnOlderReceivedId() {
        final var messages = List.of(configPayload(timestamp(11, 1)), configPayload(timestamp(11, 0)));

        assertPrevalidationRejected(CHANNEL, bundle(RECEIVED_TWO, messages), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsMismatchedTrustAnchorAndId() {
        assertPrevalidationRejected(CHANNEL, anchorBundle(true, false), CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    // ========== prevalidation: bundles without queue metadata ==========

    @Test
    void prevalidationAcceptsStateUpdateOnlyTrustAnchorBundle() throws PreCheckException {
        subject.prevalidate(CHANNEL, anchorBundle(true, true), LEDGER_CONFIG);
    }

    @Test
    void prevalidationAcceptsStateUpdateOnlyAdvancingManifestBundle() throws PreCheckException {
        subject.prevalidate(
                CHANNEL,
                ClprBundleContent.newBuilder().newEndpointManifest(manifest(3)).build(),
                LEDGER_CONFIG);
    }

    @Test
    void malformedManifestHostNeverRejectsTheBundleBeforeConsensus() throws PreCheckException {
        // A malformed endpoint is dropped from the stored manifest instead of rejecting the bundle. A stale read may
        // see this manifest as advancing while consensus skips it as superseded and accepts the DATA, so neither
        // prevalidation step may drop the bundle over it.
        final var content = bundle(CHANNEL, List.of(dataPayload(1)))
                .copyBuilder()
                .newEndpointManifest(manifestWithHost(3, "\u0000"))
                .build();
        final var configuration = HederaTestConfigBuilder.create().getOrCreateConfig();
        final var queue = queue(Map.of());

        final var aligned = subject.prevalidate(CHANNEL, content, LEDGER_CONFIG);
        assertThat(aligned).isNotNull();
        assertThat(aligned.shouldUpdateManifest()).isTrue();
        subject.prevalidateCapacity(CHANNEL, aligned, THROTTLES, configuration, queue);

        final var projected =
                subject.channelAfterStateUpdates(CHANNEL, aligned, THROTTLES, configuration, queue, false);
        assertThat(projected.endpointManifestVersion()).isEqualTo(3L);
        assertThat(projected.endpointManifestOrThrow().endpoints()).isEmpty();
    }

    @Test
    void prevalidationRejectsMessagesWithoutQueueMetadata() {
        assertPrevalidationRejected(
                CHANNEL,
                anchorBundle(true, true).copyBuilder().messages(dataPayload(1)).build(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void prevalidationRejectsBundleWithoutQueueMetadataOrStateUpdate() {
        assertPrevalidationRejected(CHANNEL, ClprBundleContent.DEFAULT, CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    private static ClprBundleContent withSentRunningHash(final ClprBundleContent content, final Bytes hash) {
        return content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().sentRunningHash(hash))
                .build();
    }

    private void assertPrevalidationRejected(
            final ClprChannel channel, final ClprBundleContent content, final ResponseCodeEnum code) {
        assertThatThrownBy(() -> subject.prevalidate(channel, content, LEDGER_CONFIG))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(code));
    }

    private void assertRejected(
            final ClprChannel channel, final ClprBundleContent content, final ResponseCodeEnum code) {
        assertThatThrownBy(() -> subject.validate(channel, content, LEDGER_CONFIG))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(code));
    }

    static Stream<ClprThrottles> reducedAdvertisements() {
        return Stream.of(
                ADVERTISED.copyBuilder().maxMessagesPerBundle(1499).build(),
                ADVERTISED.copyBuilder().maxQueueDepth(11999).build(),
                ADVERTISED.copyBuilder().maxMessagePayloadBytes(89999).build(),
                ADVERTISED.copyBuilder().maxSyncBytes(4999999).build());
    }

    @ParameterizedTest
    @MethodSource("reducedAdvertisements")
    void rejectsEachReducedPeerDeliveryLimitBeforeSubmissionAndAtConsensus(final ClprThrottles reduced) {
        final var channel = CHANNEL.copyBuilder().peerThrottles(ADVERTISED).build();
        final var config = LEDGER_CONFIG
                .copyBuilder()
                .timestamp(timestamp(11, 0))
                .throttles(reduced)
                .build();
        final var content = bundle(channel, List.of(configPayload(config)));
        assertPrevalidationRejected(channel, content, CLPR_BUNDLE_VERIFICATION_FAILED);
        assertRejected(channel, content, CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void comparesWithTheLatestAdvertisementAcrossUpdatesWithoutThrottles() throws PreCheckException {
        final var channel = CHANNEL.copyBuilder().peerThrottles(ADVERTISED).build();
        final var raised = ADVERTISED
                .copyBuilder()
                .maxSyncBytes(6000000)
                .maxGasPerMessage(500000)
                .build();
        final var first = configPayload(LEDGER_CONFIG
                .copyBuilder()
                .timestamp(timestamp(11, 0))
                .throttles(raised)
                .build());
        final var omitted = configPayload(LEDGER_CONFIG
                .copyBuilder()
                .timestamp(timestamp(12, 0))
                .throttles((ClprThrottles) null)
                .build());
        final var later = LEDGER_CONFIG.copyBuilder().timestamp(timestamp(13, 0));
        final var accepted = bundle(
                channel,
                List.of(first, omitted, configPayload(later.throttles(raised).build())));
        assertThat(subject.validate(channel, accepted, LEDGER_CONFIG).newMessages())
                .hasSize(3);
        subject.prevalidate(channel, accepted, LEDGER_CONFIG);
        final var lowered = bundle(
                channel,
                List.of(
                        first,
                        omitted,
                        configPayload(later.throttles(ADVERTISED).build())));
        assertPrevalidationRejected(channel, lowered, CLPR_BUNDLE_VERIFICATION_FAILED);
        assertRejected(channel, lowered, CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    private static ClprBundleContent anchorBundle(final boolean hasAnchor, final boolean hasId) {
        return ClprBundleContent.newBuilder()
                .newTrustAnchor(hasAnchor ? ANCHOR : Bytes.EMPTY)
                .newTrustAnchorId(hasId ? NEW_ANCHOR_ID : Bytes.EMPTY)
                .build();
    }

    private static ClprBundleContent bundle(final ClprChannel channel, final List<ClprMessagePayload> newMessages) {
        var hash = channel.receivedRunningHash().length() == 0 ? ZERO_HASH : channel.receivedRunningHash();
        for (final var message : newMessages) {
            hash = ClprHashUtils.computeRunningHash(hash, message);
        }
        return ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(channel.receivedMessageId() + newMessages.size() + 1)
                        .receivedMessageId(channel.ackedMessageId())
                        .sentRunningHash(hash)
                        .status(ClprChannelStatus.ACTIVE))
                .messages(newMessages)
                .build();
    }

    private static ClprBundleContent withStatus(final ClprBundleContent content, final ClprChannelStatus status) {
        return content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().status(status))
                .build();
    }

    private static ClprBundleContent withPeerAck(final ClprBundleContent content, final long peerAck) {
        return content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(peerAck))
                .build();
    }

    private static ClprMessagePayload dataPayload(final int size) {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder().messageData(Bytes.wrap(new byte[size])))
                .build();
    }

    private static ClprMessagePayload configPayload(final Timestamp timestamp) {
        return configPayload(LEDGER_CONFIG.copyBuilder().timestamp(timestamp).build());
    }

    private static ClprMessagePayload configPayload(final ClprLedgerConfiguration configuration) {
        return ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder().configuration(configuration)))
                .build();
    }

    private static ClprEndpointManifest manifest(final long version) {
        return ClprEndpointManifest.newBuilder().version(version).build();
    }

    private static ClprEndpointManifest manifestWithHost(final long version, final String host) {
        return manifest(version)
                .copyBuilder()
                .endpoints(ClprEndpoint.newBuilder()
                        .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                .ipAddress(host)
                                .port(50211)
                                .build())
                        .build())
                .build();
    }

    private static Timestamp timestamp(final long seconds, final int nanos) {
        return Timestamp.newBuilder().seconds(seconds).nanos(nanos).build();
    }
}
