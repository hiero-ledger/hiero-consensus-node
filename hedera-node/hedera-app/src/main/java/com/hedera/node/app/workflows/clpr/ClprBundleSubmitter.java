// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.base.Duration;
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
import com.hedera.node.app.spi.info.NetworkInfo;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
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
 *   <li>Exact replays are not verified again: for {@link #REPLAY_MEMORY} after a bundle is verified, the same bytes
 *   get the same answer, unless that outcome could change with a later state.</li>
 *   <li>The bundle must be aligned with this node's view of the channel, and advance it
 *   ({@link Prevalidation#advancesChannel()}). A bundle ahead of that view would fail at consensus unless a
 *   predecessor lands first, and its sender resends it from this node's next {@code received_message_id}.</li>
 *   <li>For {@code clpr.bundleSubmissionInFlightWindow} after a submission, a bundle for the same channel is
 *   submitted only if it goes beyond what this node's committed state and every submission still in flight carry
 *   together: a message delivered or acknowledged past all of them, or a change to the channel's state while none of
 *   them makes one. The hold ends sooner once committed state shows the submission landed: its messages and the
 *   acknowledgement consensus applies reached, and every trust anchor, manifest or status change it carried applied.
 *   A submission whose gossip fails holds nothing back.</li>
 *   <li>Nothing is submitted while the platform is {@code FREEZING}. Gossip stays available then, for the node
 *   transactions a freeze depends on; a bundle is not one of them. The status is checked again after verification,
 *   since a freeze can begin meanwhile.</li>
 *   <li>The nodes of the network take turns submitting a bundle ({@link ClprSubmissionStagger}). The node of rank
 *   {@code r} for the bundle waits {@code r x clpr.bundleSubmissionStaggerStep}, at most
 *   {@code clpr.bundleSubmissionStaggerMax}; rank {@code 0} does not wait. The checks above run before the wait, on
 *   the caller's thread, and the bundle's submission in flight starts holding back its channel then. Only the gossip
 *   waits, on a timer. When this node's turn comes, the bundle is submitted only if the channel, read again from the
 *   working state, does not show its effect yet, and it still goes beyond every submission for the channel this node
 *   has gossiped meanwhile; the checks of CLPR being enabled, gossip being available and the platform not freezing
 *   are repeated too. So normally one node pays for each bundle, and the next node takes over when the copy of the
 *   one before it has not landed by its turn. At most {@link #MAX_DEFERRED} bundles wait at once; a bundle beyond
 *   that is not submitted on this sync.</li>
 * </ol>
 */
@Singleton
public class ClprBundleSubmitter {
    private static final Logger logger = LogManager.getLogger(ClprBundleSubmitter.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final java.time.Duration SUMMARY_PERIOD = java.time.Duration.ofMinutes(1);

    /** How long the digest of a verified bundle is remembered, so the same bytes are not verified again. */
    @VisibleForTesting
    static final java.time.Duration REPLAY_MEMORY = java.time.Duration.ofMinutes(1);

    /** Most digests remembered, and most channels with a submission in flight; the least recent are dropped. */
    @VisibleForTesting
    static final int MAX_TRACKED = 1024;

    /** Most submissions in flight kept for one channel; the oldest is forgotten first, which only ends its hold. */
    @VisibleForTesting
    static final int MAX_IN_FLIGHT_PER_CHANNEL = 16;

    /** Most bundles waiting for this node's turn at once, across channels; each holds its payload until then. */
    @VisibleForTesting
    static final int MAX_DEFERRED = 64;

    /** How long the timer thread waits for a new turn to wait for before it exits. */
    private static final java.time.Duration IDLE_TIMER_KEEP_ALIVE = java.time.Duration.ofMinutes(1);

    /** Rejections that a later state, configuration or budget could turn into acceptance of the same bytes. */
    private static final Set<ResponseCodeEnum> RETRYABLE =
            EnumSet.of(BUSY, CLPR_QUEUE_FULL, CLPR_NOT_ENABLED, CLPR_CHANNEL_NOT_FOUND, CLPR_INVALID_CHANNEL_STATUS);

    /** Why a bundle was not submitted although it may be valid. */
    @VisibleForTesting
    enum Skip {
        /** The same bytes were verified recently, or are being verified now. */
        REPLAY,
        /** The bundle is ahead of this node's view of its channel. */
        AHEAD_OF_LOCAL_STATE,
        /** The bundle would change nothing at consensus. */
        NOT_ADVANCING,
        /** Submissions for the channel are in flight, and the bundle does not go beyond them. */
        IN_FLIGHT,
        /** The platform is freezing. */
        FREEZING,
        /** While this node waited for its turn, committed state came to show everything the bundle applies. */
        SUPERSEDED,
        /** The bundle should wait for this node's turn, but {@link #MAX_DEFERRED} bundles are waiting already. */
        TOO_MANY_DEFERRED
    }

    private final AppContext appContext;
    private final ConfigProvider configProvider;
    private final ClprBundlePrevalidator prevalidator;
    private final CurrentPlatformStatus platformStatus;
    private final NetworkInfo networkInfo;
    private final ScheduledExecutorService timer;
    private final AtomicReference<Instant> lastUsedInstant = new AtomicReference<>(Instant.MIN);

    /** Room for bundles waiting for this node's turn. */
    private final Semaphore deferrals = new Semaphore(MAX_DEFERRED);

    /**
     * The submissions in flight still waiting for this node's turn, by identity; guarded by {@link #inFlight}. They
     * hold back bundles that do not go beyond them, but a waiting submission does not count against another one when
     * that one's turn comes, since it may yet stand down.
     */
    private final Set<InFlight> waitingTurns = Collections.newSetFromMap(new IdentityHashMap<>());

    /** Digests of bundles verified recently or being verified now, with their outcomes; guarded by itself. */
    private final LinkedHashMap<Bytes, Recent> recentDigests = boundedMap();

    /** The submissions in flight for each channel, oldest first; guarded by the map. */
    private final LinkedHashMap<Bytes, ArrayDeque<InFlight>> inFlight = boundedMap();

    private final Counter submissions;
    private final Counter deferredSubmissions;
    private final Counter takeovers;
    private final Map<Skip, Counter> skips = new EnumMap<>(Skip.class);
    private final RateLimitedLogger unavailableLog = summaryLog();
    private final RateLimitedLogger rejectionLog = summaryLog();
    private final RateLimitedLogger validationFailureLog = summaryLog();
    private final RateLimitedLogger submitFailureLog = summaryLog();
    private final RateLimitedLogger supersededLog = summaryLog();
    private final RateLimitedLogger takeoverLog = summaryLog();
    private final RateLimitedLogger turnFailureLog = summaryLog();

    /**
     * Creates the submitter with its own timer for bundles waiting for this node's turn, whose one thread is a daemon
     * that exits when no bundle has waited for a minute.
     *
     * @param appContext supplies gossip, the clock and this node's identity
     * @param configProvider supplies the CLPR configuration
     * @param prevalidator checks bundles against this node's working state
     * @param platformStatus the platform's status
     * @param networkInfo supplies the roster the nodes take turns in
     * @param metrics where the submission counters are created
     */
    @Inject
    public ClprBundleSubmitter(
            @NonNull final AppContext appContext,
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundlePrevalidator prevalidator,
            @NonNull final CurrentPlatformStatus platformStatus,
            @NonNull final NetworkInfo networkInfo,
            @NonNull final Metrics metrics) {
        this(
                appContext,
                configProvider,
                prevalidator,
                platformStatus,
                networkInfo,
                metrics,
                newTimer(IDLE_TIMER_KEEP_ALIVE));
    }

    @VisibleForTesting
    ClprBundleSubmitter(
            @NonNull final AppContext appContext,
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundlePrevalidator prevalidator,
            @NonNull final CurrentPlatformStatus platformStatus,
            @NonNull final NetworkInfo networkInfo,
            @NonNull final Metrics metrics,
            @NonNull final ScheduledExecutorService timer) {
        this.appContext = requireNonNull(appContext);
        this.configProvider = requireNonNull(configProvider);
        this.prevalidator = requireNonNull(prevalidator);
        this.platformStatus = requireNonNull(platformStatus);
        this.networkInfo = requireNonNull(networkInfo);
        this.timer = requireNonNull(timer);
        requireNonNull(metrics);
        submissions = metrics.getOrCreate(new Counter.Config("clpr", "bundleSubmissions")
                .withDescription("ClprSubmitBundle transactions this node submitted"));
        deferredSubmissions = metrics.getOrCreate(new Counter.Config("clpr", "bundleSubmissionsDeferred")
                .withDescription("Received CLPR bundles that waited for this node's turn to submit them"));
        takeovers = metrics.getOrCreate(new Counter.Config("clpr", "bundleSubmissionsTakenOver")
                .withDescription("ClprSubmitBundle transactions this node submitted after waiting for its turn, as "
                        + "no copy of the bundle had landed"));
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
     * Prevalidates a sync payload this node fetched from a peer and, if it is worth submitting, submits it as a
     * {@code ClprSubmitBundle} HAPI transaction paid by this node.
     *
     * <p>Nothing is submitted when CLPR is disabled, the payload is empty, gossip is unavailable, the platform is
     * freezing, {@link ClprBundlePrevalidator#validate} rejects the bundle, or the bundle would not move its channel
     * forward. A bundle that needs no transaction on this sync counts as a successful exchange: a verified bundle that
     * returns {@code CLPR_NO_PROGRESS} or {@code CLPR_QUEUE_FULL}, a bundle ahead of this node's view, one that does
     * not go beyond the submissions in flight, any bundle while the platform is freezing, a bundle that waits for this
     * node's turn, and one that should wait while too many bundles wait already. Whether a waiting bundle is submitted
     * is decided when the turn comes, after this method returns. A replay of a recently verified bundle gets the answer
     * the original got. Prevalidation fails closed: an unexpected error while validating is reported as a failure, and
     * nothing is submitted.
     *
     * @param payload the received sync payload from the peer
     * @return {@code true} if the bundle was submitted, waits for this node's turn, or needs no transaction on this
     *     sync; {@code false} otherwise
     */
    public boolean submitBundle(@NonNull final ClprSyncPayload payload) {
        return submit(requireNonNull(payload), null);
    }

    /**
     * Same as {@link #submitBundle}, for a payload a caller delivered on an inbound sync stream: its local verification
     * is charged to the stream's permit, and is skipped when the permit's budget is exhausted.
     *
     * @param payload the received sync payload from the peer
     * @param permit the inbound stream's permit
     * @return {@code true} if the bundle was submitted, waits for this node's turn, or needs no transaction on this
     *     sync; {@code false} otherwise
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

        final var digest = digestOf(payload);
        final var now = appContext.instantSource().instant();
        final var recent = claim(digest, now);
        if (recent != null) {
            skip(Skip.REPLAY, payload);
            return recent.outcome();
        }
        Outcome outcome = null;
        try {
            outcome = verifyAndSubmit(payload, configuration, clprConfig, permit, digest, now);
            return outcome.result();
        } finally {
            settle(digest, outcome, now);
            // Only once the outcome is remembered, so a turn that stands down cannot be overwritten by it.
            if (outcome != null && outcome.turn() != null) {
                awaitTurn(outcome.turn());
            }
        }
    }

    /**
     * What a submission attempt returned, whether the same bytes would get the same answer again, and the turn the
     * bundle waits for, if it does.
     */
    private record Outcome(
            boolean result, boolean repeatable, @Nullable Turn turn) {
        Outcome(final boolean result, final boolean repeatable) {
            this(result, repeatable, null);
        }
    }

    /**
     * A verified bundle waiting for this node's turn to submit it.
     *
     * @param payload the bundle
     * @param digest the bundle's digest, as remembered while it waits
     * @param submission its submission in flight, which holds back its channel while it waits
     * @param delay how long it waits
     */
    private record Turn(
            @NonNull ClprSyncPayload payload,
            @NonNull Bytes digest,
            @NonNull InFlight submission,
            @NonNull java.time.Duration delay) {}

    @NonNull
    private Outcome verifyAndSubmit(
            @NonNull final ClprSyncPayload payload,
            @NonNull final Configuration configuration,
            @NonNull final ClprConfig clprConfig,
            @Nullable final ClprInboundSyncLimits.Permit permit,
            @NonNull final Bytes digest,
            @NonNull final Instant now) {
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
        final var delay = turnDelay(digest, clprConfig);
        final boolean waits = delay.isPositive();
        if (waits && !deferrals.tryAcquire()) {
            // Not repeatable: a later sync may find room. Submitting at once instead would defeat the stagger.
            skip(Skip.TOO_MANY_DEFERRED, payload);
            return new Outcome(true, false);
        }
        final var submission =
                reserveInFlight(payload.channelId(), Progress.of(result), result.channel(), now, delay, clprConfig);
        if (submission == null) {
            if (waits) {
                deferrals.release();
            }
            // Not repeatable: if a submission in flight fails, the same bytes may be needed.
            skip(Skip.IN_FLIGHT, payload);
            return new Outcome(true, false);
        }
        if (waits) {
            // Repeatable while the bundle waits: the same bytes neither wait again nor are verified again.
            return new Outcome(true, true, new Turn(payload, digest, submission, delay));
        }
        final var submitted = gossip(payload, configuration, clprConfig);
        if (!submitted) {
            cancelInFlight(payload.channelId(), submission);
        }
        return new Outcome(submitted, submitted);
    }

    /** Reports a bundle that validation rejected, and whether the exchange still counts as a success. */
    private boolean onRejection(@NonNull final ClprSyncPayload payload, @NonNull final ResponseCodeEnum status) {
        if (status == CLPR_NO_PROGRESS) {
            // Peer delivery follows committed receive IDs.
            skip(Skip.NOT_ADVANCING, payload);
            return true;
        }
        if (status == CLPR_QUEUE_FULL) {
            // A full queue can be retried on the next sync.
            logger.debug("[CLPR-SUBMIT] skipped inbound bundle conn={} status={}", payload.channelId(), status);
            return true;
        }
        logger.debug(
                "[CLPR-SUBMIT] rejected inbound bundle before submission conn={} status={}",
                payload.channelId(),
                status);
        if (status != BUSY) {
            // An exhausted verification budget is already reported by ClprInboundSyncLimits.
            rejectionLog.warn(
                    CLPR,
                    "Rejected inbound CLPR bundles before submission (latest conn={} status={})",
                    payload.channelId(),
                    status);
        }
        return false;
    }

    /** How long this node waits for its turn to submit the bundle with digest {@code digest}. */
    @NonNull
    private java.time.Duration turnDelay(@NonNull final Bytes digest, @NonNull final ClprConfig clprConfig) {
        final var step = clprConfig.bundleSubmissionStaggerStep();
        final var max = clprConfig.bundleSubmissionStaggerMax();
        if (!step.isPositive() || !max.isPositive()) {
            return java.time.Duration.ZERO;
        }
        final long selfNodeId = appContext.selfNodeInfoSupplier().get().nodeId();
        return ClprSubmissionStagger.delay(selfNodeId, networkInfo.addressBook(), digest, step, max);
    }

    /** Schedules {@code turn} on the timer, or stands it down if the timer refuses it. */
    private void awaitTurn(@NonNull final Turn turn) {
        try {
            timer.schedule(() -> takeTurn(turn), turn.delay().toNanos(), TimeUnit.NANOSECONDS);
        } catch (final RuntimeException e) {
            turnFailureLog.warn(
                    CLPR,
                    "Could not schedule a CLPR bundle submission for this node's turn (latest conn={})",
                    turn.payload().channelId(),
                    e);
            standDown(turn, false);
            return;
        }
        deferredSubmissions.increment();
        logger.debug(
                "[CLPR-SUBMIT] waiting {} for this node's turn to submit bundle conn={}",
                turn.delay(),
                turn.payload().channelId());
    }

    /**
     * Runs on the timer when this node's turn to submit a bundle comes. Repeats the checks of CLPR being enabled,
     * gossip being available and the platform not freezing; reads the bundle's channel again from the working state;
     * and gossips the bundle unless the channel is gone or inadmissible, the channel shows everything the bundle
     * applies, or a submission this node has gossiped meanwhile carries it. Never throws.
     */
    private void takeTurn(@NonNull final Turn turn) {
        final var payload = turn.payload();
        boolean submitted = false;
        boolean repeatable = false;
        try {
            final var configuration = configProvider.getConfiguration();
            final var clprConfig = configuration.getConfigData(ClprConfig.class);
            if (!clprConfig.enabled()) {
                logger.debug(
                        "[CLPR-SUBMIT] CLPR disabled before this node's turn; not submitting conn={}",
                        payload.channelId());
                return;
            }
            if (!appContext.gossip().isAvailable()) {
                logger.debug(
                        "[CLPR-SUBMIT] gossip not available at this node's turn; skipping conn={}",
                        payload.channelId());
                unavailableLog.warn(CLPR, "Gossip not available, skipping bundle submission");
                return;
            }
            if (platformStatus.get() == PlatformStatus.FREEZING) {
                skip(Skip.FREEZING, payload);
                return;
            }
            final var channel = prevalidator.currentChannel(payload.channelId());
            if (channel == null) {
                onRejection(payload, CLPR_CHANNEL_NOT_FOUND);
                return;
            }
            if (channel.status() == ClprChannelStatus.CLOSED || channel.status() == ClprChannelStatus.PENDING) {
                onRejection(payload, CLPR_INVALID_CHANNEL_STATUS);
                return;
            }
            if (turn.submission().progress().landedIn(channel)) {
                // Repeatable: the same bytes would now be skipped as not advancing the channel.
                repeatable = true;
                skip(Skip.SUPERSEDED, payload);
                supersededLog.info(
                        CLPR,
                        "Did not submit CLPR bundles that another submission delivered before this node's turn "
                                + "(latest conn={})",
                        payload.channelId());
                return;
            }
            final var now = appContext.instantSource().instant();
            if (!goesBeyondGossiped(payload.channelId(), turn.submission(), channel, now)) {
                // Not repeatable, as at verification: if the submission it waits for fails, the same bytes may be
                // needed.
                skip(Skip.IN_FLIGHT, payload);
                return;
            }
            submitted = gossip(payload, configuration, clprConfig);
            if (submitted) {
                takeovers.increment();
                takeoverLog.info(
                        CLPR,
                        "Submitted CLPR bundles that no other submission had delivered by this node's turn "
                                + "(latest conn={} waited={})",
                        payload.channelId(),
                        turn.delay());
            }
        } catch (final RuntimeException e) {
            turnFailureLog.warn(
                    CLPR,
                    "Could not submit a CLPR bundle at this node's turn (latest conn={})",
                    payload.channelId(),
                    e);
        } finally {
            if (submitted) {
                deferrals.release();
            } else {
                standDown(turn, repeatable);
            }
        }
    }

    /**
     * Ends a turn without a submission: forgets the bundle's submission in flight and, unless the same bytes would be
     * skipped again, its digest, so a later sync can submit them.
     */
    private void standDown(@NonNull final Turn turn, final boolean repeatable) {
        try {
            cancelInFlight(turn.payload().channelId(), turn.submission());
            if (!repeatable) {
                forget(turn.digest());
            }
        } finally {
            deferrals.release();
        }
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
        final var validDuration = new Duration(hederaConfig.transactionMaxValidDuration());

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
     * Records that {@code digest} is being verified, unless it was verified recently or is being verified now.
     *
     * @return {@code null} if the caller should verify it; otherwise the earlier verification, whose outcome is
     *     {@code true} while it is still running
     */
    @Nullable
    private Recent claim(@NonNull final Bytes digest, @NonNull final Instant now) {
        synchronized (recentDigests) {
            final var recent = recentDigests.get(digest);
            if (recent != null && now.isBefore(recent.until())) {
                return recent;
            }
            recentDigests.put(digest, new Recent(now.plus(REPLAY_MEMORY), true));
            return null;
        }
    }

    /** Remembers the outcome for {@code digest} if the same bytes would get it again, and otherwise forgets it. */
    private void settle(@NonNull final Bytes digest, @Nullable final Outcome outcome, @NonNull final Instant now) {
        synchronized (recentDigests) {
            if (outcome != null && outcome.repeatable()) {
                recentDigests.put(digest, new Recent(now.plus(REPLAY_MEMORY), outcome.result()));
            } else {
                recentDigests.remove(digest);
            }
        }
    }

    /** Forgets the outcome for {@code digest}, so the same bytes are verified again. */
    private void forget(@NonNull final Bytes digest) {
        synchronized (recentDigests) {
            recentDigests.remove(digest);
        }
    }

    /**
     * Records a submission of {@code progress} for {@code channelId}, unless it does not go beyond what
     * {@code channel}, this node's committed view of the channel, and the submissions in flight for the channel carry
     * together. A submission is no longer in flight once its window passes, once its gossip fails, or once
     * {@code channel} shows that it landed. The window starts once the submission's gossip is due, after
     * {@code delay}; a submission waiting for that holds back its channel already.
     *
     * @return the submission now in flight, or {@code null} if the bundle should wait
     */
    @Nullable
    private InFlight reserveInFlight(
            @NonNull final Bytes channelId,
            @NonNull final Progress progress,
            @NonNull final ClprChannel channel,
            @NonNull final Instant now,
            @NonNull final java.time.Duration delay,
            @NonNull final ClprConfig clprConfig) {
        synchronized (inFlight) {
            final var held = inFlight.computeIfAbsent(channelId, ignored -> new ArrayDeque<>());
            held.removeIf(f -> !now.isBefore(f.until()) || f.progress().landedIn(channel));
            if (!goesBeyond(progress, channel, held, ignored -> true)) {
                return null;
            }
            if (held.size() == MAX_IN_FLIGHT_PER_CHANNEL) {
                held.removeFirst();
            }
            final var mine = new InFlight(progress, now.plus(delay).plus(clprConfig.bundleSubmissionInFlightWindow()));
            held.addLast(mine);
            if (delay.isPositive()) {
                waitingTurns.add(mine);
            }
            return mine;
        }
    }

    /**
     * Ends the wait of {@code mine}: whether it still goes beyond what {@code channel}, read again, and every other
     * submission in flight for {@code channelId} that is not waiting for its turn carry together. If so, it no longer
     * waits.
     */
    private boolean goesBeyondGossiped(
            @NonNull final Bytes channelId,
            @NonNull final InFlight mine,
            @NonNull final ClprChannel channel,
            @NonNull final Instant now) {
        synchronized (inFlight) {
            waitingTurns.remove(mine);
            final var held = inFlight.get(channelId);
            if (held == null) {
                return goesBeyond(mine.progress(), channel, List.of(), ignored -> true);
            }
            held.removeIf(
                    f -> f != mine && (!now.isBefore(f.until()) || f.progress().landedIn(channel)));
            return goesBeyond(mine.progress(), channel, held, f -> f != mine && !waitingTurns.contains(f));
        }
    }

    /**
     * Whether {@code progress} goes beyond what {@code channel} and the submissions in {@code held} that
     * {@code counts} accepts carry together, in whatever order they land. A submission checked against older state
     * adds nothing that committed state already shows.
     */
    private static boolean goesBeyond(
            @NonNull final Progress progress,
            @NonNull final ClprChannel channel,
            @NonNull final Iterable<InFlight> held,
            @NonNull final Predicate<InFlight> counts) {
        long receivedThrough = channel.receivedMessageId();
        long ackedThrough = channel.ackedMessageId();
        boolean stateProgress = false;
        for (final var submission : held) {
            if (!counts.test(submission)) {
                continue;
            }
            receivedThrough = Math.max(receivedThrough, submission.progress().receivedThrough());
            ackedThrough = Math.max(ackedThrough, submission.progress().ackedThrough());
            stateProgress |= submission.progress().stateProgress();
        }
        return progress.goesBeyond(receivedThrough, ackedThrough, stateProgress);
    }

    /** Forgets a submission whose gossip failed, so it holds nothing back, even if a later one went beyond it. */
    private void cancelInFlight(@NonNull final Bytes channelId, @NonNull final InFlight submission) {
        synchronized (inFlight) {
            waitingTurns.remove(submission);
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

    /** SHA-256 of the channel id and the payload, which together say exactly what would be verified. */
    @VisibleForTesting
    @NonNull
    static Bytes digestOf(@NonNull final ClprSyncPayload payload) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            payload.channelId().writeTo(digest);
            payload.bundlePayload().writeTo(digest);
            return Bytes.wrap(digest.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @NonNull
    private static <V> LinkedHashMap<Bytes, V> boundedMap() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<Bytes, V> eldest) {
                return size() > MAX_TRACKED;
            }
        };
    }

    /**
     * The timer bundles wait for this node's turn on. It keeps no thread once no bundle has waited for
     * {@code keepAlive}, and the first bundle to wait after that starts a new one.
     */
    @VisibleForTesting
    @NonNull
    static ScheduledThreadPoolExecutor newTimer(@NonNull final java.time.Duration keepAlive) {
        final var timer = new ScheduledThreadPoolExecutor(
                1,
                Thread.ofPlatform()
                        .name("clpr-bundle-submission-timer-", 0)
                        .daemon(true)
                        .factory());
        timer.setKeepAliveTime(keepAlive.toNanos(), TimeUnit.NANOSECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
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
     */
    @VisibleForTesting
    record Progress(
            long receivedThrough,
            long ackedThrough,
            boolean stateProgress,
            @Nullable Bytes trustAnchorId,
            long manifestVersion,
            boolean resumes,
            @Nullable ClprChannelStatus closesFrom) {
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
                        null);
            }
            final var status = channel.status();
            final boolean resumes = status == ClprChannelStatus.PAUSED;
            final var closesFrom =
                    ClprBundleValidator.isStateTransitionProgress(metadata.status(), status) ? status : null;
            return new Progress(
                    metadata.nextMessageId() - 1,
                    result.acknowledgedThrough(),
                    aligned.hasStateProgress() || resumes,
                    trustAnchorId,
                    manifestVersion,
                    resumes,
                    closesFrom);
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
         * its messages and acknowledgement, and every trust anchor, manifest or status change it carries. If so, the
         * submission has landed, or other submissions applied the same, and it need not hold anything back. A read
         * older than the submission's own cannot show this unless a trust anchor or manifest went back to an earlier
         * value, or the read predates the pause a resuming submission ends, since message ids only grow and a channel
         * never leaves the closing statuses.
         */
        boolean landedIn(@NonNull final ClprChannel channel) {
            if (channel.receivedMessageId() < receivedThrough || channel.ackedMessageId() < ackedThrough) {
                return false;
            }
            if (stateProgress && trustAnchorId == null && manifestVersion == 0L && !resumes && closesFrom == null) {
                // Committed state would not show this change.
                return false;
            }
            return (trustAnchorId == null || trustAnchorId.equals(channel.trustAnchorId()))
                    && (manifestVersion == 0L || channel.endpointManifestVersion() >= manifestVersion)
                    && (!resumes || channel.status() != ClprChannelStatus.PAUSED)
                    && (closesFrom == null || closedPast(closesFrom, channel.status()));
        }

        /** Whether {@code status} is a closing status that comes after {@code before}. */
        private static boolean closedPast(
                @NonNull final ClprChannelStatus before, @NonNull final ClprChannelStatus status) {
            return status.protoOrdinal() >= ClprChannelStatus.CLOSING.protoOrdinal()
                    && status.protoOrdinal() > before.protoOrdinal();
        }
    }

    /** A submission in flight, and until when later bundles for its channel must go beyond it to be submitted. */
    private record InFlight(
            @NonNull Progress progress, @NonNull Instant until) {}

    /** A digest being verified or verified recently, until when the same bytes get {@code outcome} again. */
    private record Recent(@NonNull Instant until, boolean outcome) {}
}
