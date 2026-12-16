// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.clpr.ClprSubmitBundleTransactionBody;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.info.CurrentPlatformStatus;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.workflows.clpr.ClprBundlePrevalidator.Prevalidation;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;
import org.hiero.consensus.model.status.PlatformStatus;

/**
 * Constructs and submits {@code ClprSubmitBundle} HAPI transactions from received
 * sync payloads. Used by both the sync initiator (ClprChannelManager) and the
 * sync responder (ClprSyncWorkflowImpl) to submit inbound bundles for consensus.
 *
 * <p>Submission goes through {@link AppContext.Gossip#submit(TransactionBody)} —
 * the same path used by {@code TssSubmissions} and {@code HintsSubmissions}. The
 * transaction is wrapped in a {@code SignedTransaction} with an empty
 * {@code SignatureMap}; identity is established by the event-level signature
 * applied when the platform gossips the consensus event. {@code ClprSubmitBundle}
 * must be present in {@code networkAdmin.nodeTransactionsAllowList} for this to
 * succeed (it is, by default).
 *
 * <p>Because this node pays for each submission, every bundle is first checked by
 * {@link ClprBundlePrevalidator} against this node's own state. A bundle that fails that check is dropped before
 * it is gossiped, so the node pays neither the transaction fee nor the endpoint misbehavior penalty for it. The
 * check cannot see other nodes' submissions still in flight, so a bundle that passes it can still be rejected at
 * consensus when another node's copy lands first. A bundle is submitted only when it also moves its channel forward:
 * <ol>
 *   <li>Exact replays are not verified again: for {@link ClprBundleReplayCache#REPLAY_MEMORY_DURATION} after a bundle
 *   is verified, the same bytes get the same answer, unless that outcome could change with a later state.</li>
 *   <li>The bundle must be aligned with this node's view of the channel, and advance it
 *   ({@link Prevalidation#advancesChannel()}). A bundle ahead of that view would fail at consensus unless a
 *   predecessor lands first, and its sender resends it from this node's next {@code received_message_id}.</li>
 *   <li>For {@code clpr.bundleSubmissionInFlightWindow} after a submission, a bundle for the same channel is
 *   submitted only if it goes beyond what this node's committed state and every submission still in flight carry
 *   together: a message delivered or acknowledged past all of them, or a change to the channel's state while none of
 *   them makes one. The hold ends sooner once committed state shows the submission landed: its messages and the
 *   acknowledgement consensus applies reached, and every trust anchor, manifest, status or configuration update it
 *   carried applied. A submission whose gossip fails holds nothing back.</li>
 *   <li>Nothing is submitted while the platform is {@code FREEZING}. Gossip stays available then, for the node
 *   transactions a freeze depends on; a bundle is not one of them. The status is checked again after verification,
 *   since a freeze can begin meanwhile.</li>
 * </ol>
 *
 * <p>The replay memory and the in-flight window are measured on a monotonic clock, so a step of the wall clock
 * neither stretches nor ends them. Only a transaction's valid start comes from the wall clock.
 */
