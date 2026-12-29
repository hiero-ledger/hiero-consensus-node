// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.node.app.service.clpr.ClprChannelLifecycle;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.clpr.impl.ClprStateProofManager;
import com.hedera.node.app.service.clpr.impl.ReadableEndpointManifestStoreImpl;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.LongGauge;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.State;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Manages the outbound sync loop for all active CLPR channels. The manager
 * periodically scans channels for pending outbound messages and initiates
 * sync calls to peer endpoints.
 *
 * <p><b>Threads.</b> One timer thread fires every channel's sync tick and reads the channel index; it never runs a
 * sync. Syncs run on a separate worker pool, so a sync blocked on a peer that never answers cannot delay any tick. Each
 * channel's first tick comes after a random part of the sync interval, so the nodes of a network, which all activate a
 * channel in the same round, do not all sync it at the same moment.
 *
 * <p><b>Slots.</b> At most one outbound sync per channel runs at a time, so a channel holds at most one slot. A sync
 * takes one of {@code clpr.maxConcurrentSyncs} slots. Once it has run for {@code clpr.syncSlowThreshold}, it moves to
 * one of {@code clpr.maxSlowSyncs} slots for slow syncs, if one is free, and gives its slot back. So peers that never
 * answer hold the slow slots, until their syncs reach {@code clpr.syncTimeoutSeconds}, and other channels keep syncing.
 * A tick that finds no free slot skips its channel, which syncs on a later tick.
 *
 * <p>State is read from the latest immutable state via the state accessor.
 * All writes happen through standard consensus (submitBundle HAPI transaction).
 *
 * <p>The registry of Channels to sync is in-memory; {@link #start()} rebuilds it from state, handlers then report
 * Channels that activate, and a sync tick drops a Channel once it sees it CLOSED.
 *
 * <p><b>Metrics.</b> In the {@code clpr} category: the outbound syncs running ({@code outboundSyncsRunning}), those of
 * them on a slow slot ({@code outboundSyncsSlow}), the ticks that found no free slot
 * ({@code outboundSyncsSkippedNoSlot}), and this ledger's messages waiting for their peers' acknowledgement, summed over
 * the channels this node syncs as their last ticks read them ({@code outboundQueueDepth}).
 */
@Singleton
public class ClprChannelManager implements ClprChannelLifecycle {
    private static final Logger logger = LogManager.getLogger(ClprChannelManager.class);

    /** Logs failed channel index reads at most once a minute, as a failed read is retried every second. */
    private static final RateLimitedLogger indexReadFailureLogger =
            new RateLimitedLogger(logger, Time.getCurrent(), Duration.ofMinutes(1));

    static final long DEFAULT_SYNC_INTERVAL_MS = 1000L;

    /** How long to wait before retrying a channel index read that failed. */
    static final long INDEX_READ_RETRY_DELAY_MS = 1000L;

    /** How long an idle worker thread waits for a sync before it exits. */
    private static final long IDLE_WORKER_KEEP_ALIVE_SECONDS = 60L;

    private static final String METRIC_CATEGORY = "clpr";

    /** The longest delay the timer can take: in nanoseconds, it must fit in a long. */
    private static final Duration MAX_SCHEDULABLE_DELAY = Duration.ofNanos(Long.MAX_VALUE);

    private final ConfigProvider configProvider;
    private final Supplier<AutoCloseableWrapper<State>> stateAccessor;
    /** Fires the sync ticks and reads the channel index; runs no sync. */
    private final ScheduledExecutorService scheduler;
    /** Runs the syncs, at most one per slot. */
    private final ExecutorService workers;

    private final Semaphore syncSemaphore;
    private final Semaphore slowSyncSemaphore;
    private final int maxSlowSyncs;
    private final AtomicInteger runningSyncs = new AtomicInteger();
    private final Set<String> ongoingChannelSyncs = ConcurrentHashMap.newKeySet();
    private final ClprSynchronizer synchronizer;
    private final ClprEndpointClientCache clientCache;
    private final ClprStateProofManager stateProofManager;

    private final IntegerGauge syncsRunning;
    private final IntegerGauge slowSyncsRunning;
    private final Counter syncsSkippedNoSlot;
    private final LongGauge outboundQueueDepth;

    /** This ledger's messages waiting for each channel's peer, as the channel's last tick read them. */
    private final Map<Bytes, Long> outboundQueueDepths = new ConcurrentHashMap<>();

    /** The sum of {@link #outboundQueueDepths}. */
    private final AtomicLong totalOutboundQueueDepth = new AtomicLong();

    private volatile boolean started = false;

    /** Consecutive failed channel index reads; reset when a read succeeds. Only used on the sync scheduler. */
    private int failedIndexReads = 0;

    /** Per-channel outbound sync timers, used to cancel ticks on channel close or re-activation. */
    private final Map<Bytes, ScheduledFuture<?>> channelSyncFutures = new ConcurrentHashMap<>();

    /**
     * Local registry of known channel IDs. Populated from state observations
     * during sync ticks and from external registration events.
     */
    private final Set<Bytes> knownChannelIds = ConcurrentHashMap.newKeySet();

    /**
     * Per-channel cache of the peer's most recently reported view of <em>this</em> ledger's
     * endpoint-manifest version (fed from inbound {@code ClprQueueMetadata.endpoint_manifest_version}
     * via {@link #recordPeerObservedManifestVersion}). Compared against the local
     * {@code ClprEndpointManifest.version()} at outbound-sync time to gate manifest-proof emission
     * (see #335). Node-local and in-memory by design — NOT consensus state; an absent entry is
     * treated as version {@code 0} (peer assumed maximally stale), so the first outbound cycle after
     * a local manifest advance proactively pushes the proof, then stops once the peer reports it
     * caught up.
     */
    private final Map<Bytes, Long> peerObservedManifestVersions = new ConcurrentHashMap<>();

    @Inject
    public ClprChannelManager(
            @NonNull final ConfigProvider configProvider,
            @NonNull final Supplier<AutoCloseableWrapper<State>> stateAccessor,
            @NonNull final ClprSynchronizer synchronizer,
            @NonNull final ClprEndpointClientCache clientCache,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final Metrics metrics) {
        this.configProvider = requireNonNull(configProvider);
        this.stateAccessor = requireNonNull(stateAccessor);
        this.synchronizer = requireNonNull(synchronizer);
        this.clientCache = requireNonNull(clientCache);
        this.stateProofManager = requireNonNull(stateProofManager);
        requireNonNull(metrics);
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        this.syncSemaphore = new Semaphore(clprConfig.maxConcurrentSyncs());
        this.maxSlowSyncs = clprConfig.maxSlowSyncs();
        this.slowSyncSemaphore = new Semaphore(maxSlowSyncs);
        final var timer = new ScheduledThreadPoolExecutor(
                1, Thread.ofPlatform().name("clpr-sync-timer").daemon(true).factory());
        // A sync that ends before it is slow cancels its check, which then leaves the queue
        timer.setRemoveOnCancelPolicy(true);
        this.scheduler = timer;
        // Every running sync holds a slot, so the pool never needs more threads than there are slots. A sync handed
        // over just as another gives its slot back can wait in the queue for that thread to finish.
        final int workerThreads = Math.max(1, clprConfig.maxConcurrentSyncs() + maxSlowSyncs);
        final var workerPool = new ThreadPoolExecutor(
                workerThreads,
                workerThreads,
                IDLE_WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                Thread.ofPlatform().name("clpr-sync-worker-", 0).daemon(true).factory());
        workerPool.allowCoreThreadTimeOut(true);
        this.workers = workerPool;
        syncsRunning = metrics.getOrCreate(new IntegerGauge.Config(METRIC_CATEGORY, "outboundSyncsRunning")
                .withDescription("Outbound CLPR syncs running"));
        slowSyncsRunning = metrics.getOrCreate(new IntegerGauge.Config(METRIC_CATEGORY, "outboundSyncsSlow")
                .withDescription("Outbound CLPR syncs running past clpr.syncSlowThreshold, on a slot for slow syncs"));
        syncsSkippedNoSlot = metrics.getOrCreate(new Counter.Config(METRIC_CATEGORY, "outboundSyncsSkippedNoSlot")
                .withDescription("Outbound CLPR sync ticks skipped because every sync slot was taken"));
        outboundQueueDepth = metrics.getOrCreate(new LongGauge.Config(METRIC_CATEGORY, "outboundQueueDepth")
                .withDescription("This ledger's CLPR messages not yet acknowledged by their peers, summed over the "
                        + "channels this node syncs, as their last sync ticks read them"));
    }

    /**
     * Starts the sync orchestration loop. Called each time the platform becomes active; only the first call has an
     * effect, as handlers keep reporting Channels that activate while the platform is not active. A reconnect builds a
     * new manager.
     *
     * <p>Registers every Channel in the channel index of the latest state. After a restart or a reconnect, Channels
     * that are already syncable never re-trigger {@link #onChannelActivated}; without this they would never sync.
     */
    public void start() {
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            logger.info("CLPR is disabled, sync orchestrator will not start");
            return;
        }
        if (started) {
            return;
        }
        started = true;
        // Read the channel index on the sync scheduler, not on the platform status thread that calls start()
        scheduler.execute(this::registerIndexedChannels);
        logger.info(
                "CLPR sync orchestrator started (maxConcurrentSyncs={}, maxSlowSyncs={})",
                clprConfig.maxConcurrentSyncs(),
                clprConfig.maxSlowSyncs());
    }

    /**
     * Schedules ticks for the registered channels that have none yet; they would otherwise never tick and never
     * exchange messages. A channel that already has a tick keeps it.
     */
    private void scheduleKnownChannelTicks() {
        for (final var channelId : knownChannelIds) {
            if (!started || scheduler.isShutdown()) {
                return;
            }
            channelSyncFutures.computeIfAbsent(channelId, this::scheduleTick);
        }
    }

    /**
     * Registers every Channel in the channel index of the latest state, and schedules their ticks. If the state is
     * unavailable or cannot be read, leaves the registry as it is and retries after
     * {@link #INDEX_READ_RETRY_DELAY_MS}, until a read succeeds or the manager stops.
     */
    void registerIndexedChannels() {
        if (!started) {
            return;
        }
        try (final var wrappedState = stateAccessor.get()) {
            final var state = wrappedState == null ? null : wrappedState.get();
            if (state != null) {
                final var channelStore = new ReadableStoreFactoryImpl(state).readableStore(ReadableChannelStore.class);
                final var channelIds = channelStore.syncableChannelIds();
                int registered = 0;
                for (final var channelId : channelIds) {
                    if (knownChannelIds.add(channelId)) {
                        registered++;
                    }
                }
                logger.info(
                        "CLPR registered {} of {} indexed channel(s), last index number {}, after {} failed read(s)",
                        registered,
                        channelIds.size(),
                        channelStore.lastIndexNum(),
                        failedIndexReads);
                failedIndexReads = 0;
                scheduleKnownChannelTicks();
                return;
            }
        } catch (final Exception e) {
            indexReadFailureLogger.warn(
                    MarkerManager.getMarker("CLPR"),
                    "Failed to read the CLPR channel index ({} consecutive failure(s)); will retry",
                    failedIndexReads + 1,
                    e);
        }
        failedIndexReads++;
        if (started && !scheduler.isShutdown()) {
            scheduler.schedule(this::registerIndexedChannels, INDEX_READ_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Schedules a fixed-delay sync tick for a single channel at the default interval. The first tick comes after the
     * interval plus a random part of it, so the nodes of a network, which activate a channel in the same round, spread
     * their syncs of it over the interval instead of starting them together.
     */
    private ScheduledFuture<?> scheduleTick(@NonNull final Bytes channelId) {
        final long offsetMs = ThreadLocalRandom.current().nextLong(DEFAULT_SYNC_INTERVAL_MS);
        return scheduler.scheduleWithFixedDelay(
                () -> syncChannel(channelId),
                DEFAULT_SYNC_INTERVAL_MS + offsetMs,
                DEFAULT_SYNC_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    /**
     * Stops the sync orchestrator gracefully.
     */
    public void stop() {
        started = false;
        if (!configProvider.getConfiguration().getConfigData(ClprConfig.class).enabled()) {
            scheduler.shutdownNow();
            workers.shutdownNow();
            clientCache.close();
            return;
        }
        shutdownGracefully(scheduler);
        shutdownGracefully(workers);
        clientCache.close();
        logger.info("CLPR sync orchestrator stopped");
    }

    private static void shutdownGracefully(@NonNull final ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    /**
     * Single tick of one Channel's sync timer. Looks up the Channel in the latest
     * committed state and, if it is active with pending outbound messages, initiates a sync.
     *
     * @param channelId the Channel this tick fires for
     */
    void syncChannel(@NonNull final Bytes channelId) {
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return;
        }
        try (final var wrappedState = stateAccessor.get()) {
            final var state = wrappedState == null ? null : wrappedState.get();
            if (state == null) {
                return;
            }
            final var storeFactory = new ReadableStoreFactoryImpl(state);
            final var channelStore = storeFactory.readableStore(ReadableChannelStore.class);
            final var channel = channelStore.getChannel(channelId);
            if (channel == null) {
                // Registration can precede round commit. Check the next committed state on the next tick.
                return;
            }
            if (channel.status() == ClprChannelStatus.CLOSED) {
                // Cancel the timer once closure is visible in committed state.
                logger.info("CLPR sync: removing CLOSED channel {}", channelId.toHex());
                unscheduleChannel(channelId);
                return;
            }
            // Dial targets come from Channel.endpoint_manifest.endpoints() — populated at
            // ClprCreateChannel time from the required manifest proof — with no config
            // fallback (spec §4.7).
            initiateSync(channel);
        } catch (final Exception e) {
            logger.error("Error during CLPR sync for channel {}", channelId.toHex(), e);
        }
    }

    /**
     * Initiates an outbound sync for a specific channel. Called by the sync tick
     * or by external triggers when a channel is known to have pending messages.
     *
     * @param channel   the channel metadata
     */
    public void initiateSync(@NonNull final ClprChannel channel) {
        requireNonNull(channel);
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return;
        }
        final String channelId = channel.channelId().toHex();

        // Skip if channel is CLOSED or PENDING (no syncing allowed in either state)
        if (channel.status() == ClprChannelStatus.CLOSED || channel.status() == ClprChannelStatus.PENDING) {
            logger.debug(
                    "[CLPR-SYNC-MANAGER] skipping ineligible channel conn={} status={}", channelId, channel.status());
            return;
        }
        recordOutboundQueueDepth(channel);

        // Skip only when there is no pending outbound work. "Pending work" is either queued
        // messages, a closing handshake, OR a local manifest advance the peer has not yet observed. A moved endpoint
        // must propagate even with an empty message queue, or peers stay stuck dialing the
        // obsolete address.
        final boolean noQueuedMessages = channel.nextMessageId() - 1 <= channel.ackedMessageId();
        final long peerObservedManifestVersion = peerObservedManifestVersions.getOrDefault(channel.channelId(), 0L);
        final boolean manifestStaleOnPeer = readLocalManifestVersion() > peerObservedManifestVersion;
        final boolean closing =
                channel.status() == ClprChannelStatus.CLOSING || channel.status() == ClprChannelStatus.DRAINED;
        if (noQueuedMessages && !manifestStaleOnPeer && !closing) {
            logger.debug(
                    "[CLPR-SYNC-MANAGER] skipping — no queued messages and peer manifest current conn={} "
                            + "nextMsgId={} ackedMsgId={} peerObservedManifestVersion={}",
                    channelId,
                    channel.nextMessageId(),
                    channel.ackedMessageId(),
                    peerObservedManifestVersion);
            return;
        }

        // Resolve the dial-target list from Channel.endpoint_manifest.endpoints() (spec §4.7, the
        // authoritative cached peer manifest), populated at ClprCreateChannel time from the required
        // manifest proof. A cached manifest may legitimately have no endpoints yet (e.g. the peer's
        // genesis placeholder); until a later manifest update there is nothing to dial, so skip before
        // taking a sync slot rather than dispatching a sync that can only warn and return every tick.
        final List<ClprEndpoint> providedEndpoints = resolveDialTargets(channel);
        if (providedEndpoints.isEmpty()) {
            logger.debug("[CLPR-SYNC-MANAGER] skipping — cached peer manifest has no dial targets conn={}", channelId);
            return;
        }

        // Skip if already syncing this channel: a channel holds at most one slot
        if (!ongoingChannelSyncs.add(channelId)) {
            logger.debug("[CLPR-SYNC-MANAGER] skipping already running sync conn={}", channelId);
            return;
        }

        // Try to acquire a sync slot.
        // This semaphore ensures only a limited number of sync operations are performed concurrently.
        if (!syncSemaphore.tryAcquire()) {
            // The channel is synced again on a later cycle
            logger.debug("Max concurrent sync reached, skipping sync for channel {}", channelId);
            syncsSkippedNoSlot.increment();
            ongoingChannelSyncs.remove(channelId);
            return;
        }

        // Hand the dial targets to the synchronizer, along with the local ClprEndpointManifest.version()
        // so it can decide whether to embed a manifest proof in the outbound bundle (see #335).
        final var run = new SyncRun();
        syncsRunning.set(runningSyncs.incrementAndGet());
        try {
            workers.execute(() -> {
                try {
                    final long localManifestVersion = readLocalManifestVersion();
                    this.synchronizer.synchronize(
                            channel, providedEndpoints, localManifestVersion, peerObservedManifestVersion);
                } catch (final Exception e) {
                    logger.error("Sync failed for channel {}", channelId, e);
                } finally {
                    run.finish();
                    ongoingChannelSyncs.remove(channelId);
                }
            });
        } catch (final RejectedExecutionException e) {
            // The manager is stopping
            run.finish();
            ongoingChannelSyncs.remove(channelId);
            return;
        }
        scheduleSlowCheck(run, clprConfig.syncSlowThreshold());
    }

    /**
     * Moves {@code run} to a slot for slow syncs once it has run for {@code threshold}, if it is still running then.
     * A zero or negative threshold, or no slot for slow syncs, keeps every sync on its slot.
     */
    private void scheduleSlowCheck(@NonNull final SyncRun run, @NonNull final Duration threshold) {
        if (!threshold.isPositive() || maxSlowSyncs == 0 || threshold.compareTo(MAX_SCHEDULABLE_DELAY) > 0) {
            return;
        }
        try {
            run.slowCheck = scheduler.schedule(run::moveToSlowSlot, threshold.toNanos(), TimeUnit.NANOSECONDS);
            if (run.slot.get() == Slot.NONE) {
                // The sync ended before its check was recorded
                run.slowCheck.cancel(false);
            }
        } catch (final RejectedExecutionException e) {
            // The manager is stopping; the sync keeps its slot until it ends
        }
    }

    /** Records {@code channel}'s messages that wait for the peer's acknowledgement, for {@code outboundQueueDepth}. */
    private void recordOutboundQueueDepth(@NonNull final ClprChannel channel) {
        final long depth = Math.max(0L, channel.nextMessageId() - 1 - channel.ackedMessageId());
        outboundQueueDepths.compute(channel.channelId(), (ignored, previous) -> {
            totalOutboundQueueDepth.addAndGet(depth - (previous == null ? 0L : previous));
            return depth;
        });
        outboundQueueDepth.set(totalOutboundQueueDepth.get());
    }

    /** Forgets {@code channelId}'s messages waiting for the peer, for {@code outboundQueueDepth}. */
    private void forgetOutboundQueueDepth(@NonNull final Bytes channelId) {
        outboundQueueDepths.computeIfPresent(channelId, (ignored, previous) -> {
            totalOutboundQueueDepth.addAndGet(-previous);
            return null;
        });
        outboundQueueDepth.set(totalOutboundQueueDepth.get());
    }

    private int slowSyncsRunningCount() {
        return maxSlowSyncs - slowSyncSemaphore.availablePermits();
    }

    /**
     * Resolves the dial-target list for {@code channel} from its cached endpoint manifest.
     * Returns an unmodifiable list (possibly empty); never {@code null}.
     */
    @NonNull
    private List<ClprEndpoint> resolveDialTargets(@NonNull final ClprChannel channel) {
        return channel.hasEndpointManifest()
                ? List.copyOf(channel.endpointManifestOrThrow().endpoints())
                : List.of();
    }

    /**
     * Reads the current {@code ClprEndpointManifest.version()} from the latest immutable
     * state. Returns 0 when state is unavailable — the sync tick still runs; the peer will
     * be reported as up-to-date and no manifest proof is embedded (the next tick with state
     * available will re-evaluate).
     */
    private long readLocalManifestVersion() {
        try (final var wrappedState = stateAccessor.get()) {
            final var state = wrappedState == null ? null : wrappedState.get();
            if (state == null) {
                return 0L;
            }
            final var manifestStore = new ReadableEndpointManifestStoreImpl(state.getReadableStates(ClprService.NAME));
            return manifestStore.get().version();
        } catch (final Exception e) {
            logger.warn("Failed to read local ClprEndpointManifest.version(); falling back to 0", e);
            return 0L;
        }
    }

    /**
     * Registers a channel ID in the local registry. Called when a channel
     * is observed (e.g., during submit_bundle handling).
     *
     * @param channelId the 32-byte channel ID
     */
    public void registerChannel(@NonNull final Bytes channelId) {
        requireNonNull(channelId);
        knownChannelIds.add(channelId);
    }

    /**
     * Registers the channel and schedules its outbound sync timer at the default interval.
     * If the orchestrator has not started (CLPR disabled or pre-start), only the registry is
     * updated; no timer is scheduled.
     */
    @Override
    public void onChannelActivated(@NonNull final Bytes channelId) {
        registerChannel(channelId);
        if (!started || scheduler.isShutdown()) {
            return;
        }
        final var prior = channelSyncFutures.put(channelId, scheduleTick(channelId));
        if (prior != null) {
            prior.cancel(false);
        }
    }

    /**
     * @return unmodifiable set of known channel IDs
     */
    public Set<Bytes> knownChannelsIds() {
        return Collections.unmodifiableSet(knownChannelIds);
    }

    /** Cancels a channel's sync timer (if any) and removes it from all local registries. */
    private void unscheduleChannel(@NonNull final Bytes channelId) {
        final var future = channelSyncFutures.remove(channelId);
        if (future != null) {
            future.cancel(false);
        }
        stateProofManager.forgetManifestOffer(channelId);
        forgetOutboundQueueDepth(channelId);
        if (knownChannelIds.remove(channelId)) {
            peerObservedManifestVersions.remove(channelId);
            logger.debug("Removed channel {} from local registry", channelId.toHex());
        }
    }

    /**
     * Records the peer's reported cache of our manifest version (see #335). Node-local, in-memory,
     * last-write-wins per channel; consumed at outbound-sync time by {@link #initiateSync}.
     */
    @Override
    public void recordPeerObservedManifestVersion(@NonNull final Bytes channelId, final long peerObservedVersion) {
        requireNonNull(channelId);
        peerObservedManifestVersions.put(channelId, peerObservedVersion);
    }

    /**
     * Returns the peer's last-reported cache of our manifest version for {@code channelId}
     * (see #335), or {@code 0} if none has been recorded yet. This is the same node-local signal
     * consumed by {@link #initiateSync} on the outbound path; the inbound responder reads it to
     * decide whether to embed our manifest for a peer whose cached view of us is behind.
     */
    public long peerObservedManifestVersion(@NonNull final Bytes channelId) {
        requireNonNull(channelId);
        return peerObservedManifestVersions.getOrDefault(channelId, 0L);
    }

    /**
     * Checks if the channel manager is currently started.
     *
     * @return true if the channel manager is started, false otherwise
     */
    public boolean started() {
        return started && !scheduler.isShutdown();
    }

    @VisibleForTesting
    ScheduledExecutorService scheduler() {
        return this.scheduler;
    }

    @VisibleForTesting
    ScheduledFuture<?> syncTickFuture(@NonNull final Bytes channelId) {
        return channelSyncFutures.get(channelId);
    }

    /** The slot a running sync holds. */
    private enum Slot {
        /** One of {@code clpr.maxConcurrentSyncs}. */
        REGULAR,
        /** One of {@code clpr.maxSlowSyncs}. */
        SLOW,
        /** None; the sync has ended. */
        NONE
    }

    /**
     * One running sync and the slot it holds. The worker ends it, and the timer may move it to a slot for slow syncs
     * first; whichever comes second sees the other's change, so each slot is given back exactly once.
     */
    private final class SyncRun {
        private final AtomicReference<Slot> slot = new AtomicReference<>(Slot.REGULAR);

        /** The timer's check that moves this sync to a slot for slow syncs, if one is scheduled. */
        @Nullable
        private volatile ScheduledFuture<?> slowCheck;

        /** Runs on the timer: moves a sync still on its regular slot to a free slot for slow syncs. */
        void moveToSlowSlot() {
            if (!slowSyncSemaphore.tryAcquire()) {
                return;
            }
            if (slot.compareAndSet(Slot.REGULAR, Slot.SLOW)) {
                syncSemaphore.release();
                slowSyncsRunning.set(slowSyncsRunningCount());
            } else {
                // The sync ended meanwhile
                slowSyncSemaphore.release();
            }
        }

        /** Runs once the sync ends: gives back the slot it holds, and cancels its check if it has not run. */
        void finish() {
            final var check = slowCheck;
            if (check != null) {
                check.cancel(false);
            }
            switch (slot.getAndSet(Slot.NONE)) {
                case REGULAR -> syncSemaphore.release();
                case SLOW -> {
                    slowSyncSemaphore.release();
                    slowSyncsRunning.set(slowSyncsRunningCount());
                }
                case NONE -> {
                    // Already given back
                }
            }
            syncsRunning.set(runningSyncs.decrementAndGet());
        }
    }
}
