// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INTERNAL_STATE_CORRUPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_PAYLOAD_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_RUNNING_HASH_MISMATCH;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.ReadableMessageQueueStore;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Validates node-level bundle invariants without dispatching messages, modifying state, or charging fees.
 *
 * <p>The same checks run in two places:
 * <ul>
 *   <li>at consensus, in {@link com.hedera.node.app.service.clpr.impl.handlers.ClprSubmitBundleHandler}, against the
 *       handling state. The handler converts each failure into a {@code HandleException} and decides whether the
 *       submitting endpoint is penalized.</li>
 *   <li>before submission, in {@code ClprBundlePrevalidator}, using {@link #prevalidate} for checks safe against
 *       possibly stale state. An aligned working-state view also permits a retryable capacity check.</li>
 * </ul>
 *
 * <p>At consensus, call the methods in this order:
 * <ol>
 *   <li>{@link #validatePayloadSize} on the raw wire payload, before invoking the verifier;</li>
 *   <li>{@link #validateTrustAnchor} on the verifier's attested content;</li>
 *   <li>{@link #validate} with the attested content and the channel snapshot the proof was verified against;</li>
 *   <li>{@link #validateReplies} with the result of {@link #validate} and the outbound message queue.</li>
 * </ol>
 *
 * <p>Each failure is reported as a {@link PreCheckException} with the response code consensus handling reports for
 * it. Passing before submission does not guarantee acceptance, because the channel can advance before the
 * transaction is handled.
 *
 * <p>This class is stateless and thread-safe.
 */
@Singleton
public class ClprBundleValidator {
    /** Seed for the received running hash before the first message has been received. */
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);

    /**
     * Exists for Dagger injection; the validator holds no state.
     */
    @Inject
    public ClprBundleValidator() {}

    /**
     * Rejects an oversized wire payload before invoking a potentially expensive cryptographic verifier. The limit
     * applies to the raw bundle payload received from the peer; {@link #validate} applies the per-message limit.
     *
     * @param payload the raw bundle payload from the peer
     * @param throttles this ledger's CLPR throttles
     * @throws PreCheckException with {@code CLPR_PAYLOAD_TOO_LARGE} if the payload is longer than
     *     {@link ClprThrottles#maxSyncBytes()}
     */
    public void validatePayloadSize(@NonNull final Bytes payload, @NonNull final ClprThrottles throttles)
            throws PreCheckException {
        requireNonNull(payload);
        requireNonNull(throttles);
        validateTruePreCheck(payload.length() <= throttles.maxSyncBytes(), CLPR_PAYLOAD_TOO_LARGE);
    }

    /**
     * Checks the spec invariant that {@code new_trust_anchor_id} is non-empty if and only if {@code new_trust_anchor}
     * is non-empty.
     *
     * <p>{@link #validate} repeats this check. It is exposed separately so a caller can apply it before recording the
     * peer's observed endpoint-manifest version from the bundle metadata, which must happen even when
     * {@link #validate} later rejects the bundle with {@code CLPR_NO_PROGRESS}.
     *
     * @param content the verifier's attested bundle content
     * @throws PreCheckException with {@code CLPR_BUNDLE_VERIFICATION_FAILED} if only one of the successor trust anchor
     *     and its identifier is present
     */
    public void validateTrustAnchor(@NonNull final ClprBundleContent content) throws PreCheckException {
        requireNonNull(content);
        validateTruePreCheck(
                content.newTrustAnchor().length() == 0
                        ? content.newTrustAnchorId().length() == 0
                        : content.newTrustAnchorId().length() > 0,
                CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    /**
     * Checks the verifier's attested bundle content against the pre-bundle channel and this ledger's configuration.
     *
     * <p>The trust-anchor invariant of {@link #validateTrustAnchor} is checked first. A bundle without queue metadata
     * must then carry no messages, and must carry either a successor trust anchor or an endpoint manifest that
     * advances the channel's cached version. A bundle with queue metadata must pass these checks, in order:
     * <ol>
     *   <li><b>Progress</b> (spec §4.2 Step 1a, §2.1.2): the bundle meets at least one of the five Bundle Progress
     *       Criteria. It carries messages; installs a successor trust anchor whose id differs from the channel's
     *       current one; claims to acknowledge outbound messages past {@link ClprChannel#ackedMessageId()}; reports a
     *       peer status that advances this channel's shutdown, or this channel is {@code CLOSING} and may finish
     *       draining; or advances the endpoint manifest. A claimed acknowledgement is only matched against the
     *       outbound queue later, by {@link #validateReplies}, because the peer may legitimately defer a reply.</li>
     *   <li><b>Size limits</b> (spec §3.5.4): when {@link ClprThrottles#maxMessagePayloadBytes()} is positive, no
     *       serialized DATA payload larger than that. A bundle may carry more than
     *       {@link ClprThrottles#maxMessagesPerBundle()} messages; the handler leaves the new messages past that limit
     *       for a later bundle.</li>
     *   <li><b>Replay defense</b>: the bundle covers the peer's outbound ids that end at
     *       {@code metadata.next_message_id - 1}. Its first id must be at least 1 and at most
     *       {@code channel.received_message_id + 1}, so it skips nothing we have not received, and its last id must be
     *       at least {@code channel.received_message_id}. A bundle may repeat messages we already received, because the
     *       sender's view of our acknowledgement can lag. That prefix is dropped, which makes re-delivery idempotent;
     *       requiring an exact start would deadlock two peers whose bundles keep overlapping.</li>
     *   <li><b>Running hash</b> (spec §4.2 Step 4, §4.4): folding only the new messages into
     *       {@link ClprChannel#receivedRunningHash()} must give the peer's attested {@code sent_running_hash}. The
     *       replayed prefix is already folded into the stored hash. An empty stored hash is only valid before the
     *       first message has been received, and then starts from 32 zero bytes. Replies are hashed as attested,
     *       even if their data exceeds the current application callback limit.</li>
     *   <li><b>Acknowledgement bounds</b>: the peer's {@code received_message_id} must not be below
     *       {@link ClprChannel#ackedMessageId()}, and, unless equal to it, must be below
     *       {@link ClprChannel#nextMessageId()}, the next id this ledger would assign.</li>
     *   <li><b>Control messages</b> (spec §1.1, §1.3): each new control message must be a known variant, and each
     *       enclosed configuration must match this ledger's protocol version and carry a valid timestamp later than
     *       the previous one. Its delivery limits must preserve the latest advertisement. A bad configuration
     *       rejects the bundle before any application message is dispatched.</li>
     * </ol>
     *
     * @param channel the channel before this bundle is applied; it must be the snapshot the proof was verified against
     * @param content the verifier's attested bundle content
     * @param ledgerConfig this ledger's configuration, which supplies the throttles and the protocol version
     * @return the validated content with its new (non-replayed) messages, the running hash after them, and the
     *     progress facts needed to apply it
     * @throws PreCheckException with {@code CLPR_NO_PROGRESS}, {@code CLPR_PAYLOAD_TOO_LARGE},
     *     {@code CLPR_RUNNING_HASH_MISMATCH}, or {@code CLPR_BUNDLE_VERIFICATION_FAILED} if a check fails
     */
    @NonNull
    public ValidatedBundle validate(
            @NonNull final ClprChannel channel,
            @NonNull final ClprBundleContent content,
            @NonNull final ClprLedgerConfiguration ledgerConfig)
            throws PreCheckException {
        requireNonNull(channel);
        requireNonNull(content);
        requireNonNull(ledgerConfig);
        validateTrustAnchor(content);

        final var metadata = content.metadata();
        final var messages = content.messages();
        // Compare against the original channel, before installing either state update.
        final boolean shouldUpdateManifest = advancesManifest(channel, content);
        if (metadata == null) {
            validateStateUpdateOnlyBundle(channel, content, shouldUpdateManifest);
            return new ValidatedBundle(content, List.of(), channel.receivedRunningHash(), true, shouldUpdateManifest);
        }
        // The sender may overlap messages already processed, but it must not skip any unseen
        // messages or claim to have sent fewer than we have received. These checks come before
        // the progress check, so a malformed range is never mistaken for a resubmitted bundle.
        final long lastIdBeforeBundle = metadata.nextMessageId() - messages.size() - 1;
        validateTruePreCheck(
                lastIdBeforeBundle >= 0 && lastIdBeforeBundle <= channel.receivedMessageId(),
                CLPR_BUNDLE_VERIFICATION_FAILED);
        final long skipCount = channel.receivedMessageId() - lastIdBeforeBundle;
        validateNotSuperseded(skipCount, messages);
        final var newMessages = skipCount > 0 ? messages.subList((int) skipCount, messages.size()) : messages;
        final boolean hasStateProgress =
                validateProgress(channel, content, metadata, newMessages, shouldUpdateManifest);
        validateSizeLimits(messages, ledgerConfig.throttlesOrThrow());

        final var computedHash = validateRunningHash(channel, metadata, newMessages);

        final var peerReceivedMessageId = metadata.receivedMessageId();
        final var oldAckedMessageId = channel.ackedMessageId();
        validateTruePreCheck(peerReceivedMessageId >= oldAckedMessageId, CLPR_BUNDLE_VERIFICATION_FAILED);
        // Preserve the initial "nothing sent, nothing acked" state, even if nextMessageId is zero.
        validateTruePreCheck(
                peerReceivedMessageId < channel.nextMessageId() || peerReceivedMessageId == oldAckedMessageId,
                CLPR_BUNDLE_VERIFICATION_FAILED);

        validateControlMessages(newMessages, ledgerConfig, channel.peerConfigTimestamp(), channel.peerThrottles());
        return new ValidatedBundle(content, newMessages, computedHash, hasStateProgress, shouldUpdateManifest);
    }

    /**
     * Checks bundle validity against a potentially stale channel before gossip. Capacity failures are retryable.
     *
     * <p>{@code channel} is read from the working state, which caches reads until the round ends, so it can be older
     * than the state consensus applies the bundle to. A channel only advances, so these checks are safe:
     * <ul>
     *   <li>trust-anchor invariant, state-update-only bundle rules, and size limits;</li>
     *   <li>progress ({@code CLPR_NO_PROGRESS});</li>
     *   <li>the bundle covers a message past {@code received_message_id}, and the peer ack is not below
     *       {@code acked_message_id};</li>
     *   <li>control messages: known variant, protocol version, valid and increasing timestamps;</li>
     *   <li>if the bundle continues from {@code received_message_id}: the running hash, and configuration timestamps
     *       against {@code peer_config_timestamp}. The channel is one record, so these describe the same point.</li>
     * </ul>
     *
     * <p>Consensus decides gaps, acknowledgement bounds and reply ordering on consistent state. An aligned
     * result lets the caller check queue capacity before submission. When a subsequent DATA-only frame is
     * ahead and offers no acknowledgement or state progress, a full queue can defer it on this read alone.
     *
     * @param channel this ledger's channel as read before gossip, possibly older than the state consensus applies
     * @param content the verifier's attested bundle content
     * @param ledgerConfig this ledger's configuration, which supplies the throttles and the protocol version
     * @return the aligned bundle for capacity checks, or null if the proof is ahead of the local view
     * @throws PreCheckException with {@code CLPR_NO_PROGRESS}, {@code CLPR_PAYLOAD_TOO_LARGE},
     *     {@code CLPR_RUNNING_HASH_MISMATCH}, {@code CLPR_QUEUE_FULL}, or {@code CLPR_BUNDLE_VERIFICATION_FAILED}
     */
    @Nullable
    public ValidatedBundle prevalidate(
            @NonNull final ClprChannel channel,
            @NonNull final ClprBundleContent content,
            @NonNull final ClprLedgerConfiguration ledgerConfig)
            throws PreCheckException {
        requireNonNull(channel);
        requireNonNull(content);
        requireNonNull(ledgerConfig);
        validateTrustAnchor(content);

        final var metadata = content.metadata();
        final var messages = content.messages();
        final boolean shouldUpdateManifest = advancesManifest(channel, content);
        if (metadata == null) {
            validateStateUpdateOnlyBundle(channel, content, shouldUpdateManifest);
            return new ValidatedBundle(content, List.of(), channel.receivedRunningHash(), true, shouldUpdateManifest);
        }
        // As in validate, a malformed range is rejected before the progress check.
        final long lastIdBeforeBundle = metadata.nextMessageId() - messages.size() - 1;
        validateTruePreCheck(lastIdBeforeBundle >= 0, CLPR_BUNDLE_VERIFICATION_FAILED);
        final long skipCount = channel.receivedMessageId() - lastIdBeforeBundle;
        validateNotSuperseded(skipCount, messages);
        // The channel is read as one record, so its received id, running hash and peer configuration timestamp always
        // describe the same point. When the bundle continues from that point, the tail can be checked against it.
        final var continuesChannel = skipCount >= 0;
        final var newMessages = continuesChannel ? messages.subList((int) skipCount, messages.size()) : messages;
        final boolean hasStateProgress =
                validateProgress(channel, content, metadata, newMessages, shouldUpdateManifest);
        validateSizeLimits(messages, ledgerConfig.throttlesOrThrow());
        if (continuesChannel) {
            validateRunningHash(channel, metadata, newMessages);
        }
        validateTruePreCheck(metadata.receivedMessageId() >= channel.ackedMessageId(), CLPR_BUNDLE_VERIFICATION_FAILED);
        // Timestamps depend on the exact prefix. Delivery limits only grow beyond any stored advertisement.
        validateControlMessages(
                newMessages,
                ledgerConfig,
                continuesChannel ? channel.peerConfigTimestamp() : null,
                channel.peerThrottles());
        // A later DATA-only frame in the same stream can be ahead because its predecessor was deferred.
        // With no new receipt or independent progress it cannot free a reply slot on this view either.
        if (!continuesChannel
                && !hasStateProgress
                && metadata.receivedMessageId() == channel.ackedMessageId()
                && !messages.isEmpty()
                && messages.stream().allMatch(ClprMessagePayload::hasMessage)) {
            validateTruePreCheck(hasReplyCapacity(channel, ledgerConfig.throttlesOrThrow()), CLPR_QUEUE_FULL);
        }
        if (!continuesChannel
                || (metadata.receivedMessageId() >= channel.nextMessageId()
                        && metadata.receivedMessageId() != channel.ackedMessageId())) {
            return null;
        }
        return new ValidatedBundle(
                content, newMessages, metadata.sentRunningHash(), hasStateProgress, shouldUpdateManifest);
    }

    private static boolean hasReplyCapacity(final ClprChannel channel, final ClprThrottles throttles) {
        return channel.nextMessageId() - channel.ackedMessageId() - 1 < 2L * throttles.maxQueueDepth();
    }

    /** Projects authenticated channel state and checks that outstanding slots can still be sent. */
    public ClprChannel channelAfterStateUpdates(
            @NonNull final ClprChannel channel,
            @NonNull final ValidatedBundle bundle,
            @NonNull final ClprThrottles throttles,
            @NonNull final Configuration configuration,
            @NonNull final ReadableMessageQueueStore queue,
            final boolean manualRecovery)
            throws PreCheckException {
        final var content = bundle.content();
        if (!bundle.shouldUpdateManifest() && content.newTrustAnchor().length() == 0) {
            return channel;
        }
        final var builder = channel.copyBuilder();
        if (bundle.shouldUpdateManifest()) {
            try {
                final var manifest = ClprPeerManifestPolicy.boundedManifest(
                        content.newEndpointManifestOrThrow(), throttles.maxPeerEndpoints());
                builder.endpointManifest(manifest).endpointManifestVersion(manifest.version());
            } catch (final IllegalArgumentException e) {
                throw new PreCheckException(CLPR_BUNDLE_VERIFICATION_FAILED);
            }
            if (hasNewerManifestProof(channel, content)) {
                builder.endpointManifestProofTimestamp(content.manifestProofTimestamp());
            }
            if (manualRecovery) {
                builder.peerManifestRecovered(true);
            }
        }
        if (content.newTrustAnchor().length() > 0) {
            builder.trustAnchor(content.newTrustAnchor()).trustAnchorId(content.newTrustAnchorId());
        }
        final var updated = builder.build();
        if (updated.protobufSize() > channel.protobufSize()) {
            final long syncBytes = channel.peerThrottlesOrElse(throttles).maxSyncBytes();
            validateTruePreCheck(
                    ClprThrottlesValidator.channelFitsSingleMessageProof(configuration, updated, syncBytes),
                    CLPR_BUNDLE_VERIFICATION_FAILED);
            final long budget = ClprThrottlesValidator.senderPayloadBudget(configuration, updated, syncBytes);
            if (budget < ClprThrottlesValidator.senderPayloadBudget(configuration, channel, syncBytes)) {
                // Receipts in this proof cover slots even if their replies are outstanding.
                final long received = content.metadata() == null
                        ? channel.ackedMessageId()
                        : content.metadataOrThrow().receivedMessageId();
                final long lastQueued = channel.nextMessageId() - 1;
                validateTruePreCheck(
                        lastQueued - received <= ClprThrottlesValidator.MAX_MESSAGES_PER_BUNDLE, CLPR_QUEUE_FULL);
                for (long id = received + 1; id <= lastQueued; id++) {
                    final var slot = queue.getMessage(channel.channelId(), id);
                    validateTruePreCheck(slot != null && slot.hasPayload(), CLPR_INTERNAL_STATE_CORRUPTION);
                    validateTruePreCheck(slot.payloadOrThrow().protobufSize() <= budget, CLPR_QUEUE_FULL);
                }
            }
        }
        return updated;
    }

    /** Reject an unusable projected channel and defer known backpressure. Consensus decides inconclusive slot reads. */
    public void prevalidateCapacity(
            @NonNull final ClprChannel channel,
            @NonNull final ValidatedBundle bundle,
            @NonNull final ClprThrottles throttles,
            @NonNull final Configuration configuration,
            @NonNull final ReadableMessageQueueStore queue)
            throws PreCheckException {
        try {
            channelAfterStateUpdates(channel, bundle, throttles, configuration, queue, false);
            final int capacity = throttles.maxQueueDepth();
            // If a single reply fits, at least the first new message can advance. At the limit,
            // use the consensus prefix selector: a receipt or a later reply may still free space.
            if (!bundle.hasStateProgress()
                    && !bundle.newMessages().isEmpty()
                    && !hasReplyCapacity(channel, throttles)) {
                validateReplies(channel, bundle, queue, capacity);
            }
        } catch (final PreCheckException e) {
            if (e.responseCode() == CLPR_QUEUE_FULL || e.responseCode() == CLPR_BUNDLE_VERIFICATION_FAILED) {
                throw e;
            }
        }
    }

    /**
     * Returns whether the bundle's endpoint manifest advances the channel's cached version.
     *
     * @param channel the channel before this bundle is applied
     * @param content the verifier's attested bundle content
     * @return {@code true} if the bundle carries a manifest with a higher version than the channel's
     */
    private static boolean advancesManifest(
            @NonNull final ClprChannel channel, @NonNull final ClprBundleContent content) {
        final var newManifest = content.newEndpointManifest();
        return newManifest != null
                && newManifest.version() > channel.endpointManifestVersion()
                && (!channel.peerManifestRecovered() || hasNewerManifestProof(channel, content));
    }

    /** Whether the manifest is proven against a valid source block newer than the recorded one. */
    public static boolean hasNewerManifestProof(
            @NonNull final ClprChannel channel, @NonNull final ClprBundleContent content) {
        final var timestamp = content.manifestProofTimestamp();
        return timestamp != null
                && timestamp.seconds() >= 0
                && timestamp.nanos() >= 0
                && timestamp.nanos() < 1_000_000_000
                && isTimestampBefore(channel.endpointManifestProofTimestamp(), timestamp);
    }

    /**
     * Folds the bundle's new messages into the channel's received running hash and checks the result against the
     * peer's attested {@code sent_running_hash}. An empty stored hash is only valid before the first message has been
     * received, and then starts from 32 zero bytes.
     *
     * @param channel the channel the new messages continue from
     * @param metadata the bundle's queue metadata
     * @param newMessages the bundle's messages after the channel's received point, in order
     * @return the running hash after the new messages
     * @throws PreCheckException with {@code CLPR_BUNDLE_VERIFICATION_FAILED} if the stored hash is empty after the first
     *     message, or {@code CLPR_RUNNING_HASH_MISMATCH} if the hashes differ
     */
    @NonNull
    private static Bytes validateRunningHash(
            @NonNull final ClprChannel channel,
            @NonNull final ClprQueueMetadata metadata,
            @NonNull final List<ClprMessagePayload> newMessages)
            throws PreCheckException {
        // Resume the hash chain from our anchor, folding only the new tail.
        var computedHash = channel.receivedRunningHash();
        if (computedHash.length() == 0) {
            validateTruePreCheck(channel.receivedMessageId() == 0, CLPR_BUNDLE_VERIFICATION_FAILED);
            computedHash = ZERO_HASH;
        }
        for (final var payload : newMessages) {
            computedHash = ClprHashUtils.computeRunningHash(computedHash, payload);
        }
        validateTruePreCheck(computedHash.equals(metadata.sentRunningHash()), CLPR_RUNNING_HASH_MISMATCH);
        return computedHash;
    }

    /**
     * Checks that a bundle without queue metadata carries no messages and a proven anchor or manifest update that
     * advances the channel. A trust anchor whose id equals the installed one is not an advancement (progress criterion
     * 2), so a bundle that repeats it makes no progress.
     *
     * @param channel the channel before this bundle is applied
     * @param content the verifier's attested bundle content
     * @param shouldUpdateManifest whether the bundle's manifest advances the channel's cached version
     * @throws PreCheckException for malformed content, or with {@code CLPR_NO_PROGRESS} for a repeated anchor or a
     *     stale manifest
     */
    private static void validateStateUpdateOnlyBundle(
            @NonNull final ClprChannel channel,
            @NonNull final ClprBundleContent content,
            final boolean shouldUpdateManifest)
            throws PreCheckException {
        validateTruePreCheck(
                content.messages().isEmpty()
                        && (content.newTrustAnchor().length() > 0 || content.hasNewEndpointManifest()),
                CLPR_BUNDLE_VERIFICATION_FAILED);
        validateTruePreCheck(advancesTrustAnchor(channel, content) || shouldUpdateManifest, CLPR_NO_PROGRESS);
    }

    /**
     * Returns whether the bundle installs a trust anchor whose id differs from the channel's installed one.
     *
     * @param channel the channel before this bundle is applied
     * @param content the verifier's attested bundle content
     * @return whether the bundle advances the trust anchor
     */
    private static boolean advancesTrustAnchor(
            @NonNull final ClprChannel channel, @NonNull final ClprBundleContent content) {
        return content.newTrustAnchor().length() > 0
                && !content.newTrustAnchorId().equals(channel.trustAnchorId());
    }

    /**
     * Rejects a bundle whose messages all end before the channel's received point. Such a bundle was valid against an
     * earlier state of the channel and was overtaken by a longer one, for example when several nodes submit
     * overlapping bundles. Delivering it changes nothing, and submitting it is not misbehavior, so it fails with
     * {@code CLPR_NO_PROGRESS}, which carries no endpoint penalty.
     *
     * @param skipCount how many of the bundle's leading messages the channel has already received
     * @param messages the bundle's messages
     * @throws PreCheckException with {@code CLPR_NO_PROGRESS} if the channel has received past the bundle's last message
     */
    private static void validateNotSuperseded(final long skipCount, @NonNull final List<ClprMessagePayload> messages)
            throws PreCheckException {
        validateTruePreCheck(skipCount <= messages.size(), CLPR_NO_PROGRESS);
    }

    /**
     * Checks that a bundle with queue metadata meets at least one of the five progress criteria.
     *
     * @param channel the channel before this bundle is applied
     * @param content the verifier's attested bundle content
     * @param metadata the bundle's queue metadata
     * @param newMessages the bundle's messages after the channel's received point, in order
     * @param shouldUpdateManifest whether the bundle's manifest advances the channel's cached version
     * @return whether the bundle carries an anchor, manifest, or status update independent of message acceptance
     * @throws PreCheckException with {@code CLPR_NO_PROGRESS} if it meets none
     */
    private static boolean validateProgress(
            @NonNull final ClprChannel channel,
            @NonNull final ClprBundleContent content,
            @NonNull final ClprQueueMetadata metadata,
            @NonNull final List<ClprMessagePayload> newMessages,
            final boolean shouldUpdateManifest)
            throws PreCheckException {
        // Any one of the five progress criteria suffices. The claimed ack is rechecked by the
        // handler against the outbound queue because replies may legitimately be deferred.
        final boolean hasStateProgress = advancesTrustAnchor(channel, content)
                || isStateTransitionProgress(metadata.status(), channel, newMessages)
                || shouldUpdateManifest;
        // Messages count only if the last one is past the received point. A bundle whose messages were all
        // received already, such as a resubmitted bundle, makes no progress through them.
        final boolean hasNewMessages =
                !content.messages().isEmpty() && metadata.nextMessageId() - 1 > channel.receivedMessageId();
        validateTruePreCheck(
                hasNewMessages || hasStateProgress || metadata.receivedMessageId() > channel.ackedMessageId(),
                CLPR_NO_PROGRESS);
        return hasStateProgress;
    }

    /**
     * Checks, when the limit is positive, each data message's complete serialized payload size.
     *
     * <p>The message count is not checked. A peer sizes its bundles by the {@code max_messages_per_bundle} we last
     * sent it, and only learns a lower limit from a configuration update in one of our bundles, which we enqueue when
     * we handle one of its bundles. Rejecting a larger bundle would keep a peer with a longer backlog from ever learning
     * the lower limit, so {@code ClprSubmitBundleHandler} instead handles at most {@code max_messages_per_bundle} new
     * messages and leaves the rest for a later bundle. {@link ClprThrottles#maxSyncBytes()} still bounds the bundle.
     *
     * @param messages the bundle's messages
     * @param throttles this ledger's throttles
     * @throws PreCheckException with {@code CLPR_PAYLOAD_TOO_LARGE} if a data message is too large
     */
    private static void validateSizeLimits(
            @NonNull final List<ClprMessagePayload> messages, @NonNull final ClprThrottles throttles)
            throws PreCheckException {
        final long maxPayloadBytes = throttles.maxMessagePayloadBytes();
        if (maxPayloadBytes > 0) {
            for (final var payload : messages) {
                if (payload.hasMessage()) {
                    validateTruePreCheck(
                            ClprMessagePayload.PROTOBUF.measureRecord(payload) <= maxPayloadBytes,
                            CLPR_PAYLOAD_TOO_LARGE);
                }
            }
        }
    }

    /**
     * Matches the replies among the bundle's new messages against this ledger's outbound queue, without modifying
     * either.
     *
     * <p>The peer has received our outbound messages {@code channel.acked_message_id + 1} through
     * {@code metadata.received_message_id}. Walking them in order, one-way slots (control messages and our own
     * replies) need no reply, and each data slot takes the bundle's next reply, which must name that slot (spec
     * §4.5). Running out of replies is not a violation: the acknowledgement stops just before the first unanswered
     * data slot, whose reply may arrive in a later bundle (spec §5).
     *
     * <p>Any reply left over after that walk is an ordering violation. Control messages and replies do not generate
     * replies, so a reply can only answer the data slot the walk paired it with.
     *
     * <p>A bundle without queue metadata acknowledges nothing new.
     *
     * <p>Ordering violations are returned rather than thrown: consensus handling pauses the channel and penalizes the
     * submitting endpoint while still committing that outcome. Reply ordering and capacity are checked only
     * at consensus, where the channel and outbound queue are read from consistent state.
     *
     * <p>After validating the entire bundle's reply ordering, select the longest prefix whose replies
     * fit in the outbound queue. Only replies in that prefix can advance the DATA acknowledgement.
     * One-way acknowledgements and independently proved state updates can advance even at capacity.
     *
     * @param channel the channel before this bundle is applied
     * @param bundle the result of {@link #validate} for the same channel and bundle
     * @param messageQueueStore this ledger's outbound message queue
     * @param maxQueueDepth this ledger's expand-only ordinary queue budget, also reserved once for replies
     * @return the accepted prefix and its acknowledgement, or the first ordering violation
     * @throws PreCheckException with {@code CLPR_INTERNAL_STATE_CORRUPTION} if an outbound slot the peer has received
     *     is missing from the queue, or with {@code CLPR_NO_PROGRESS} if the bundle's only progress was a claimed
     *     acknowledgement that its replies cannot advance, or with {@code CLPR_QUEUE_FULL} if backpressure
     *     prevents any progress; consensus handling does not penalize the endpoint for these failures
     */
    @NonNull
    public ReplyValidation validateReplies(
            @NonNull final ClprChannel channel,
            @NonNull final ValidatedBundle bundle,
            @NonNull final ReadableMessageQueueStore messageQueueStore,
            final int maxQueueDepth)
            throws PreCheckException {
        requireNonNull(channel);
        requireNonNull(bundle);
        requireNonNull(messageQueueStore);
        final var metadata = bundle.content().metadata();
        final long oldAckedMessageId = channel.ackedMessageId();
        if (metadata == null) {
            return new ReplyValidation.AckedThrough(oldAckedMessageId, 0);
        }

        final var channelId = channel.channelId();
        final var messages = bundle.newMessages();
        final var checkpoints = new ArrayList<AckCheckpoint>();
        int replyIndex = 0;
        final long peerReceivedMessageId = metadata.receivedMessageId();
        long newAckedMessageId = peerReceivedMessageId;
        for (long id = oldAckedMessageId + 1; id <= peerReceivedMessageId; id++) {
            final var message = messageQueueStore.getMessage(channelId, id);
            // An assigned outbound slot must exist until it has been acknowledged.
            validateTruePreCheck(message != null, CLPR_INTERNAL_STATE_CORRUPTION);
            final var payload = message.payload();
            if (payload != null && (payload.hasControl() || payload.hasMessageReply())) {
                continue;
            }
            while (replyIndex < messages.size() && !messages.get(replyIndex).hasMessageReply()) {
                replyIndex++;
            }
            if (replyIndex == messages.size()) {
                newAckedMessageId = id - 1;
                break;
            }
            final long repliedTo =
                    messages.get(replyIndex).messageReplyOrThrow().messageId();
            if (repliedTo != id) {
                return new ReplyValidation.OrderingViolated(id, repliedTo);
            }
            // Without this reply, the prefix can acknowledge all slots up to the preceding one.
            checkpoints.add(new AckCheckpoint(replyIndex++, id - 1));
        }

        // Preserve the handler's precedence: reject ineffective ack-only progress before
        // inspecting trailing replies. A peer may legitimately defer a DATA reply.
        validateTruePreCheck(
                bundle.hasProgressOtherThanAck() || newAckedMessageId > oldAckedMessageId, CLPR_NO_PROGRESS);

        // Control messages and replies generate no reply, so every reply must answer the data slot the walk paired
        // it with
        for (; replyIndex < messages.size(); replyIndex++) {
            final var payload = messages.get(replyIndex);
            if (payload.hasMessageReply()) {
                return new ReplyValidation.OrderingViolated(
                        newAckedMessageId + 1, payload.messageReplyOrThrow().messageId());
            }
        }
        return selectPrefix(channel, bundle, newAckedMessageId, checkpoints, maxQueueDepth);
    }

    /**
     * Returns whether acknowledging past {@code channel}'s {@code acked_message_id} needs a reply: the next message to
     * acknowledge is a DATA message, which {@link #validateReplies} acknowledges only together with its reply. A bundle
     * with no reply among its new messages therefore leaves the acknowledgement where it is. The queue is read before
     * gossip, while consensus may be changing it, so a missing message is inconclusive and returns {@code false}, which
     * leaves the decision to consensus.
     *
     * @param channel the channel as read before gossip
     * @param queue this ledger's outbound message queue
     * @return whether the next message to acknowledge is a DATA message
     */
    public static boolean acknowledgementNeedsReply(
            @NonNull final ClprChannel channel, @NonNull final ReadableMessageQueueStore queue) {
        requireNonNull(channel);
        requireNonNull(queue);
        final var next = queue.getMessage(channel.channelId(), channel.ackedMessageId() + 1);
        if (next == null) {
            return false;
        }
        // As in validateReplies, every message other than a control or reply message waits for its reply.
        final var payload = next.payload();
        return payload == null || !(payload.hasControl() || payload.hasMessageReply());
    }

    private record AckCheckpoint(int replyIndex, long ackWithoutReply) {}

    private static ReplyValidation.AckedThrough selectPrefix(
            @NonNull final ClprChannel channel,
            @NonNull final ValidatedBundle bundle,
            final long fullAck,
            @NonNull final List<AckCheckpoint> checkpoints,
            final long maxQueueDepth)
            throws PreCheckException {
        final var messages = bundle.newMessages();
        int checkpointIndex = 0;
        int repliesNeeded = 0;
        int acceptedCount = 0;
        long acceptedAck = channel.ackedMessageId();
        for (int count = 0; ; count++) {
            if (checkpointIndex < checkpoints.size()
                    && count > checkpoints.get(checkpointIndex).replyIndex()) {
                checkpointIndex++;
            }
            final long prefixAck = checkpointIndex < checkpoints.size()
                    ? checkpoints.get(checkpointIndex).ackWithoutReply()
                    : fullAck;
            final long remainingDepth = channel.nextMessageId() - prefixAck - 1;
            // A later reply can free space, so keep scanning even when an earlier prefix did not fit.
            // Nested sends, including a prepended config update, fit in the ordinary half.
            // The other half remains reserved for replies.
            if (repliesNeeded == 0 || Math.max(maxQueueDepth, remainingDepth) + repliesNeeded <= 2 * maxQueueDepth) {
                acceptedCount = count;
                acceptedAck = prefixAck;
            }
            if (count == messages.size()) {
                break;
            }
            if (messages.get(count).hasMessage()) {
                repliesNeeded++;
            }
        }
        validateTruePreCheck(
                messages.isEmpty()
                        || acceptedCount > 0
                        || acceptedAck > channel.ackedMessageId()
                        || bundle.hasStateProgress(),
                CLPR_QUEUE_FULL);
        return new ReplyValidation.AckedThrough(acceptedAck, acceptedCount);
    }

    /**
     * Outcome of {@link #validateReplies}: the accepted message prefix and acknowledgement, or a reply ordering
     * violation.
     */
    public sealed interface ReplyValidation {
        /**
         * The replies are in order and the selected prefix fits the reply capacity.
         *
         * @param lastAckedMessageId the highest outbound message id the accepted prefix acknowledges
         * @param acceptedMessageCount the number of new messages to process from the start of the new tail
         */
        record AckedThrough(long lastAckedMessageId, int acceptedMessageCount) implements ReplyValidation {}

        /**
         * A reply does not name the outbound message it had to acknowledge (spec §4.5).
         *
         * @param expectedMessageId the oldest unanswered data message, which the reply had to name; for a reply left
         *     over after the acknowledged range, the first id past that range
         * @param repliedMessageId the outbound message id the reply named instead
         */
        record OrderingViolated(long expectedMessageId, long repliedMessageId) implements ReplyValidation {}
    }

    /**
     * Validates every control message among the bundle's new messages, before any of them is applied:
     * <ul>
     *   <li>Spec §1.3: a control message with no known variant set comes from a newer protocol version. Skipping it
     *       would let state diverge, so the entire bundle is rejected.</li>
     *   <li>Spec §1.1: an enclosed configuration's {@code protocol_version} must equal this ledger's.</li>
     *   <li>Spec §1.1: its {@code timestamp} must be present, with non-negative seconds and nanos in
     *       {@code [0, 999_999_999]}.</li>
     *   <li>Spec §1.3: its timestamp must be strictly later than the previous configuration's. The comparison starts
     *       from the channel's stored {@code peer_config_timestamp} and advances with each update, so several updates
     *       in one bundle must also be strictly ordered.</li>
     * </ul>
     *
     * <p>A {@code ConfigUpdate} without an enclosed configuration is accepted, and handling ignores it.
     *
     * @param messages the bundle's new (non-replayed) messages
     * @param ledgerConfig this ledger's configuration
     * @param initialPeerConfigTimestamp the channel's stored {@code peer_config_timestamp}, or {@code null} if none is
     *     stored or the messages are checked against each other only
     * @param initialPeerThrottles the most recent advertisement, if any, including grandfathered values
     * @throws PreCheckException with {@code CLPR_BUNDLE_VERIFICATION_FAILED} if a control message is invalid
     */
    private static void validateControlMessages(
            @NonNull final List<ClprMessagePayload> messages,
            @NonNull final ClprLedgerConfiguration ledgerConfig,
            @Nullable final Timestamp initialPeerConfigTimestamp,
            @Nullable final ClprThrottles initialPeerThrottles)
            throws PreCheckException {
        var peerConfigTimestamp = initialPeerConfigTimestamp;
        var peerThrottles = initialPeerThrottles;
        for (final var payload : messages) {
            if (!payload.hasControl()) {
                continue;
            }
            final var control = payload.controlOrThrow();
            // Unknown control variants must reject the entire bundle (spec §1.3).
            validateTruePreCheck(control.hasConfigUpdate(), CLPR_BUNDLE_VERIFICATION_FAILED);
            final var peerConfig = control.configUpdateOrThrow().configuration();
            if (peerConfig == null) {
                continue;
            }
            validateTruePreCheck(
                    peerConfig.protocolVersion() == ledgerConfig.protocolVersion(), CLPR_BUNDLE_VERIFICATION_FAILED);
            final var peerTs = peerConfig.timestamp();
            validateTruePreCheck(
                    peerTs != null && peerTs.seconds() >= 0 && peerTs.nanos() >= 0 && peerTs.nanos() < 1_000_000_000,
                    CLPR_BUNDLE_VERIFICATION_FAILED);
            // Advance a local timestamp so multiple updates in one bundle must also be ordered.
            validateTruePreCheck(isTimestampBefore(peerConfigTimestamp, peerTs), CLPR_BUNDLE_VERIFICATION_FAILED);
            peerConfigTimestamp = peerTs;
            final var advertised = peerConfig.throttles();
            if (advertised != null) {
                validateTruePreCheck(
                        peerThrottles == null
                                || ClprThrottlesValidator.preserveAdvertisedLimits(advertised, peerThrottles)
                                        .equals(advertised),
                        CLPR_BUNDLE_VERIFICATION_FAILED);
                peerThrottles = advertised;
            }
        }
    }

    /**
     * Returns whether timestamp {@code a} is strictly before timestamp {@code b}. A {@code null} {@code a} means there
     * is no earlier timestamp, so it is before any non-null {@code b}; nothing is before a {@code null} {@code b}.
     *
     * @param a the earlier timestamp, or {@code null} if there is none
     * @param b the later timestamp, or {@code null}
     * @return {@code true} if {@code a} is strictly before {@code b}
     */
    public static boolean isTimestampBefore(@Nullable final Timestamp a, @Nullable final Timestamp b) {
        if (a == null || b == null) {
            return a == null && b != null;
        }
        if (a.seconds() != b.seconds()) {
            return a.seconds() < b.seconds();
        }
        return a.nanos() < b.nanos();
    }

    /**
     * Returns whether the peer's reported status, relative to this channel's status, is a state transition that counts
     * as bundle progress: the peer is shutting down while this channel is still {@code ACTIVE} or {@code PAUSED}; the
     * peer has drained or closed while this channel is {@code DRAINED}; or this channel is {@code CLOSING} and the
     * bundle completes its drain ({@link #completesDrain}).
     *
     * @param peerStatus the peer's status from the bundle metadata
     * @param channel this channel before the bundle is applied
     * @param newMessages the bundle's messages after the channel's received point
     * @return {@code true} if the transition counts as progress
     */
    public static boolean isStateTransitionProgress(
            @NonNull final ClprChannelStatus peerStatus,
            @NonNull final ClprChannel channel,
            @NonNull final List<ClprMessagePayload> newMessages) {
        final var localStatus = channel.status();
        if ((peerStatus == ClprChannelStatus.CLOSING
                        || peerStatus == ClprChannelStatus.DRAINED
                        || peerStatus == ClprChannelStatus.CLOSED)
                && (localStatus == ClprChannelStatus.ACTIVE || localStatus == ClprChannelStatus.PAUSED)) {
            return true;
        }
        if ((peerStatus == ClprChannelStatus.DRAINED || peerStatus == ClprChannelStatus.CLOSED)
                && localStatus == ClprChannelStatus.DRAINED) {
            return true;
        }
        return completesDrain(channel, newMessages);
    }

    /**
     * Returns whether a bundle can move a {@code CLOSING} channel to {@code DRAINED} (progress criterion 5b): once its
     * replies are handled, no outbound DATA message is left waiting for one. Each reply in the bundle completes one
     * queued DATA message, so this holds when the bundle carries at least as many replies as the channel has DATA
     * messages queued. Consensus handling still checks the queue itself before it changes the status.
     *
     * @param channel this channel before the bundle is applied
     * @param newMessages the bundle's messages after the channel's received point
     * @return whether the channel is {@code CLOSING} and the bundle leaves no DATA message unanswered
     */
    public static boolean completesDrain(
            @NonNull final ClprChannel channel, @NonNull final List<ClprMessagePayload> newMessages) {
        if (channel.status() != ClprChannelStatus.CLOSING) {
            return false;
        }
        final long replies =
                newMessages.stream().filter(ClprMessagePayload::hasMessageReply).count();
        return channel.queuedDataMessageCount() <= replies;
    }

    /**
     * Values computed by {@link #validate}, before any state change or application dispatch.
     *
     * @param content the verifier's attested bundle content
     * @param newMessages the bundle's messages after the replayed prefix, in order; empty for a bundle without queue
     *     metadata
     * @param receivedRunningHash the running hash after folding {@code newMessages} into the channel's received running
     *     hash; for a bundle without queue metadata, the channel's unchanged received running hash
     * @param hasStateProgress whether the bundle carries an anchor, manifest, or status update that can
     *     make progress without processing queued messages or acknowledgements
     * @param shouldUpdateManifest whether the bundle's endpoint manifest advances the channel's cached version and
     *     should be stored
     */
    public record ValidatedBundle(
            @NonNull ClprBundleContent content,
            @NonNull List<ClprMessagePayload> newMessages,
            @NonNull Bytes receivedRunningHash,
            boolean hasStateProgress,
            boolean shouldUpdateManifest) {
        public boolean hasProgressOtherThanAck() {
            return !newMessages.isEmpty() || hasStateProgress;
        }
    }
}