@Singleton
public class ClprBundleSubmitter {
    private static final Logger logger = LogManager.getLogger(ClprBundleSubmitter.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    /** Most channels with submissions in flight; the least recently used is forgotten first, ending its hold. */
    @VisibleForTesting
    static final int MAX_TRACKED_CHANNELS = 1024;

    /** Most submissions in flight kept for one channel; the oldest is forgotten first, which only ends its hold. */
    @VisibleForTesting
    static final int MAX_IN_FLIGHT_PER_CHANNEL = 16;

    /** Rejections that a later state or configuration could turn into acceptance of the same bytes. */
    private static final Set<ResponseCodeEnum> RETRYABLE =
            EnumSet.of(BUSY, CLPR_QUEUE_FULL, CLPR_NOT_ENABLED, CLPR_CHANNEL_NOT_FOUND, CLPR_INVALID_CHANNEL_STATUS);

    /** Why a bundle was not submitted although it may be valid. */
    @VisibleForTesting
    enum Skip {
        /** The same bytes were verified recently, or are being verified now. */
        REPLAY,
        /** The bundle is ahead of this node's view of its channel. */
        AHEAD_OF_LOCAL_STATE,
        /** The bundle would leave its channel as it is, even if consensus accepted it. */
        NOT_ADVANCING,
        /** Submissions for the channel are in flight, and the bundle does not go beyond them. */
        IN_FLIGHT,
        /** The platform is freezing. */
        FREEZING
    }

    private final AppContext appContext;
    private final ConfigProvider configProvider;
    private final ClprBundlePrevalidator prevalidator;
    private final CurrentPlatformStatus platformStatus;
    /** The monotonic clock, in nanoseconds, for the replay memory and the in-flight window. */
    private final LongSupplier nanoTime;

    private final AtomicReference<Instant> lastUsedInstant = new AtomicReference<>(Instant.MIN);

    /** The bundles verified recently or being verified now, and the answers they got. */
    private final ClprBundleReplayCache replayCache = new ClprBundleReplayCache();

    /**
     * The submissions in flight for each channel, oldest first; guarded by the map. An entry is created with a
     * channel's first submission and removed once it holds none, so no channel keeps an empty one; a submission whose
     * window passed is dropped at its channel's next reservation. Access order (the third argument), so the eldest
     * entry is the least recently used channel.
     */
    private final LinkedHashMap<Bytes, ArrayDeque<InFlight>> inFlight = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<Bytes, ArrayDeque<InFlight>> eldest) {
            return size() > MAX_TRACKED_CHANNELS;
        }
    };

    private final Counter submissions;
    private final Map<Skip, Counter> skips = new EnumMap<>(Skip.class);
    private final RateLimitedLogger unavailableLog = summaryLog();
    private final RateLimitedLogger rejectionLog = summaryLog();
    private final RateLimitedLogger validationFailureLog = summaryLog();
    private final RateLimitedLogger submitFailureLog = summaryLog();

    @Inject
    public ClprBundleSubmitter(
            @NonNull final AppContext appContext,
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundlePrevalidator prevalidator,
            @NonNull final CurrentPlatformStatus platformStatus,
            @NonNull final Metrics metrics) {
        this(appContext, configProvider, prevalidator, platformStatus, metrics, System::nanoTime);
    }

    @VisibleForTesting
    ClprBundleSubmitter(
            @NonNull final AppContext appContext,
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundlePrevalidator prevalidator,
            @NonNull final CurrentPlatformStatus platformStatus,
            @NonNull final Metrics metrics,
            @NonNull final LongSupplier nanoTime) {
        this.appContext = requireNonNull(appContext);
        this.configProvider = requireNonNull(configProvider);
        this.prevalidator = requireNonNull(prevalidator);
        this.platformStatus = requireNonNull(platformStatus);
        this.nanoTime = requireNonNull(nanoTime);
        requireNonNull(metrics);
        submissions = metrics.getOrCreate(new Counter.Config("clpr", "bundleSubmissions")
                .withDescription("ClprSubmitBundle transactions this node submitted"));
        for (final var skip : Skip.values()) {
            skips.put(
                    skip,
                    metrics.getOrCreate(new Counter.Config(
                                    "clpr",
                                    "bundleSubmissionsSkipped_" + skip.name().toLowerCase(Locale.ROOT))
                            .withDescription("Received CLPR bundles not submitted for this reason")));
        }
    }

    /**
     * Prevalidates a received sync payload and, if it is worth submitting, submits it as a {@code ClprSubmitBundle}
     * HAPI transaction paid by this node.
     *
     * <p>Nothing is submitted when CLPR is disabled, the payload is empty or too large to verify, gossip is
     * unavailable, the platform is freezing, {@link ClprBundlePrevalidator#validate} rejects the bundle, or the bundle
     * would not move its channel forward. A bundle that needs no transaction on this sync counts as a successful
     * exchange: a verified bundle that returns {@code CLPR_NO_PROGRESS} or {@code CLPR_QUEUE_FULL}, a bundle ahead of
     * this node's view, one that does not go beyond the submissions in flight, and any bundle while the platform is
     * freezing. A replay of a recently verified bundle gets the answer the original got. Prevalidation fails closed: an
     * unexpected error while validating is reported as a failure, and nothing is submitted.
     *
     * @param payload the received sync payload from the peer
     * @return {@code true} if the bundle was submitted, or needs no transaction on this sync; {@code false} otherwise
     */
    public boolean submitBundle(@NonNull final ClprSyncPayload payload) {
        return submit(requireNonNull(payload), null);
    }

    /**
     * Same as {@link #submitBundle}, for a payload a caller delivered on an inbound sync stream: its local verification
     * is charged to the stream's permit, and is skipped, with nothing submitted, when the permit's budget is exhausted.
     *
     * @param payload the received sync payload from the peer
     * @param permit the inbound stream's permit
     * @return {@code true} if the bundle was submitted, or needs no transaction on this sync; {@code false} otherwise
     */
    public boolean submitInboundBundle(
            @NonNull final ClprSyncPayload payload, @NonNull final ClprInboundSyncLimits.Permit permit) {
        return submit(requireNonNull(payload), requireNonNull(permit));
    }

    private boolean submit(
            @NonNull final ClprSyncPayload payload, @Nullable final ClprInboundSyncLimits.Permit permit) {
        final var configuration = configProvider.getConfiguration();
        final var clprConfig = configuration.getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return false;
        }
        logger.debug(
                "[CLPR-SUBMIT] submitBundle enter conn={} bundleBytes={}",
                payload.channelId(),
                payload.bundlePayload().length());

        if (payload.bundlePayload().length() == 0) {
            logger.debug("[CLPR-SUBMIT] empty bundle; skipping conn={}", payload.channelId());
            return false;
        }

        if (!appContext.gossip().isAvailable()) {
            logger.debug("[CLPR-SUBMIT] gossip not available; skipping conn={}", payload.channelId());
            unavailableLog.warn(CLPR, "Gossip not available, skipping bundle submission");
            return false;
        }
        if (platformStatus.get() == PlatformStatus.FREEZING) {
            // Not the sender's fault, so the exchange still counts as a success.
            skip(Skip.FREEZING, payload);
            return true;
        }

        // Checked before the payload is hashed for the replay cache, so a payload too large to verify is never hashed
        if (!prevalidator.payloadFitsCallData(payload, configuration)) {
            return onRejection(payload, CLPR_BUNDLE_VERIFICATION_FAILED);
        }
        final var digest = ClprBundleReplayCache.digestOf(payload);
        final long now = nanoTime.getAsLong();
        final var recent = replayCache.getOrClaimVerification(digest, now);
        if (recent != null) {
            skip(Skip.REPLAY, payload);
            return recent.outcome();
        }
        Outcome outcome = null;
        try {
            outcome = verifyAndSubmit(payload, configuration, clprConfig, permit, now);
            return outcome.result();
        } finally {
            // Only an answer the same bytes would get again is reused; anything else is verified again next time.
            if (outcome != null && outcome.repeatable()) {
                replayCache.remember(digest, outcome.result(), now);
            } else {
                replayCache.forget(digest);
            }
        }
    }

    /** What a submission attempt returned, and whether the same bytes would get the same answer again. */
    private record Outcome(boolean result, boolean repeatable) {}

    @NonNull
    private Outcome verifyAndSubmit(
            @NonNull final ClprSyncPayload payload,
            @NonNull final Configuration configuration,
            @NonNull final ClprConfig clprConfig,
            @Nullable final ClprInboundSyncLimits.Permit permit,
            final long now) {
        final Prevalidation result;
        try {
            result = prevalidator.validate(payload, configuration, permit);
        } catch (final PreCheckException e) {
            final var status = e.responseCode();
            return new Outcome(onRejection(payload, status), !RETRYABLE.contains(status));
        } catch (final RuntimeException e) {
            // Verification must fail closed: no node-paid transaction when local validation is unavailable.
            logger.debug("[CLPR-SUBMIT] could not validate inbound bundle conn={}", payload.channelId(), e);
            validationFailureLog.warn(
                    CLPR, "Could not validate inbound CLPR bundles (latest conn={})", payload.channelId(), e);
            return new Outcome(false, false);
        }
        if (result.aligned() == null) {
            // Not repeatable: once a predecessor lands, the same bytes may continue the channel.
            skip(Skip.AHEAD_OF_LOCAL_STATE, payload);
            return new Outcome(true, false);
        }
        if (!result.advancesChannel()) {
            skip(Skip.NOT_ADVANCING, payload);
            return new Outcome(true, true);
        }
        if (platformStatus.get() == PlatformStatus.FREEZING) {
            // A freeze can begin while the bundle is verified. Not repeatable, like any state-dependent skip.
            skip(Skip.FREEZING, payload);
            return new Outcome(true, false);
        }
        final var submission =
                reserveInFlight(payload.channelId(), Progress.of(result), result.channel(), now, clprConfig);
        if (submission == null) {
            // Not repeatable: if a submission in flight fails, the same bytes may be needed.
            skip(Skip.IN_FLIGHT, payload);
            return new Outcome(true, false);
        }
        final var submitted = gossip(payload, configuration, clprConfig);
        if (!submitted) {
            cancelInFlight(payload.channelId(), submission);
        }
        return new Outcome(submitted, submitted);
    }

    /** Reports a bundle that validation rejected, and whether the exchange still counts as a success. */
    private boolean onRejection(@NonNull final ClprSyncPayload payload, @NonNull final ResponseCodeEnum status) {
        return switch (status) {
            case CLPR_NO_PROGRESS -> {
                // Peer delivery follows committed receive IDs.
                skip(Skip.NOT_ADVANCING, payload);
                yield true;
            }
            case CLPR_QUEUE_FULL -> {
                // A full queue can be retried on the next sync.
                logger.debug("[CLPR-SUBMIT] skipped inbound bundle conn={} status={}", payload.channelId(), status);
                yield true;
            }
            case BUSY -> {
                // ClprInboundSyncLimits already reported the exhausted verification budget; the peer's next sync
                // delivers the bundle again from the same receive position.
                logger.debug("[CLPR-SUBMIT] skipped inbound bundle conn={} status={}", payload.channelId(), status);
                yield false;
            }
            default -> {
                logger.debug(
                        "[CLPR-SUBMIT] rejected inbound bundle before submission conn={} status={}",
                        payload.channelId(),
                        status);
                rejectionLog.warn(
                        CLPR,
                        "Rejected inbound CLPR bundles before submission (latest conn={} status={})",
                        payload.channelId(),
                        status);
                yield false;
            }
        };
    }

    /** Builds this node's {@code ClprSubmitBundle} transaction for {@code payload} and gossips it. */
    private boolean gossip(
            @NonNull final ClprSyncPayload payload,
            @NonNull final Configuration configuration,
            @NonNull final ClprConfig clprConfig) {
        final var selfNode = appContext.selfNodeInfoSupplier().get();
        final var selfAccountId = selfNode.accountId();
        // Guarantee strictly monotonic valid-start timestamps: if the wall clock hasn't
        // advanced past the last-used instant (same nanosecond on fast hardware, or a
        // backward clock step), nudge by 1 ns so no two submissions share a TransactionID.
        final Instant now = lastUsedInstant.updateAndGet(last -> {
            final Instant candidate = appContext.instantSource().instant();
            return candidate.isAfter(last) ? candidate : last.plusNanos(1);
        });
        final var hederaConfig = configuration.getConfigData(HederaConfig.class);
        final var validDuration = new com.hedera.hapi.node.base.Duration(hederaConfig.transactionMaxValidDuration());

        final var clprOp = ClprSubmitBundleTransactionBody.newBuilder()
                .channelId(payload.channelId())
                .bundlePayload(payload.bundlePayload())
                .endpointNodeId(selfNode.nodeId())
                .build();

        final var txBody = TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder()
                        .accountID(selfAccountId)
                        .transactionValidStart(Timestamp.newBuilder()
                                .seconds(now.getEpochSecond())
                                .nanos(now.getNano())
                                .build())
                        .nonce(0)
                        .build())
                .nodeAccountID(selfAccountId)
                .transactionFee(clprConfig.nodeSubmitBundleMaxFee())
                .transactionValidDuration(validDuration)
                .clprSubmitBundle(clprOp)
                .build();

        try {
            logger.debug(
                    "[CLPR-SUBMIT] gossip submit attempt conn={} endpointNode={} payer={} validStart={} "
                            + "bundleBytes={}",
                    payload.channelId(),
                    selfNode.nodeId(),
                    selfAccountId,
                    txBody.transactionIDOrThrow().transactionValidStart(),
                    payload.bundlePayload().length());
            appContext.gossip().submit(txBody);
            submissions.increment();
            logger.debug(
                    "[CLPR-SUBMIT] gossip submit accepted conn={} endpointNode={} payer={} bundleBytes={}",
                    payload.channelId(),
                    selfNode.nodeId(),
                    selfAccountId,
                    payload.bundlePayload().length());
            return true;
        } catch (final IllegalArgumentException e) {
            // Hedera.submit translates allowList rejection / unknown functionality
            // / duplicate-transaction into IllegalArgumentException. Treat as a
            // soft failure — the orchestrator will retry on its next sync tick.
            submitFailureLog.warn(
                    CLPR, "[ClprSubmit] FAILED ClprSubmitBundle for conn={}: {}", payload.channelId(), e.getMessage());
            return false;
        } catch (final IllegalStateException e) {
            // Platform not active or other transient state issue.
            submitFailureLog.warn(
                    CLPR,
                    "[ClprSubmit] could not submit ClprSubmitBundle for conn={} (transient): {}",
                    payload.channelId(),
                    e.getMessage());
            return false;
        }
    }

    /**
     * Records a submission of {@code progress} for {@code channelId}, unless it does not go beyond what
     * {@code channel}, this node's committed view of the channel, and the submissions in flight for the channel carry
     * together. A submission is no longer in flight once its window passes, once its gossip fails, or once
     * {@code channel} shows that it landed. A channel's entry is created with its first reservation, and removed
     * once pruning or a failed gossip leaves it empty.
     *
     * @param now the monotonic clock's reading, in nanoseconds; readings are compared only by their difference
     * @return the submission now in flight, or {@code null} if the bundle should wait
     */
    @Nullable
    private InFlight reserveInFlight(
            @NonNull final Bytes channelId,
            @NonNull final Progress progress,
            @NonNull final ClprChannel channel,
            final long now,
            @NonNull final ClprConfig clprConfig) {
        synchronized (inFlight) {
            var held = inFlight.get(channelId);
            if (held != null) {
                held.removeIf(f -> now - f.until() >= 0 || f.progress().landedIn(channel));
            }
            // What committed state and every submission in flight carry together, in whatever order they land. A
            // submission checked against older state adds nothing that committed state already shows.
            long receivedThrough = channel.receivedMessageId();
            long ackedThrough = channel.ackedMessageId();
            boolean stateProgress = false;
            if (held != null) {
                for (final var submission : held) {
                    receivedThrough =
                            Math.max(receivedThrough, submission.progress().receivedThrough());
                    ackedThrough = Math.max(ackedThrough, submission.progress().ackedThrough());
                    stateProgress |= submission.progress().stateProgress();
                }
            }
            if (!progress.goesBeyond(receivedThrough, ackedThrough, stateProgress)) {
                if (held != null && held.isEmpty()) {
                    inFlight.remove(channelId);
                }
                return null;
            }
            if (held == null) {
                held = new ArrayDeque<>();
                inFlight.put(channelId, held);
            } else if (held.size() == MAX_IN_FLIGHT_PER_CHANNEL) {
                held.removeFirst();
            }
            // The configuration bounds the window by Long.MAX_VALUE nanoseconds, so the difference stays exact
            final var mine = new InFlight(
                    progress, now + clprConfig.bundleSubmissionInFlightWindow().toNanos());
            held.addLast(mine);
            return mine;
        }
    }

    /** How many channels have an entry for submissions in flight. */
    @VisibleForTesting
    int channelsWithSubmissionsInFlight() {
        synchronized (inFlight) {
            return inFlight.size();
        }
    }

    /** Forgets a submission whose gossip failed, so it holds nothing back, even if a later one went beyond it. */
    private void cancelInFlight(@NonNull final Bytes channelId, @NonNull final InFlight submission) {
        synchronized (inFlight) {
            final var held = inFlight.get(channelId);
            // By identity: two submissions can carry equal progress and windows.
            if (held != null && held.removeIf(f -> f == submission) && held.isEmpty()) {
                inFlight.remove(channelId);
            }
        }
    }

    private void skip(@NonNull final Skip skip, @NonNull final ClprSyncPayload payload) {
        skips.get(skip).increment();
        logger.debug("[CLPR-SUBMIT] not submitting bundle conn={} reason={}", payload.channelId(), skip);
    }

    @NonNull
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    /**
     * Where a submitted bundle would bring its channel: through which message it delivers, through which of this
     * ledger's messages it acknowledges, and which other changes it makes. Each change is kept on its own, as what
     * committed state will show once it applies, so a submission lands only once all of them have.
     *
     * @param receivedThrough the last message the bundle delivers
     * @param ackedThrough the last of this ledger's messages acknowledged once the bundle applies; the channel's own
     *     while the bundle's acknowledgement waits for a reply ({@link Prevalidation#acknowledgedThrough()})
     * @param stateProgress whether the bundle changes the channel other than through message ids
     * @param trustAnchorId the id of the trust anchor the bundle installs, or {@code null}
     * @param manifestVersion the version of the endpoint manifest the bundle installs, or {@code 0}
     * @param resumes whether the bundle resumes a {@code PAUSED} channel, as every bundle consensus accepts for one does
     * @param closesFrom the status a closing transition the bundle makes starts from, or {@code null}
     * @param configTimestamp the timestamp of this ledger's configuration that consensus sends to the peer when it
     *     applies the bundle ({@link Prevalidation#pendingConfigTimestamp()}), or {@code null}
     */
    @VisibleForTesting
    record Progress(
            long receivedThrough,
            long ackedThrough,
            boolean stateProgress,
            @Nullable Bytes trustAnchorId,
            long manifestVersion,
            boolean resumes,
            @Nullable ClprChannelStatus closesFrom,
            @Nullable Timestamp configTimestamp) {
        @NonNull
        static Progress of(@NonNull final Prevalidation result) {
            final var aligned = requireNonNull(result.aligned());
            final var channel = result.channel();
            final var content = aligned.content();
            final var trustAnchorId = content.newTrustAnchor().length() > 0
                            && !content.newTrustAnchorId().equals(channel.trustAnchorId())
                    ? content.newTrustAnchorId()
                    : null;
            final long manifestVersion = aligned.shouldUpdateManifest()
                    ? requireNonNull(content.newEndpointManifest()).version()
                    : 0L;
            final var metadata = content.metadata();
            if (metadata == null) {
                return new Progress(
                        channel.receivedMessageId(),
                        channel.ackedMessageId(),
                        true,
                        trustAnchorId,
                        manifestVersion,
                        false,
                        null,
                        null);
            }
            final var status = channel.status();
            final boolean resumes = status == ClprChannelStatus.PAUSED;
            final var closesFrom =
                    ClprBundleValidator.isStateTransitionProgress(metadata.status(), status) ? status : null;
            final var configTimestamp = result.pendingConfigTimestamp();
            return new Progress(
                    metadata.nextMessageId() - 1,
                    result.acknowledgedThrough(),
                    aligned.hasStateProgress() || resumes || configTimestamp != null,
                    trustAnchorId,
                    manifestVersion,
                    resumes,
                    closesFrom,
                    configTimestamp);
        }

        /**
         * Whether a submission of this progress would add to what committed state and the submissions in flight for
         * its channel carry together: a message delivered past {@code receivedThrough}, one of this ledger's messages
         * acknowledged past {@code ackedThrough}, or a change to the channel's state while none of them makes one.
         * Changes to the channel's state are not told apart, so one waits while another is in flight.
         *
         * @param receivedThrough the last message committed state or any submission in flight delivers
         * @param ackedThrough the last of this ledger's messages committed state or any submission in flight
         *     acknowledges
         * @param stateProgress whether any submission in flight changes the channel other than through message ids
         * @return whether a submission of this progress goes beyond them
         */
        boolean goesBeyond(final long receivedThrough, final long ackedThrough, final boolean stateProgress) {
            return this.receivedThrough > receivedThrough
                    || this.ackedThrough > ackedThrough
                    || (this.stateProgress && !stateProgress);
        }

        /**
         * Whether {@code channel}, read from committed state, shows everything a submission of this progress applies:
         * its messages and acknowledgement, and every trust anchor, manifest, status or configuration update it
         * carries. If so, the submission has landed, or other submissions applied the same, and it need not hold
         * anything back. A read older than the submission's own cannot show this unless a trust anchor or manifest
         * went back to an earlier value, or the read predates the pause a resuming submission ends, since message ids
         * and the configuration timestamp last sent on a channel only grow, and a channel never leaves the closing
         * statuses.
         */
        boolean landedIn(@NonNull final ClprChannel channel) {
            if (channel.receivedMessageId() < receivedThrough || channel.ackedMessageId() < ackedThrough) {
                return false;
            }
            if (stateProgress
                    && trustAnchorId == null
                    && manifestVersion == 0L
                    && !resumes
                    && closesFrom == null
                    && configTimestamp == null) {
                // Committed state would not show this change.
                return false;
            }
            return (trustAnchorId == null || trustAnchorId.equals(channel.trustAnchorId()))
                    && (manifestVersion == 0L || channel.endpointManifestVersion() >= manifestVersion)
                    && (!resumes || channel.status() != ClprChannelStatus.PAUSED)
                    && (closesFrom == null || closedPast(closesFrom, channel.status()))
                    && (configTimestamp == null
                            || !ClprBundleValidator.isTimestampBefore(channel.lastConfigTimestamp(), configTimestamp));
        }

        /** Whether {@code status} is a closing status that comes after {@code before}. */
        private static boolean closedPast(
                @NonNull final ClprChannelStatus before, @NonNull final ClprChannelStatus status) {
            return status.protoOrdinal() >= ClprChannelStatus.CLOSING.protoOrdinal()
                    && status.protoOrdinal() > before.protoOrdinal();
        }
    }

    /**
     * A submission in flight, and until when later bundles for its channel must go beyond it to be submitted.
     *
     * @param progress what the submission carries
     * @param until the monotonic clock's reading, in nanoseconds, at which the submission stops holding anything back
     */
    private record InFlight(@NonNull Progress progress, long until) {}
}
