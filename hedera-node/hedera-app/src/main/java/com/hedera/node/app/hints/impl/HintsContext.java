// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints.impl;

import static com.hedera.node.app.hints.HintsLibrary.isSupportedPartySize;
import static com.hedera.node.app.hints.HintsLibrary.isValidPartyId;
import static com.hedera.node.config.types.PreferredSignerSetMode.DISABLED;
import static com.hedera.node.config.types.PreferredSignerSetMode.ENABLED;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.stream.Collectors.toMap;

import com.hedera.hapi.node.state.hints.CRSStage;
import com.hedera.hapi.node.state.hints.CRSState;
import com.hedera.hapi.node.state.hints.HintsConstruction;
import com.hedera.hapi.node.state.hints.NodePartyId;
import com.hedera.hapi.services.auxiliary.hints.HintsPartialSignatureTransactionBody;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.types.PreferredSignerSetMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.math.BigInteger;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The hinTS context that can be used to request hinTS signatures using the latest
 * complete construction, if there is one. See {@link #setConstruction(HintsConstruction, CRSState, HintsGenerationWeights)}
 * for the ways the context can have a construction set.
 * <p>
 * With {@link PreferredSignerSetMode#ENABLED}, a signing attempt prefers to publish the aggregate of exactly the
 * learned {@link PreferredSignerSets preferred signer set}, so consecutive blocks can share one aggregate public key.
 * The ordinary signature is still aggregated as soon as sufficient weight arrives, on the incorporating thread as
 * always; if the preferred set is not yet complete, that signature is held for at most the grace period from the
 * moment sufficient weight first arrived. The preferred aggregate, if its members all sign before that deadline, is
 * computed on a small bounded executor without the construction lock, so it never delays a block start, handoff, or
 * reconnect, and is published as soon as it is ready. A hold never depends on another partial signature,
 * transaction, round, or block; it ends early on a construction handoff, freeze, quiescence, runtime disablement, or
 * resource pressure, and it is skipped entirely when its bounded resources are unavailable.
 */
@Singleton
public class HintsContext {
    private static final Logger log = LogManager.getLogger(HintsContext.class);

    // For a quiesced network, a hinTS signature could in principle take an entire day to aggregate
    private static final Duration SIGNING_ATTEMPT_TIMEOUT = Duration.ofDays(1);
    // No configuration can hold an available signature longer than this
    private static final Duration MAX_GRACE_PERIOD = Duration.ofSeconds(5);
    // The most attempts that can hold a ready ordinary signature at once
    static final int MAX_HELD_ATTEMPTS = 4;
    // How many block starts without resource pressure must pass before attempts hold signatures again
    static final int PRESSURE_RECOVERY_BLOCKS = 16;
    private static final Runnable NO_FOLLOW_UP = () -> {};

    public static final String INVALID_AGGREGATE_SIGNATURE_MESSAGE = "Aggregate hinTS signature was invalid";

    private static final long NO_CONSTRUCTION_ID = Long.MIN_VALUE;
    private static final long NO_BLOCK_STARTED = -1L;
    private static final long MIXED_MODE_BLOCKS = 3L;
    // Sentinel for a System.nanoTime() timestamp that has not been recorded yet
    private static final long UNSET_NANOS = Long.MIN_VALUE;

    private final Scheduler scheduler;
    private final Executor preferredAggregator;
    private final LongSupplier nanoClock;

    private final HintsLibrary library;
    private final Supplier<Configuration> configProvider;
    private final HintsSigningMetrics signingMetrics;
    private final Supplier<NodeInfo> selfNodeInfoSupplier;
    private final PreferredSignerSets preferredSignerSets;

    private final ReentrantReadWriteLock constructionLock = new ReentrantReadWriteLock(true);

    // Guards the attempts holding a ready ordinary signature, and when holding is allowed; never held while
    // acquiring a signing attempt's lock, so attempts may acquire it while holding their own
    private final Object holdLock = new Object();
    private final Set<Signing> heldAttempts = new HashSet<>();
    // Advances on every release, so an attempt opened before a release never starts holding afterward
    private long releaseEpoch;

    @Nullable
    private Release permanentRelease;

    private boolean releasedUntilBlockStart;
    private int pressureBlocksRemaining;

    private volatile ConstructionSnapshots constructionSnapshots = ConstructionSnapshots.EMPTY;
    private volatile long lastStartedBlock = NO_BLOCK_STARTED;
    private volatile long mixedModePreviousConstructionId = NO_CONSTRUCTION_ID;
    private volatile long mixedModeExpiresAtBlock = NO_BLOCK_STARTED;

    /**
     * The active and, during mixed mode, immediately previous construction snapshots.
     */
    private record ConstructionSnapshots(
            @Nullable ConstructionSnapshot active, @Nullable ConstructionSnapshot previous) {
        private static final ConstructionSnapshots EMPTY = new ConstructionSnapshots(null, null);

        private @Nullable ConstructionSnapshot activeIf(final long constructionId) {
            return active != null && active.constructionId() == constructionId ? active : null;
        }
    }

    /**
     * Immutable view of all construction data needed to validate partial signatures and aggregate a block signature.
     * A signing attempt closes over one of these snapshots so later handoffs cannot change its weights or keys.
     */
    private record ConstructionSnapshot(
            long constructionId,
            @NonNull HintsConstruction construction,
            @NonNull CRSState crsState,
            @NonNull Bytes aggregationKey,
            @NonNull Bytes verificationKey,
            @NonNull Map<Long, Integer> nodePartyIds,
            @NonNull Map<Long, Long> nodeWeights,
            long totalWeight,
            @NonNull HintsGenerationWeights generationWeights,
            boolean requiresHistory) {
        private ConstructionSnapshot {
            requireNonNull(construction);
            requireNonNull(crsState);
            requireNonNull(aggregationKey);
            requireNonNull(verificationKey);
            requireNonNull(nodePartyIds);
            requireNonNull(nodeWeights);
            requireNonNull(generationWeights);
        }

        private boolean hasSameSigningMaterial(final ConstructionSnapshot other) {
            return construction.crsId() == other.construction.crsId()
                    && construction.numParties() == other.construction.numParties()
                    && Objects.equals(
                            construction.preprocessingRosterWeight(), other.construction.preprocessingRosterWeight())
                    && construction.hintsSchemeOrThrow().equals(other.construction.hintsSchemeOrThrow())
                    && crsState.crs().equals(other.crsState.crs())
                    && (requiresHistory != other.requiresHistory
                            || generationWeights.fullWeights().equals(other.generationWeights.fullWeights()));
        }
    }

    /**
     * Why attempts holding a ready ordinary signature for their preferred signer set must release it now.
     */
    enum Release {
        /** The active construction changed; only attempts already open are affected. */
        HANDOFF,
        /** Preferred signer sets were disabled at runtime; only attempts already open are affected. */
        DISABLED,
        /** Resources are under pressure; attempts hold again only after a sustained recovery. */
        PRESSURE,
        /** Only block signatures keep this node from quiescing; attempts hold again from the next block. */
        QUIESCENCE,
        /** The freeze round is waiting for its block proofs; attempts never hold again. */
        FREEZE
    }

    /**
     * Schedules lightweight callbacks, such as grace deadlines and attempt expiry; never used for native work.
     */
    @FunctionalInterface
    interface Scheduler {
        /**
         * Schedules the given callback.
         *
         * @param callback the callback
         * @param delayNanos the delay in nanoseconds
         * @return a future that can cancel the callback
         * @throws RejectedExecutionException if the callback cannot be scheduled
         */
        @NonNull
        Future<?> schedule(@NonNull Runnable callback, long delayNanos);
    }

    /**
     * The preferred signer set policy captured by one signing attempt; runtime configuration changes can end a hold
     * early, but never extend or start one the attempt did not capture.
     *
     * @param mode the preferred signer set mode
     * @param graceNanos the longest a ready ordinary signature can be held
     * @param learns whether the attempt can teach the preferred signer set, which needs its construction to be the
     * active one when it opened
     * @param preference the preferred signer set, if any
     * @param releaseEpoch the release epoch read before the attempt checked which construction is active
     */
    private record AttemptPolicy(
            @NonNull PreferredSignerSetMode mode,
            long graceNanos,
            boolean learns,
            @Nullable PreferredSignerSets.Preference preference,
            long releaseEpoch) {
        private static final AttemptPolicy ORDINARY = new AttemptPolicy(DISABLED, 0, false, null, 0);

        private boolean prefers() {
            return mode == ENABLED && preference != null;
        }

        private boolean mayHold() {
            return prefers() && graceNanos > 0;
        }
    }

    /**
     * The result of trying to hold a ready ordinary signature.
     */
    private enum HoldAttempt {
        HELD,
        REFUSED,
        PRESSURE
    }

    @Inject
    public HintsContext(
            @NonNull final HintsLibrary library,
            @NonNull final Supplier<Configuration> configProvider,
            @NonNull final HintsSigningMetrics signingMetrics,
            @NonNull final Supplier<NodeInfo> selfNodeInfoSupplier) {
        this(
                library,
                configProvider,
                signingMetrics,
                selfNodeInfoSupplier,
                System::nanoTime,
                schedulerOf(Executors.newSingleThreadScheduledExecutor()),
                newPreferredAggregator(),
                new PreferredSignerSets(metricsListener(signingMetrics)));
    }

    /**
     * Creates a context with the given clock, callback scheduler, executor for aggregating preferred signer sets, and
     * policy that learns them.
     *
     * @param library the hinTS library
     * @param configProvider the configuration provider
     * @param signingMetrics the signing metrics
     * @param selfNodeInfoSupplier the supplier of this node's info
     * @param nanoClock the monotonic clock
     * @param scheduler the scheduler for lightweight callbacks
     * @param preferredAggregator the bounded executor for preferred signer set aggregations; it must reject work
     * it cannot start soon instead of running it on the caller
     * @param preferredSignerSets the policy that learns preferred signer sets, used by this context alone
     */
    HintsContext(
            @NonNull final HintsLibrary library,
            @NonNull final Supplier<Configuration> configProvider,
            @NonNull final HintsSigningMetrics signingMetrics,
            @NonNull final Supplier<NodeInfo> selfNodeInfoSupplier,
            @NonNull final LongSupplier nanoClock,
            @NonNull final Scheduler scheduler,
            @NonNull final Executor preferredAggregator,
            @NonNull final PreferredSignerSets preferredSignerSets) {
        this.library = requireNonNull(library);
        this.configProvider = requireNonNull(configProvider);
        this.signingMetrics = requireNonNull(signingMetrics);
        this.selfNodeInfoSupplier = requireNonNull(selfNodeInfoSupplier);
        this.nanoClock = requireNonNull(nanoClock);
        this.scheduler = requireNonNull(scheduler);
        this.preferredAggregator = requireNonNull(preferredAggregator);
        this.preferredSignerSets = requireNonNull(preferredSignerSets);
    }

    /**
     * Returns a listener that records what a preferred signer set policy learns in the given metrics.
     *
     * @param signingMetrics the signing metrics
     * @return the listener
     */
    static PreferredSignerSets.Listener metricsListener(@NonNull final HintsSigningMetrics signingMetrics) {
        requireNonNull(signingMetrics);
        return new PreferredSignerSets.Listener() {
            @Override
            public void onSettled(@NonNull final PreferredSignerSets.Availability availability) {
                signingMetrics.recordPreferredSetAvailability(availability);
            }

            @Override
            public void onPreferenceChanged() {
                signingMetrics.recordPreferenceChange();
            }
        };
    }

    private static Scheduler schedulerOf(@NonNull final ScheduledExecutorService executor) {
        return (callback, delayNanos) -> executor.schedule(callback, delayNanos, NANOSECONDS);
    }

    private static Executor newPreferredAggregator() {
        // One thread and one queued job; anything more is rejected, which only skips the hold for that attempt
        final var executor = new ThreadPoolExecutor(
                1,
                1,
                1,
                MINUTES,
                new ArrayBlockingQueue<>(1),
                runnable -> {
                    final var thread = new Thread(runnable, "hints-preferred-aggregation");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** Whether this context requires the complete history generation for its signing denominator. */
    public boolean requiresHistory() {
        return HintsGenerationWeights.requiresHistory(configProvider.get().getConfigData(TssConfig.class));
    }

    /** Restores signing from the hinTS construction when the configuration permits a history-free snapshot. */
    public void setConstruction(@NonNull final HintsConstruction construction, @NonNull final CRSState crsState) {
        final var weights = requiresHistory()
                ? HintsGenerationWeights.from(construction, null)
                : HintsGenerationWeights.forScheme(construction);
        setConstruction(construction, crsState, weights);
    }

    /**
     * Activates a completed scheme bound to its CRS. Real history-backed signing requires the complete
     * canonical generation supplied by startup recovery or a completed history handoff. History-disabled
     * and mock-signature modes can use the weight frozen in the construction itself.
     * Existing signing attempts keep the weights and verification fraction captured when they opened.
     *
     * @param construction the completed construction to use for signing
     * @param crsState the completed CRS bound to that construction
     * @param generationWeights the validated canonical generation in real history-backed mode
     * @throws IllegalArgumentException if the construction, CRS, or generation binding is incompatible
     */
    public void setConstruction(
            @NonNull final HintsConstruction construction,
            @NonNull final CRSState crsState,
            @NonNull final HintsGenerationWeights generationWeights) {
        if (installConstruction(construction, crsState, generationWeights)) {
            // No attempt may keep holding a signature while its construction retires
            release(Release.HANDOFF);
        }
    }

    /**
     * Makes the given construction active, unless it already is; see
     * {@link #setConstruction(HintsConstruction, CRSState, HintsGenerationWeights)}.
     *
     * @return whether a different construction was active before
     */
    private synchronized boolean installConstruction(
            @NonNull final HintsConstruction construction,
            @NonNull final CRSState crsState,
            @NonNull final HintsGenerationWeights generationWeights) {
        requireNonNull(construction);
        requireNonNull(crsState);
        final boolean historyRequired = requiresHistory();
        final var currentSnapshot = constructionSnapshots.active();
        if (currentSnapshot != null
                && currentSnapshot.construction().equals(construction)
                && currentSnapshot.crsState().equals(crsState)
                && currentSnapshot.requiresHistory() == historyRequired
                && (!historyRequired || currentSnapshot.generationWeights().equals(generationWeights))) {
            return false;
        }
        if (!construction.hasHintsScheme()) {
            throw new IllegalArgumentException(
                    "Given construction #" + construction.constructionId() + " has no hinTS scheme");
        }
        requireNonNull(crsState);
        if (crsState.stage() != CRSStage.COMPLETED
                || crsState.crs().length() == 0
                || crsState.ceremonyId() <= 0
                || !isSupportedPartySize(crsState.numParties())
                || construction.hintsSchemeOrThrow().nodePartyIds().stream()
                        .anyMatch(p -> !isValidPartyId(p.partyId(), crsState.numParties()))
                || construction.crsId() != crsState.ceremonyId()
                || construction.numParties() != crsState.numParties()) {
            throw new IllegalArgumentException("Construction must be bound to its completed CRS");
        }
        final var effectiveWeights =
                historyRequired ? requireNonNull(generationWeights) : HintsGenerationWeights.forScheme(construction);
        final var newSnapshot = snapshotOf(construction, crsState, effectiveWeights, historyRequired);
        final boolean activeChanged;
        final var writeLock = constructionLock.writeLock();
        writeLock.lock();
        try {
            final var current = constructionSnapshots;
            final var currentActive = current.active();
            if (currentActive != null && currentActive.constructionId() == newSnapshot.constructionId()) {
                if (!currentActive.hasSameSigningMaterial(newSnapshot)) {
                    throw new IllegalArgumentException(
                            "An active hinTS construction cannot change its signing generation");
                }
                // A transport-only target rebinding or repeated initialization must preserve an existing window.
                constructionSnapshots = new ConstructionSnapshots(newSnapshot, current.previous());
                if (currentActive.requiresHistory() != historyRequired) {
                    warnOnLowCoverage(newSnapshot);
                }
                return false;
            }
            activeChanged = currentActive != null && currentActive.constructionId() != newSnapshot.constructionId();
            final boolean canEnterMixedMode = activeChanged && lastStartedBlock != NO_BLOCK_STARTED;
            constructionSnapshots = new ConstructionSnapshots(newSnapshot, canEnterMixedMode ? currentActive : null);
            warnOnLowCoverage(newSnapshot);
            if (activeChanged) {
                if (canEnterMixedMode) {
                    beginMixedMode(currentActive.constructionId(), newSnapshot.constructionId());
                } else {
                    clearMixedMode();
                }
            }
        } finally {
            writeLock.unlock();
        }
        // Preferences are learned per construction, and never carried into the next one
        preferredSignerSets.retainOnly(newSnapshot.constructionId());
        return activeChanged;
    }

    private static void warnOnLowCoverage(final ConstructionSnapshot snapshot) {
        final var weights = snapshot.generationWeights();
        if (snapshot.requiresHistory()
                && BigInteger.valueOf(weights.schemeWeight())
                                .multiply(BigInteger.valueOf(6))
                                .compareTo(BigInteger.valueOf(weights.totalWeight())
                                        .multiply(BigInteger.valueOf(5)))
                        <= 0) {
            log.warn(
                    "hinTS construction #{} has scheme coverage {}/{}; full-book majority liveness cannot tolerate an additional one third of the full generation being unavailable",
                    snapshot.constructionId(),
                    weights.schemeWeight(),
                    weights.totalWeight());
        }
    }

    /**
     * Clears signing generations before restoring a learned state, including its mixed handoff window, and forgets
     * the learned preferred signer sets; any attempt still holding a signature releases it.
     */
    public void clear() {
        synchronized (this) {
            final var writeLock = constructionLock.writeLock();
            writeLock.lock();
            try {
                constructionSnapshots = ConstructionSnapshots.EMPTY;
                lastStartedBlock = NO_BLOCK_STARTED;
                clearMixedMode();
            } finally {
                writeLock.unlock();
            }
            preferredSignerSets.clear();
        }
        release(Release.HANDOFF);
        synchronized (holdLock) {
            permanentRelease = null;
            releasedUntilBlockStart = false;
            pressureBlocksRemaining = 0;
        }
    }

    /**
     * Notifies the context that a block has started.
     * <p>
     * The first three blocks that overlap a construction handoff may still admit partial signatures from the previous
     * construction. Starting with the fourth block, only the active construction is accepted again.
     *
     * @param blockNumber the block number being started
     */
    public void onBlockStarted(final long blockNumber) {
        synchronized (this) {
            final var writeLock = constructionLock.writeLock();
            writeLock.lock();
            try {
                lastStartedBlock = blockNumber;
                if (isMixedModeActive() && blockNumber >= mixedModeExpiresAtBlock) {
                    clearMixedMode();
                    final var snapshots = constructionSnapshots;
                    constructionSnapshots = new ConstructionSnapshots(snapshots.active(), null);
                }
            } finally {
                writeLock.unlock();
            }
        }
        final var tssConfig = configProvider.get().getConfigData(TssConfig.class);
        final boolean disabledWhileHolding;
        synchronized (holdLock) {
            releasedUntilBlockStart = false;
            if (pressureBlocksRemaining > 0) {
                pressureBlocksRemaining--;
            }
            disabledWhileHolding = !heldAttempts.isEmpty() && modeOf(tssConfig) != ENABLED;
        }
        if (disabledWhileHolding) {
            release(Release.DISABLED);
        }
        preferredSignerSets.onBlockStarted(
                nanoClock.getAsLong(),
                tssConfig.preferredSignerSetMissThreshold(),
                tssConfig.preferredSignerSetRecoveryThreshold());
    }

    /**
     * Releases every signature held for a preferred signer set, and holds none while the given reason applies.
     *
     * @param reason why held signatures must be released
     */
    public void releaseHeldSignatures(@NonNull final BlockHashSigner.HoldRelease reason) {
        requireNonNull(reason);
        release(
                switch (reason) {
                    case QUIESCENCE -> Release.QUIESCENCE;
                    case PROOF_BACKLOG -> Release.PRESSURE;
                    case FREEZE -> Release.FREEZE;
                });
    }

    /**
     * Releases every signature held for a preferred signer set, and stops attempts already open from starting a
     * hold; depending on the reason, also stops later attempts from holding for a while, or for good.
     * <p>
     * Releasing can complete signature futures, so callers must not hold this context's monitor, its hold lock, or
     * any signing attempt's lock.
     *
     * @param reason why held signatures must be released
     */
    void release(@NonNull final Release reason) {
        requireNonNull(reason);
        final List<Signing> held;
        synchronized (holdLock) {
            releaseEpoch++;
            switch (reason) {
                case FREEZE -> permanentRelease = reason;
                case QUIESCENCE -> releasedUntilBlockStart = true;
                case PRESSURE -> pressureBlocksRemaining = PRESSURE_RECOVERY_BLOCKS;
                case HANDOFF, DISABLED -> {
                    // Only attempts already open are affected
                }
            }
            held = List.copyOf(heldAttempts);
        }
        if (!held.isEmpty()) {
            log.debug("Releasing {} held hinTS signature(s) ({})", held.size(), reason);
        }
        held.forEach(Signing::releaseHold);
    }

    /**
     * Returns the preferred signer set that new attempts under the active construction would capture, if any; for
     * tests and diagnostics.
     */
    @Nullable
    Set<Long> preferredNodeIds() {
        final var active = constructionSnapshots.active();
        return active == null ? null : preferredSignerSets.preferredNodeIds(active.constructionId());
    }

    /**
     * Whether the given construction id can currently be used for hinTS partial signatures.
     *
     * @param constructionId the construction id
     * @return true if the construction is active, or still in the mixed handoff window
     */
    public boolean acceptsConstruction(final long constructionId) {
        return acceptedSnapshot(constructionId) != null;
    }

    /**
     * Returns true if the signing context is ready.
     * @return true if the context is ready
     */
    public boolean isReady() {
        final var snapshot = constructionSnapshots.active();
        return snapshot != null && snapshot.requiresHistory() == requiresHistory();
    }

    /**
     * Returns the active verification key, or throws if the context is not ready.
     * @return the verification key
     */
    public Bytes verificationKeyOrThrow() {
        return activeSnapshotOrThrow().verificationKey();
    }

    /**
     * Returns the active construction ID, or throws if the context is not ready.
     * @return the construction ID
     */
    public long constructionIdOrThrow() {
        return activeSnapshotOrThrow().constructionId();
    }

    /**
     * Returns the active construction, or null if none is active (at genesis).
     * @return the active construction
     */
    public @Nullable HintsConstruction activeConstruction() {
        final var snapshot = constructionSnapshots.active();
        return snapshot == null ? null : snapshot.construction();
    }

    /** Returns the immutable CRS for an accepted signing construction, including the handoff window. */
    public @Nullable Bytes crsForConstruction(final long constructionId) {
        final var snapshot = acceptedSnapshot(constructionId);
        return snapshot == null ? null : snapshot.crsState().crs();
    }

    private @Nullable ConstructionSnapshot acceptedSnapshot(final long constructionId) {
        final var snapshots = constructionSnapshots;
        final var active = snapshots.activeIf(constructionId);
        if (active != null) {
            return active;
        }
        final var previous = snapshots.previous();
        return previous != null && previous.constructionId() == constructionId && isAcceptedPreviousConstruction()
                ? previous
                : null;
    }

    private boolean isAcceptedPreviousConstruction() {
        return isMixedModeActive() && lastStartedBlock < mixedModeExpiresAtBlock;
    }

    private boolean isMixedModeActive() {
        return mixedModePreviousConstructionId != NO_CONSTRUCTION_ID;
    }

    private void beginMixedMode(final long previousConstructionId, final long activeConstructionId) {
        mixedModePreviousConstructionId = previousConstructionId;
        mixedModeExpiresAtBlock = lastStartedBlock + MIXED_MODE_BLOCKS;
        log.info(
                "Entering hinTS mixed construction mode for #{} and #{} through block #{}",
                previousConstructionId,
                activeConstructionId,
                mixedModeExpiresAtBlock - 1);
    }

    private void clearMixedMode() {
        if (isMixedModeActive()) {
            log.info("Exiting hinTS mixed construction mode");
        }
        mixedModePreviousConstructionId = NO_CONSTRUCTION_ID;
        mixedModeExpiresAtBlock = NO_BLOCK_STARTED;
    }

    /**
     * Validates a partial signature transaction body under an accepted hinTS construction.
     * @param nodeId the node ID
     * @param crs the CRS to validate under
     * @param body the transaction body
     * @return true if the body is valid
     */
    public boolean validate(
            final long nodeId, @Nullable final Bytes crs, @NonNull final HintsPartialSignatureTransactionBody body) {
        requireNonNull(crs);
        final var snapshot = acceptedSnapshot(body.constructionId());
        final var partyId = snapshot == null ? null : snapshot.nodePartyIds().get(nodeId);
        if (snapshot == null || partyId == null || !snapshot.crsState().crs().equals(crs)) {
            return false;
        }
        return verifyBls(
                snapshot.constructionId(),
                crs,
                body.partialSignature(),
                body.message(),
                snapshot.aggregationKey(),
                partyId);
    }

    /**
     * Creates a new asynchronous signing process for the given block hash under the active construction.
     * <p>
     * This is only used when synchronously opening the local node's signing attempt at block close; incoming partial
     * signature transactions must instead name the construction id they were produced for.
     *
     * @param blockHash the block hash
     * @param onExpiry a callback given the expired signing process, so it can remove exactly that attempt
     * @return the signing process
     */
    public @NonNull Signing newSigningForActiveConstruction(
            @NonNull final Bytes blockHash, @NonNull final Consumer<Signing> onExpiry) {
        requireNonNull(blockHash);
        requireNonNull(onExpiry);
        final var config = configProvider.get().getConfigData(TssConfig.class);
        final var snapshot = constructionSnapshots.active();
        if (snapshot == null || snapshot.requiresHistory() != HintsGenerationWeights.requiresHistory(config)) {
            throw new IllegalStateException("Signing context not ready for the current history-weight policy");
        }
        return newSigningFrom(snapshot, blockHash, onExpiry, config);
    }

    /**
     * Creates a new asynchronous signing process for the given block hash under a known recent construction.
     * <p>
     * This is the handoff-safe path for partial signatures that reach consensus after the active construction changes:
     * the transaction's construction id selects the snapshot to close over.
     *
     * @param blockHash the block hash
     * @param constructionId the construction id to sign under
     * @param onExpiry a callback given the expired signing process, so it can remove exactly that attempt
     * @return the signing process, or null if the construction is no longer known
     */
    public @Nullable Signing newSigningForConstruction(
            @NonNull final Bytes blockHash, final long constructionId, @NonNull final Consumer<Signing> onExpiry) {
        requireNonNull(blockHash);
        requireNonNull(onExpiry);
        final var snapshot = acceptedSnapshot(constructionId);
        final var config = configProvider.get().getConfigData(TssConfig.class);
        return snapshot == null || snapshot.requiresHistory() != HintsGenerationWeights.requiresHistory(config)
                ? null
                : newSigningFrom(snapshot, blockHash, onExpiry, config);
    }

    private @NonNull Signing newSigningFrom(
            @NonNull final ConstructionSnapshot snapshot,
            @NonNull final Bytes blockHash,
            @NonNull final Consumer<Signing> onExpiry,
            @NonNull final TssConfig tssConfig) {
        // Read first, so a handoff that completes while this attempt opens always leaves it with a stale epoch
        final long epoch = currentReleaseEpoch();
        final int divisor = Math.max(1, tssConfig.signingThresholdDivisor());
        final long threshold = snapshot.totalWeight() / divisor;
        final var signing = new Signing(
                snapshot.constructionId(),
                snapshot.crsState(),
                blockHash,
                threshold,
                snapshot.construction().hasPreprocessingRosterWeight()
                        ? new HintsGenerationWeights.ThresholdFraction(1, divisor)
                        : snapshot.generationWeights().verificationFraction(divisor),
                snapshot.aggregationKey(),
                snapshot.nodePartyIds(),
                snapshot.nodeWeights(),
                snapshot.verificationKey(),
                onExpiry,
                tssConfig.validateBlockSignatures(),
                selfNodeInfoSupplier.get().nodeId(),
                attemptPolicyFor(snapshot, threshold, tssConfig, epoch));
        if (signing.observer != null) {
            // Peers can sign before this node closes the block, so observe the attempt before knowing it is local
            preferredSignerSets.registerProvisional(signing.observer);
        }
        return signing;
    }

    private long currentReleaseEpoch() {
        synchronized (holdLock) {
            return releaseEpoch;
        }
    }

    /**
     * Captures the preferred signer set policy for a new attempt. Only attempts under the active construction learn
     * or prefer a signer set; attempts under a construction in its handoff window always sign ordinarily.
     * <p>
     * The given release epoch must have been read before the active construction is read here. A handoff installs the
     * new construction before it advances the epoch, so an attempt that captures the retiring construction's
     * preference always captures the epoch that the handoff then advances, and can never start a hold.
     */
    private @NonNull AttemptPolicy attemptPolicyFor(
            @NonNull final ConstructionSnapshot snapshot,
            final long threshold,
            @NonNull final TssConfig tssConfig,
            final long epoch) {
        final var mode = modeOf(tssConfig);
        if (mode == DISABLED) {
            return AttemptPolicy.ORDINARY;
        }
        final var active = constructionSnapshots.active();
        final boolean isActive = active != null && active.constructionId() == snapshot.constructionId();
        final var preference = isActive
                ? preferredSignerSets.preferenceFor(snapshot.constructionId(), snapshot.nodeWeights(), threshold)
                : null;
        return new AttemptPolicy(mode, graceNanosOf(tssConfig), isActive, preference, epoch);
    }

    /**
     * The effective preferred signer set mode; deterministic hinTS signatures never use wall-clock policy.
     */
    private static @NonNull PreferredSignerSetMode modeOf(@NonNull final TssConfig tssConfig) {
        return tssConfig.useDeterministicHintsSignatures() ? DISABLED : tssConfig.preferredSignerSetMode();
    }

    private static long graceNanosOf(@NonNull final TssConfig tssConfig) {
        final var grace = tssConfig.preferredSignerSetGracePeriod();
        if (grace.isNegative()) {
            return 0;
        }
        return (grace.compareTo(MAX_GRACE_PERIOD) > 0 ? MAX_GRACE_PERIOD : grace).toNanos();
    }

    /**
     * Tries to reserve one of the bounded hold slots for the given attempt, if holds are allowed now and its
     * construction is still the active one.
     */
    private @NonNull HoldAttempt tryHold(@NonNull final Signing signing, final long epoch) {
        final boolean enabled = modeOf(configProvider.get().getConfigData(TssConfig.class)) == ENABLED;
        synchronized (holdLock) {
            final var active = constructionSnapshots.active();
            if (!enabled
                    || active == null
                    || active.constructionId() != signing.constructionId
                    || epoch != releaseEpoch
                    || permanentRelease != null
                    || releasedUntilBlockStart
                    || pressureBlocksRemaining > 0) {
                return HoldAttempt.REFUSED;
            }
            if (heldAttempts.size() >= MAX_HELD_ATTEMPTS) {
                return HoldAttempt.PRESSURE;
            }
            heldAttempts.add(signing);
            return HoldAttempt.HELD;
        }
    }

    private void endHold(@NonNull final Signing signing) {
        synchronized (holdLock) {
            heldAttempts.remove(signing);
        }
    }

    private @NonNull ConstructionSnapshot snapshotOf(
            @NonNull final HintsConstruction construction,
            @NonNull final CRSState crsState,
            @NonNull final HintsGenerationWeights generationWeights,
            final boolean requiresHistory) {
        final var scheme = construction.hintsSchemeOrThrow();
        final var preprocessedKeys = scheme.preprocessedKeysOrThrow();
        final var schemeWeights =
                scheme.nodePartyIds().stream().collect(toMap(NodePartyId::nodeId, NodePartyId::partyWeight));
        final long signingWeight = construction.preprocessingRosterWeightOrElse(generationWeights.totalWeight());
        if (!generationWeights.matches(construction)
                || !schemeWeights.equals(generationWeights.schemeWeights())
                || (requiresHistory && signingWeight != generationWeights.totalWeight())) {
            throw new IllegalArgumentException("Generation weights do not match the hinTS scheme");
        }
        return new ConstructionSnapshot(
                construction.constructionId(),
                construction,
                crsState,
                preprocessedKeys.aggregationKey(),
                preprocessedKeys.verificationKey(),
                Map.copyOf(asNodePartyIds(scheme.nodePartyIds())),
                generationWeights.schemeWeights(),
                signingWeight,
                generationWeights,
                requiresHistory);
    }

    /**
     * Returns the party assignments as a map of node IDs to party IDs.
     * @param nodePartyIds the party assignments
     * @return the map of node IDs to party IDs
     */
    private static Map<Long, Integer> asNodePartyIds(@NonNull final List<NodePartyId> nodePartyIds) {
        return nodePartyIds.stream().collect(toMap(NodePartyId::nodeId, NodePartyId::partyId));
    }

    /**
     * Returns the current construction snapshot, or throws if the context is not ready.
     */
    private @NonNull ConstructionSnapshot activeSnapshotOrThrow() {
        final var snapshot = constructionSnapshots.active();
        if (snapshot == null || snapshot.requiresHistory() != requiresHistory()) {
            throw new IllegalStateException("Signing context not ready for the current history-weight policy");
        }
        return snapshot;
    }

    private boolean verifyBls(
            final long constructionId,
            @NonNull final Bytes crs,
            @NonNull final Bytes signature,
            @NonNull final Bytes message,
            @NonNull final Bytes aggregationKey,
            final int partyId) {
        requireNonNull(crs);
        requireNonNull(signature);
        requireNonNull(message);
        requireNonNull(aggregationKey);
        return withConstructionReadLock(() -> acceptsConstruction(constructionId)
                && library.verifyBls(crs, signature, message, aggregationKey, partyId));
    }

    private @Nullable Bytes aggregateSignatures(
            final long constructionId,
            @NonNull final Bytes crs,
            @NonNull final Bytes aggregationKey,
            @NonNull final Bytes verificationKey,
            @NonNull final Map<Integer, Bytes> partialSignatures) {
        requireNonNull(crs);
        requireNonNull(aggregationKey);
        requireNonNull(verificationKey);
        requireNonNull(partialSignatures);
        return withConstructionReadLock(() -> acceptsConstruction(constructionId)
                ? library.aggregateSignatures(crs, aggregationKey, verificationKey, partialSignatures)
                : null);
    }

    /** Keeps acceptance stable across a handoff while allowing old/new construction operations concurrently. */
    private <T> T withConstructionReadLock(@NonNull final Supplier<T> operation) {
        final var readLock = constructionLock.readLock();
        readLock.lock();
        try {
            return operation.get();
        } finally {
            readLock.unlock();
        }
    }

    /**
     * A signing process spawned from this context.
     * <p>
     * Partial signatures are deduplicated and weighed under a short lock. When their weight first exceeds the
     * threshold, the attempt freezes an immutable copy of exactly the partial signatures that were weighed, or of
     * exactly its preferred signer set if that is already complete, and aggregates it on the incorporating thread
     * outside the lock. The attempt then publishes at most one result: a successful aggregate of exactly its
     * preferred signer set as soon as one is ready, and otherwise its ordinary aggregate once any hold ends. Each
     * aggregation, preferred or ordinary, must pass the same checks, including any configured verification.
     * <p>
     * A hold's deadline is fixed when sufficient weight first arrives; the timer only gets what is left of the grace
     * period, and once the deadline has passed, every later decision treats the hold as over, even if the timer has
     * not run yet.
     * <p>
     * The attempt ends exactly once, by publishing, failing, or being cancelled; it is also cancelled when it expires,
     * which completes its future with a {@link java.util.concurrent.CancellationException}. A queued preferred
     * aggregation is skipped once the attempt has ended, and a result that becomes ready after it ended is discarded.
     * <p>
     * An attempt that can teach the preferred signer set records which nodes' partial signatures arrive by its grace
     * deadline; those observations last only until it settles, or until the bounds in {@link PreferredSignerSets}
     * make it forget them.
     */
    public non-sealed class Signing implements BlockHashSigning {
        /**
         * How an attempt ended.
         */
        private enum Terminal {
            PUBLISHED,
            FAILED,
            CANCELLED
        }

        /**
         * The result of one aggregation, where a null signature means the aggregation failed.
         */
        private record Outcome(@Nullable Bytes signature) {
            private static final Outcome FAILED = new Outcome(null);

            private boolean succeeded() {
                return signature != null;
            }
        }

        private final long startNanos;
        private final long selfNodeId;
        private final long constructionId;
        private final CRSState crsState;
        private final long thresholdWeight;
        private final HintsGenerationWeights.ThresholdFraction verificationFraction;
        private final Bytes blockHash;
        private final Bytes aggregationKey;
        private final Bytes verificationKey;
        private final boolean validateSignature;
        private final Map<Long, Long> nodeWeights;
        private final Map<Long, Integer> partyIds;
        private final AttemptPolicy policy;
        private final CompletableFuture<Bytes> future = new CompletableFuture<>();
        private final Future<?> timeoutFuture;

        // How the preferred signer set observes this attempt, if it can teach it
        @Nullable
        private final Observer observer;

        private final AtomicBoolean local = new AtomicBoolean();
        // Timestamps for latency metrics relative to this node's own partial signature submission; because a slow node
        // can receive (even enough) peer partial signatures before it has produced the block and submitted its own,
        // these may be set in any order, and each metric is recorded exactly once, when both of its timestamps are set
        private final AtomicLong localSubmissionNanos = new AtomicLong(UNSET_NANOS);
        private final AtomicLong firstPeerSignatureNanos = new AtomicLong(UNSET_NANOS);
        private final AtomicLong signatureReadyNanos = new AtomicLong(UNSET_NANOS);
        private final AtomicBoolean firstPeerLatencyRecorded = new AtomicBoolean();
        private final AtomicBoolean signatureReadyLatencyRecorded = new AtomicBoolean();

        // Everything below is guarded by this lock, which is never held during native work or while completing the
        // future; it may be held while acquiring the context's hold lock, but not the other way around
        private final Object lock = new Object();
        private final Map<Integer, Bytes> signatures = new HashMap<>();
        private long weightOfSignatures;
        private long thresholdNanos = UNSET_NANOS;
        // When sufficient weight arrived plus the grace period: the end of any hold, and of timely signatures
        private long deadlineNanos = UNSET_NANOS;
        // Whether sufficient weight arrived, freezing the ordinary aggregation's input
        private boolean claimed;
        // Whether a ready ordinary signature may be held for the preferred signer set
        private boolean holding;
        // Whether the hold's timer ran, or the hold was released early; see holdOverLocked() for its deadline
        private boolean holdEnded;
        private boolean preferredStarted;
        // Whether the ordinary aggregation's input is exactly the preferred signer set
        private boolean ordinaryIsPreferred;

        // The nodes whose valid partial signatures arrived by the deadline; recorded even after this attempt has
        // aggregated, so the preferred signer set learns which nodes sign late, and not just which signed first.
        // Null once the attempt settles or forgets its observations, or if it cannot teach.
        @Nullable
        private Set<Long> timelySigners;

        // The nodes whose signatures had been admitted when sufficient weight arrived, while observed
        @Nullable
        private Set<Long> signersAtThreshold;

        @Nullable
        private Set<Long> ordinarySigners;

        @Nullable
        private Outcome ordinary;

        @Nullable
        private Outcome preferred;

        @Nullable
        private Terminal terminal;

        // The nodes in the published aggregate, while observed
        @Nullable
        private Set<Long> publishedSigners;

        @Nullable
        private Future<?> holdDeadline;

        private Signing(
                final long constructionId,
                @NonNull final CRSState crsState,
                @NonNull final Bytes blockHash,
                final long thresholdWeight,
                @NonNull final HintsGenerationWeights.ThresholdFraction verificationFraction,
                @NonNull final Bytes aggregationKey,
                @NonNull final Map<Long, Integer> partyIds,
                @NonNull final Map<Long, Long> nodeWeights,
                @NonNull final Bytes verificationKey,
                @NonNull final Consumer<Signing> onExpiry,
                final boolean validateSignature,
                final long selfNodeId,
                @NonNull final AttemptPolicy policy) {
            this.startNanos = nanoClock.getAsLong();
            this.selfNodeId = selfNodeId;
            this.constructionId = constructionId;
            this.crsState = requireNonNull(crsState);
            this.thresholdWeight = thresholdWeight;
            this.validateSignature = validateSignature;
            this.verificationFraction = requireNonNull(verificationFraction);
            requireNonNull(onExpiry);
            this.blockHash = requireNonNull(blockHash);
            this.aggregationKey = requireNonNull(aggregationKey);
            this.partyIds = requireNonNull(partyIds);
            this.nodeWeights = requireNonNull(nodeWeights);
            this.verificationKey = requireNonNull(verificationKey);
            this.policy = requireNonNull(policy);
            if (policy.learns()) {
                observer = new Observer();
                timelySigners = new HashSet<>();
            } else {
                observer = null;
            }
            timeoutFuture = scheduler.schedule(() -> expire(onExpiry), SIGNING_ATTEMPT_TIMEOUT.toNanos());
        }

        /**
         * The future that will complete when sufficient partial signatures have been aggregated.
         * @return the future
         */
        public CompletableFuture<Bytes> future() {
            return future;
        }

        /**
         * The verification key of the hinTS scheme being used for the signing attempt.
         */
        public Bytes verificationKey() {
            return verificationKey;
        }

        /**
         * The construction id of the hinTS scheme being used for the signing attempt.
         * This identifies the snapshot captured when the signing was opened, even if a later handoff updates the
         * context's active construction.
         */
        public long constructionId() {
            return constructionId;
        }

        /**
         * Validates a partial signature against this signing attempt's hinTS scheme.
         * This rejects signatures for a different construction id or block hash so a handoff cannot feed the attempt
         * with otherwise valid partial signatures from the adjacent construction.
         *
         * @param nodeId the node ID
         * @param crs the final CRS used by the network
         * @param body the partial signature body
         * @return true if the partial signature is valid under this signing attempt
         */
        public boolean validatePartial(
                final long nodeId, @NonNull final Bytes crs, @NonNull final HintsPartialSignatureTransactionBody body) {
            requireNonNull(crs);
            requireNonNull(body);
            if (!crsState.crs().equals(crs)
                    || body.constructionId() != constructionId
                    || !body.message().equals(blockHash)
                    || !partyIds.containsKey(nodeId)
                    || !acceptsConstruction(constructionId)) {
                return false;
            }
            return verifyBls(
                    constructionId, crs, body.partialSignature(), body.message(), aggregationKey, partyIds.get(nodeId));
        }

        /**
         * Whether this signing attempt can still use a partial signature from the given node; that is, the node is a
         * party to its scheme, no signature from the node has been incorporated, and the attempt either still needs
         * weight, or is holding its ordinary signature for a preferred signer set that includes the node.
         *
         * @param nodeId the node ID
         * @return true if a valid partial signature from the node would still be incorporated
         */
        public boolean needsSignatureFrom(final long nodeId) {
            final var partyId = partyIds.get(nodeId);
            if (partyId == null) {
                return false;
            }
            synchronized (lock) {
                if (terminal != null || signatures.containsKey(partyId)) {
                    return false;
                }
                if (!claimed) {
                    return true;
                }
                final var preference = policy.preference();
                return !holdOverLocked(nanoClock.getAsLong())
                        && !preferredStarted
                        && preference != null
                        && preference.nodeIds().contains(nodeId);
            }
        }

        /**
         * Records that this node has submitted its own partial signature for this attempt's block hash. Only the
         * first call has any effect.
         */
        public void markLocalSubmission() {
            if (localSubmissionNanos.compareAndSet(UNSET_NANOS, nanoClock.getAsLong())) {
                maybeRecordFirstPeerLatency();
                maybeRecordSignatureReadyLatency();
            }
        }

        /**
         * Marks this attempt as signing one of this node's own blocks, so that, once settled, it can teach the
         * preferred signer set. Partial signatures for other messages never teach it. Only the first call has any
         * effect.
         */
        public void markLocalBlock() {
            if (observer != null && local.compareAndSet(false, true)) {
                preferredSignerSets.registerLocal(observer);
            }
        }

        /**
         * Whether this attempt still keeps observations that could teach the preferred signer set; for tests.
         */
        boolean isObserving() {
            synchronized (lock) {
                return timelySigners != null;
            }
        }

        /**
         * Cancels this signing process.
         */
        @Override
        public void cancel() {
            timeoutFuture.cancel(false);
            final boolean cancelled;
            final Runnable followUp;
            synchronized (lock) {
                cancelled = terminal == null;
                followUp = cancelled ? cancelLocked() : NO_FOLLOW_UP;
            }
            if (cancelled) {
                future.cancel(false);
                followUp.run();
            }
        }

        /**
         * Incorporates a node's pre-validated partial signature into the aggregation. If including this node's
         * weight passes the required threshold, aggregates the partial signatures received so far, or exactly the
         * preferred signer set if it is complete; the future returned from {@link #future()} completes with the
         * aggregated signature once any hold for the preferred signer set ends.
         *
         * @param crs the final CRS used by the network
         * @param nodeId the node ID
         * @param signature the pre-validated partial signature
         */
        @Override
        public void incorporateValid(@NonNull final Bytes crs, final long nodeId, @NonNull final Bytes signature) {
            requireNonNull(crs);
            requireNonNull(signature);
            if (!crsState.crs().equals(crs)) {
                return;
            }
            final var partyId = partyIds.get(nodeId);
            if (partyId == null) {
                return;
            }
            if (!acceptsConstruction(constructionId)) {
                return;
            }
            final boolean firstPeer;
            Runnable followUp = NO_FOLLOW_UP;
            synchronized (lock) {
                // Read under the lock, so each arrival is timed in order with the threshold crossing and its deadline
                final long nowNanos = nanoClock.getAsLong();
                recordArrivalLocked(nodeId, nowNanos);
                if (terminal != null || (claimed && !holding)) {
                    return;
                }
                if (signatures.putIfAbsent(partyId, signature) != null) {
                    // Each valid signature should only accumulate weight once, so abort on duplicates
                    return;
                }
                firstPeer = nodeId != selfNodeId && firstPeerSignatureNanos.compareAndSet(UNSET_NANOS, nowNanos);
                if (!claimed) {
                    weightOfSignatures += nodeWeights.getOrDefault(nodeId, 0L);
                    // For block hash signing, always require strictly greater than threshold
                    if (weightOfSignatures > thresholdWeight) {
                        followUp = claimLocked(nowNanos);
                    }
                } else if (holdOverLocked(nowNanos)) {
                    // The deadline passed before its timer ran, so a ready ordinary signature need not wait for it
                    followUp = decideLocked();
                } else if (!preferredStarted && preferenceCompleteLocked()) {
                    preferredStarted = true;
                    final var input = preferredInputLocked();
                    followUp = () -> startPreferred(input);
                }
            }
            if (firstPeer) {
                maybeRecordFirstPeerLatency();
            }
            followUp.run();
        }

        /**
         * Records that a node's valid partial signature was timely, if this attempt is still observed and its grace
         * deadline has not passed; a later arrival is never timely, so it teaches nothing more.
         */
        private void recordArrivalLocked(final long nodeId, final long nowNanos) {
            if (timelySigners != null && (deadlineNanos == UNSET_NANOS || nowNanos - deadlineNanos <= 0)) {
                timelySigners.add(nodeId);
            }
        }

        /**
         * Returns what this attempt shows about its signers once its grace deadline has passed, measured from when
         * sufficient weight first arrived, and then forgets its observations; or returns null if the deadline has
         * not yet passed, or the observations are already gone.
         */
        private @Nullable PreferredSignerSets.Settlement settlement(final long nowNanos) {
            synchronized (lock) {
                if (timelySigners == null || deadlineNanos == UNSET_NANOS || nowNanos - deadlineNanos < 0) {
                    return null;
                }
                final var settlement = new PreferredSignerSets.Settlement(
                        constructionId,
                        nodeWeights,
                        thresholdWeight,
                        policy.preference(),
                        timelySigners,
                        requireNonNull(signersAtThreshold),
                        publishedSigners);
                forgetObservationsLocked();
                return settlement;
            }
        }

        /**
         * Whether this attempt ended without ever reaching sufficient weight.
         */
        private boolean abandoned() {
            synchronized (lock) {
                return terminal != null && thresholdNanos == UNSET_NANOS;
            }
        }

        private void forgetObservationsLocked() {
            timelySigners = null;
            signersAtThreshold = null;
            publishedSigners = null;
        }

        /**
         * Ends any hold early; a ready ordinary signature is published at once, and otherwise the first successful
         * result is published as soon as it is ready.
         */
        void releaseHold() {
            final Runnable followUp;
            synchronized (lock) {
                if (terminal != null || !holding || holdEnded) {
                    return;
                }
                holdEnded = true;
                followUp = decideLocked();
            }
            followUp.run();
        }

        /**
         * Claims this attempt's signature now that sufficient weight has arrived, freezing the ordinary aggregation's
         * input and, if the preferred signer set is not yet complete, trying to start a hold with a fixed deadline.
         */
        private @NonNull Runnable claimLocked(final long nowNanos) {
            claimed = true;
            thresholdNanos = nowNanos;
            deadlineNanos = nowNanos + policy.graceNanos();
            if (timelySigners != null) {
                signersAtThreshold = signersOf(signatures.keySet());
            }
            if (policy.prefers() && preferenceCompleteLocked()) {
                // The preferred set is already complete, so its aggregate is the only one needed
                ordinaryIsPreferred = true;
                ordinarySigners = requireNonNull(policy.preference()).nodeIds();
                final var input = preferredInputLocked();
                return () -> runOrdinary(input);
            }
            final var input = Map.copyOf(signatures);
            ordinarySigners = signersOf(input.keySet());
            boolean pressure = false;
            if (policy.mayHold()) {
                switch (tryHold(this, policy.releaseEpoch())) {
                    case HELD -> {
                        // Arm the timer only for what is left, so time spent getting here never extends the hold
                        final long remainingNanos = deadlineNanos - nanoClock.getAsLong();
                        if (remainingNanos <= 0) {
                            endHold(this);
                        } else {
                            try {
                                holdDeadline = scheduler.schedule(this::onHoldDeadline, remainingNanos);
                                holding = true;
                            } catch (RejectedExecutionException e) {
                                endHold(this);
                                pressure = true;
                            }
                        }
                    }
                    case PRESSURE -> pressure = true;
                    case REFUSED -> {
                        // A lifecycle release, runtime disablement, or recent pressure; nothing to add
                    }
                }
                if (!holding) {
                    signingMetrics.recordHoldBypass();
                }
            }
            final boolean underPressure = pressure;
            return () -> {
                if (underPressure) {
                    release(Release.PRESSURE);
                }
                runOrdinary(input);
            };
        }

        private void onHoldDeadline() {
            final Runnable followUp;
            synchronized (lock) {
                // The deadline has passed, so there is nothing left to cancel
                holdDeadline = null;
                if (terminal != null || !holding || holdEnded) {
                    return;
                }
                holdEnded = true;
                followUp = decideLocked();
            }
            followUp.run();
        }

        private void runOrdinary(@NonNull final Map<Integer, Bytes> input) {
            final var outcome = aggregate(
                    () -> aggregateSignatures(constructionId, crsState.crs(), aggregationKey, verificationKey, input));
            final Runnable followUp;
            synchronized (lock) {
                ordinary = outcome;
                followUp = terminal == null ? decideLocked() : discarded(outcome);
            }
            followUp.run();
        }

        private void startPreferred(@NonNull final Map<Integer, Bytes> input) {
            try {
                preferredAggregator.execute(() -> runPreferred(input));
            } catch (RejectedExecutionException e) {
                final Runnable followUp;
                synchronized (lock) {
                    preferred = Outcome.FAILED;
                    followUp = decideLocked();
                }
                followUp.run();
                release(Release.PRESSURE);
            }
        }

        /**
         * Aggregates exactly the preferred signer set, unless the attempt ended while this job was queued.
         * <p>
         * Unlike the ordinary aggregation, this optional work never holds the construction lock, so it can never
         * delay a block start, handoff, or reconnect. Its inputs are immutable copies, and native caches are keyed by
         * their input bytes; its result counts only if this attempt's construction is still accepted once it is
         * ready.
         */
        private void runPreferred(@NonNull final Map<Integer, Bytes> input) {
            final Runnable decided;
            final boolean ended;
            synchronized (lock) {
                // A deadline that passed while this job was queued may already let a ready ordinary signature publish
                decided = decideLocked();
                ended = terminal != null;
            }
            decided.run();
            if (ended) {
                return;
            }
            final var outcome = aggregatePreferred(input);
            if (!outcome.succeeded()) {
                log.warn("Could not aggregate the preferred hinTS signer set for '{}'", blockHash);
            }
            final Runnable followUp;
            synchronized (lock) {
                preferred = outcome;
                followUp = terminal == null ? decideLocked() : discarded(outcome);
            }
            followUp.run();
        }

        private @NonNull Outcome aggregatePreferred(@NonNull final Map<Integer, Bytes> input) {
            if (!acceptsConstruction(constructionId)) {
                return Outcome.FAILED;
            }
            signingMetrics.recordPreferredAggregation();
            final var outcome = aggregate(
                    () -> library.aggregateSignatures(crsState.crs(), aggregationKey, verificationKey, input));
            // A handoff or reconnect may have retired the construction while the aggregation ran
            return acceptsConstruction(constructionId) ? outcome : Outcome.FAILED;
        }

        /**
         * Whether no hold keeps a ready ordinary signature from being published at the given time. A hold is over
         * once released or once its timer runs, but also as soon as its deadline has passed, even if its timer is
         * late.
         */
        private boolean holdOverLocked(final long nowNanos) {
            return !holding || holdEnded || nowNanos - deadlineNanos >= 0;
        }

        /**
         * Decides whether this attempt can end now, given its results so far and whether it is still holding.
         * <ul>
         *     <li>A successful preferred aggregate is published as soon as it is ready, even after the deadline if
         *     the ordinary aggregate is not ready yet.</li>
         *     <li>A successful ordinary aggregate is published once no hold is in effect; a failed preferred
         *     aggregation ends the hold, since there is nothing left to wait for.</li>
         *     <li>A failed ordinary aggregation fails the attempt, unless a preferred aggregation is still running
         *     and the hold is not over; so the failure is reported no later than the hold's deadline.</li>
         * </ul>
         *
         * @return what to do once the lock is released
         */
        private @NonNull Runnable decideLocked() {
            if (terminal != null) {
                return NO_FOLLOW_UP;
            }
            if (preferred != null && preferred.succeeded()) {
                return publishLocked(
                        requireNonNull(preferred.signature()),
                        requireNonNull(policy.preference()).nodeIds(),
                        true);
            }
            if (ordinary == null) {
                return NO_FOLLOW_UP;
            }
            final boolean holdOver = holdOverLocked(nanoClock.getAsLong());
            if (ordinary.succeeded()) {
                if (holdOver || preferred != null) {
                    return publishLocked(
                            requireNonNull(ordinary.signature()), requireNonNull(ordinarySigners), ordinaryIsPreferred);
                }
            } else if (holdOver || !preferredStarted || preferred != null) {
                return failLocked();
            }
            return NO_FOLLOW_UP;
        }

        private @NonNull Runnable publishLocked(
                @NonNull final Bytes signature, @NonNull final Set<Long> signers, final boolean preferredSet) {
            terminal = Terminal.PUBLISHED;
            if (timelySigners != null) {
                publishedSigners = signers;
            }
            ordinarySigners = null;
            final boolean held = holding;
            final long claimedAt = thresholdNanos;
            final boolean discardedOrdinary =
                    preferredSet && !ordinaryIsPreferred && ordinary != null && ordinary.succeeded();
            endHoldLocked();
            return () -> {
                final long nowNanos = nanoClock.getAsLong();
                future.complete(signature);
                signingMetrics.recordSignatureProduced(NANOSECONDS.toMillis(nowNanos - startNanos));
                if (policy.prefers()) {
                    signingMetrics.recordPreferredSetPublication(
                            preferredSet, held ? Math.max(0, nowNanos - claimedAt) : 0);
                }
                if (discardedOrdinary) {
                    signingMetrics.recordDiscardedAggregation();
                }
                signatureReadyNanos.set(nowNanos);
                maybeRecordSignatureReadyLatency();
            };
        }

        private @NonNull Runnable failLocked() {
            terminal = Terminal.FAILED;
            ordinarySigners = null;
            endHoldLocked();
            return () -> future.completeExceptionally(new IllegalStateException(INVALID_AGGREGATE_SIGNATURE_MESSAGE));
        }

        /**
         * Ends this attempt without a result; an ordinary signature it was holding is never published.
         */
        private @NonNull Runnable cancelLocked() {
            terminal = Terminal.CANCELLED;
            ordinarySigners = null;
            endHoldLocked();
            return ordinary == null ? NO_FOLLOW_UP : discarded(ordinary);
        }

        private @NonNull Runnable discarded(@NonNull final Outcome outcome) {
            return outcome.succeeded() ? signingMetrics::recordDiscardedAggregation : NO_FOLLOW_UP;
        }

        private void endHoldLocked() {
            if (holdDeadline != null) {
                holdDeadline.cancel(false);
                holdDeadline = null;
            }
            if (holding) {
                holding = false;
                holdEnded = true;
                endHold(this);
            }
        }

        private void expire(@NonNull final Consumer<Signing> onExpiry) {
            final boolean expired;
            final int numSignatures;
            final Set<Integer> parties;
            final long weight;
            final Runnable followUp;
            synchronized (lock) {
                expired = terminal == null;
                numSignatures = signatures.size();
                parties = Set.copyOf(signatures.keySet());
                weight = weightOfSignatures;
                followUp = expired ? cancelLocked() : NO_FOLLOW_UP;
            }
            if (expired) {
                log.warn(
                        "Completing signing attempt on '{}' without obtaining a signature (had {} from parties {} for total weight {}/{} required)",
                        blockHash,
                        numSignatures,
                        parties,
                        weight,
                        thresholdWeight);
                signingMetrics.recordAttemptCompletedWithoutSignature();
                future.cancel(false);
                followUp.run();
            }
            onExpiry.accept(this);
        }

        /**
         * Runs the given aggregation of partial signatures, and verifies its result if so configured; never throws,
         * so a claimed aggregation always leads to an outcome.
         */
        private @NonNull Outcome aggregate(@NonNull final Supplier<Bytes> aggregation) {
            try {
                final var aggregatedSignature = aggregation.get();
                final boolean valid = aggregatedSignature != null
                        && (!validateSignature
                                || library.verifyAggregate(
                                        aggregatedSignature,
                                        blockHash,
                                        verificationKey,
                                        verificationFraction.numerator(),
                                        verificationFraction.denominator()));
                return valid ? new Outcome(aggregatedSignature) : Outcome.FAILED;
            } catch (RuntimeException e) {
                log.warn("Failed to aggregate hinTS partial signatures on '{}'", blockHash, e);
                return Outcome.FAILED;
            }
        }

        private boolean preferenceCompleteLocked() {
            final var preference = policy.preference();
            if (preference == null) {
                return false;
            }
            for (final var nodeId : preference.nodeIds()) {
                final var partyId = partyIds.get(nodeId);
                if (partyId == null || !signatures.containsKey(partyId)) {
                    return false;
                }
            }
            return true;
        }

        private @NonNull Map<Integer, Bytes> preferredInputLocked() {
            final Map<Integer, Bytes> input = new HashMap<>();
            for (final var nodeId : requireNonNull(policy.preference()).nodeIds()) {
                final var partyId = requireNonNull(partyIds.get(nodeId));
                input.put(partyId, requireNonNull(signatures.get(partyId)));
            }
            return Map.copyOf(input);
        }

        private @NonNull Set<Long> signersOf(@NonNull final Set<Integer> partiesSigned) {
            final Set<Long> signers = new HashSet<>();
            partyIds.forEach((nodeId, partyId) -> {
                if (partiesSigned.contains(partyId)) {
                    signers.add(nodeId);
                }
            });
            return Set.copyOf(signers);
        }

        /**
         * How the preferred signer set observes this attempt.
         */
        private final class Observer implements PreferredSignerSets.LocalAttempt {
            @Override
            public @Nullable PreferredSignerSets.Settlement settle(final long nowNanos) {
                return settlement(nowNanos);
            }

            @Override
            public boolean isAbandoned() {
                return abandoned();
            }

            @Override
            public void forgetObservations() {
                synchronized (lock) {
                    forgetObservationsLocked();
                }
            }
        }

        /**
         * Once both this node's submission and the first peer partial signature are known, records either the
         * latency between them or, if the peer signature arrived first, by how much it led this node.
         */
        private void maybeRecordFirstPeerLatency() {
            final long submittedAt = localSubmissionNanos.get();
            final long firstPeerAt = firstPeerSignatureNanos.get();
            if (submittedAt == UNSET_NANOS
                    || firstPeerAt == UNSET_NANOS
                    || !firstPeerLatencyRecorded.compareAndSet(false, true)) {
                return;
            }
            final long deltaNanos = firstPeerAt - submittedAt;
            if (deltaNanos >= 0) {
                signingMetrics.recordSubmitToFirstPeerSignature(deltaNanos);
            } else {
                signingMetrics.recordPeerSignatureBeforeSubmit(-deltaNanos);
            }
        }

        /**
         * Once both this node's submission and the aggregated signature are known, records either the latency
         * between them or, if the signature was aggregated from peer signatures first, by how much it led this node.
         */
        private void maybeRecordSignatureReadyLatency() {
            final long submittedAt = localSubmissionNanos.get();
            final long readyAt = signatureReadyNanos.get();
            if (submittedAt == UNSET_NANOS
                    || readyAt == UNSET_NANOS
                    || !signatureReadyLatencyRecorded.compareAndSet(false, true)) {
                return;
            }
            final long deltaNanos = readyAt - submittedAt;
            if (deltaNanos >= 0) {
                signingMetrics.recordSubmitToProofReady(deltaNanos);
            } else {
                signingMetrics.recordThresholdBeforeSubmit(-deltaNanos);
            }
        }
    }
}
