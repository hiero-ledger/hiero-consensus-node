// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.node.app.hapi.utils.throttles.DeterministicThrottle;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Node-local limits on the work that callers of this node's CLPR {@code sync} RPC can start.
 *
 * <p>A stream must first be admitted. {@link #tryAdmit} returns a {@link Permit} only while the node-wide and
 * per-source stream limits have room, and the permit holds its slot until it is closed. The permit then charges the
 * stream's costly work before that work starts: local verifier calls, each of which may use up to
 * {@code clpr.verifierGasLimit} gas, and bundles this node builds in reply. Each charge must fit a per-second budget for
 * the node, for the channel, and for the source, or nothing is charged and the caller skips the work.
 *
 * <p>A verifier call is charged in full, never refunded by the gas it reports: the EVM reports at least
 * {@code 100 - contracts.maxRefundPercentOfGasLimit} percent of the gas limit as used, so a refund could return little,
 * and reported gas does not track the CPU that system contracts cost.
 *
 * <p>A source is the caller's IPv4 address or IPv6 /64. Per-source limits skip loopback callers, which share this
 * host's trust boundary, and on which a local test network runs all of its nodes; node-wide and per-channel limits still
 * apply to them.
 *
 * <p>The node's own outbound syncs are not charged here. This node's sync schedule bounds them, and they keep channels
 * moving in both directions while inbound budgets are exhausted.
 *
 * <p>Every decision updates metrics in the {@code clpr} category. Refused streams are summarized at WARN, and budget
 * denials at INFO, at most once a minute each; an exhausted budget is the intended response to load, not a fault.
 *
 * <p>Thread-safe.
 */
public final class ClprInboundSyncLimits {
    private static final Logger logger = LogManager.getLogger(ClprInboundSyncLimits.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    /** Most channels, and most sources, whose budgets are tracked; the least recently used are dropped beyond this. */
    @VisibleForTesting
    static final int MAX_TRACKED_KEYS = 1024;

    /** Why a stream was refused. */
    public enum Rejection {
        /** The node-wide stream limit is full. */
        NODE_LIMIT,
        /** The caller's source already holds its limit of streams. */
        SOURCE_LIMIT
    }

    private final ConfigProvider configProvider;
    private final LongSupplier nanoClock;

    // Guarded by this
    private int openStreams;
    private final Map<String, Integer> openStreamsBySource = new HashMap<>();
    private final Budgets verificationBudgets = new Budgets();
    private final Budgets bundleBuildBudgets = new Budgets();

    private final IntegerGauge streamsOpen;
    private final Map<Rejection, Counter> streamsRejected = new HashMap<>();
    private final Map<Rejection, RateLimitedLogger> rejectionLogs = new HashMap<>();
    private final Counter verificationsStarted;
    private final Counter verificationsDenied;
    private final Counter bundleBuildsStarted;
    private final Counter bundleBuildsDenied;
    private final RateLimitedLogger verificationDenialLog;
    private final RateLimitedLogger buildDenialLog;

    /**
     * Creates the limits, read from {@code clpr} configuration on every decision so updates apply at once.
     *
     * @param configProvider supplies the current limits
     * @param metrics where the limits report admissions, charges and denials
     */
    public ClprInboundSyncLimits(@NonNull final ConfigProvider configProvider, @NonNull final Metrics metrics) {
        this(configProvider, metrics, System::nanoTime);
    }

    @VisibleForTesting
    ClprInboundSyncLimits(
            @NonNull final ConfigProvider configProvider,
            @NonNull final Metrics metrics,
            @NonNull final LongSupplier nanoClock) {
        this.configProvider = requireNonNull(configProvider);
        this.nanoClock = requireNonNull(nanoClock);
        requireNonNull(metrics);
        streamsOpen = metrics.getOrCreate(new IntegerGauge.Config("clpr", "inboundSyncStreamsOpen")
                .withDescription("Inbound CLPR sync streams currently admitted"));
        for (final var rejection : Rejection.values()) {
            streamsRejected.put(
                    rejection,
                    metrics.getOrCreate(new Counter.Config(
                                    "clpr", "inboundSyncStreamsRejected_" + metricSuffix(rejection))
                            .withDescription("Inbound CLPR sync streams refused at admission for this reason")));
            rejectionLogs.put(rejection, summaryLog());
        }
        verificationsStarted = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerifications")
                .withDescription("Local verifier calls for bundles received on inbound CLPR sync streams"));
        verificationsDenied = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerificationsDenied")
                .withDescription("Inbound CLPR bundles not verified because a verification budget was exhausted"));
        bundleBuildsStarted = metrics.getOrCreate(new Counter.Config("clpr", "inboundBundleBuilds")
                .withDescription("Bundles built in reply to inbound CLPR sync streams"));
        bundleBuildsDenied = metrics.getOrCreate(new Counter.Config("clpr", "inboundBundleBuildsDenied")
                .withDescription("Replies to inbound CLPR sync streams sent without a bundle because a build budget "
                        + "was exhausted"));
        verificationDenialLog = summaryLog();
        buildDenialLog = summaryLog();
    }

    /**
     * Returns the source a caller is limited by.
     *
     * @param remoteAddress the caller's transport address, if known
     * @return the caller's IPv4 address or IPv6 /64; {@code null} for a loopback caller, which per-source limits skip;
     *     or {@code "unknown"} when the transport reports no IP address
     */
    @Nullable
    public static String sourceOf(@Nullable final SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress socketAddress) || socketAddress.getAddress() == null) {
            return "unknown";
        }
        final var address = unmapped(socketAddress.getAddress());
        if (address.isLoopbackAddress()) {
            return null;
        }
        if (address instanceof Inet6Address) {
            return HexFormat.of().formatHex(address.getAddress(), 0, 8) + "::/64";
        }
        return address.getHostAddress();
    }

    /**
     * Admits a stream from {@code source} if the node-wide and per-source stream limits have room.
     *
     * @param source the caller's source from {@link #sourceOf}, or {@code null} to skip the per-source limit
     * @return the stream's permit, which the caller must close when the stream ends; or {@code null} if refused
     */
    @Nullable
    public Permit tryAdmit(@Nullable final String source) {
        final var config = clprConfig();
        final Rejection rejection;
        synchronized (this) {
            if (openStreams >= config.inboundSyncMaxStreams()) {
                rejection = Rejection.NODE_LIMIT;
            } else if (source != null
                    && openStreamsBySource.getOrDefault(source, 0) >= config.inboundSyncMaxStreamsPerSource()) {
                rejection = Rejection.SOURCE_LIMIT;
            } else {
                openStreams++;
                if (source != null) {
                    openStreamsBySource.merge(source, 1, Integer::sum);
                }
                streamsOpen.set(openStreams);
                return new Permit(source);
            }
        }
        streamsRejected.get(rejection).increment();
        logger.debug("[CLPR-STREAM-INBOUND] refused an inbound sync stream from {}: {}", source, rejection);
        rejectionLogs
                .get(rejection)
                .warn(CLPR, "Refused inbound CLPR sync streams: {} (latest source {})", rejection, source);
        return null;
    }

    /** Inbound sync streams currently admitted. */
    @VisibleForTesting
    synchronized int openStreams() {
        return openStreams;
    }

    private synchronized void release(@Nullable final String source) {
        openStreams--;
        if (source != null) {
            openStreamsBySource.computeIfPresent(source, (ignored, count) -> count == 1 ? null : count - 1);
        }
        streamsOpen.set(openStreams);
    }

    private boolean tryStartVerification(@NonNull final Bytes channelId, @Nullable final String source) {
        final var config = clprConfig();
        final boolean allowed;
        synchronized (this) {
            allowed = verificationBudgets.tryCharge(
                    channelId,
                    source,
                    config.inboundVerificationsPerSecond(),
                    config.inboundVerificationsPerSecondPerChannel(),
                    config.inboundVerificationsPerSecondPerSource(),
                    nanoClock.getAsLong());
        }
        if (allowed) {
            verificationsStarted.increment();
        } else {
            verificationsDenied.increment();
            logger.debug("[CLPR-SUBMIT] verification budget exhausted channel={} source={}", channelId, source);
            verificationDenialLog.info(
                    CLPR,
                    "Skipped verifying inbound CLPR bundles: verification budget exhausted (latest channel {}, source {})",
                    channelId,
                    source);
        }
        return allowed;
    }

    private boolean tryStartBundleBuild(@NonNull final Bytes channelId, @Nullable final String source) {
        final var config = clprConfig();
        final boolean allowed;
        synchronized (this) {
            allowed = bundleBuildBudgets.tryCharge(
                    channelId,
                    source,
                    config.inboundBundleBuildsPerSecond(),
                    config.inboundBundleBuildsPerSecondPerChannel(),
                    config.inboundBundleBuildsPerSecondPerSource(),
                    nanoClock.getAsLong());
        }
        if (allowed) {
            bundleBuildsStarted.increment();
        } else {
            bundleBuildsDenied.increment();
            logger.debug("[CLPR-STREAM-INBOUND] bundle build budget exhausted channel={} source={}", channelId, source);
            buildDenialLog.info(
                    CLPR,
                    "Replied to inbound CLPR sync streams without a bundle: build budget exhausted "
                            + "(latest channel {}, source {})",
                    channelId,
                    source);
        }
        return allowed;
    }

    /**
     * One admitted inbound stream. It holds a stream slot until {@link #close() closed}, and charges the stream's work to
     * the node's, the channel's and its source's budgets.
     *
     * <p>Thread-safe.
     */
    public final class Permit implements AutoCloseable {
        @Nullable
        private final String source;

        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(@Nullable final String source) {
            this.source = source;
        }

        /** The source this stream is limited by, or {@code null} for a loopback caller. */
        @Nullable
        public String source() {
            return source;
        }

        /**
         * Charges one local verifier call on {@code channelId}.
         *
         * @param channelId the channel whose verifier would be called
         * @return whether the call may run; if not, the bundle must not be verified
         */
        public boolean tryStartVerification(@NonNull final Bytes channelId) {
            requireNonNull(channelId);
            return ClprInboundSyncLimits.this.tryStartVerification(channelId, source);
        }

        /**
         * Charges one bundle build on {@code channelId}.
         *
         * @param channelId the channel the bundle is built for
         * @return whether the build may run; if not, reply without a bundle
         */
        public boolean tryStartBundleBuild(@NonNull final Bytes channelId) {
            requireNonNull(channelId);
            return ClprInboundSyncLimits.this.tryStartBundleBuild(channelId, source);
        }

        /** Releases this stream's slot; later calls do nothing. */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release(source);
            }
        }
    }

    /**
     * Per-second budgets for one kind of work: one for the node, one per channel, and one per source. Not thread-safe;
     * guarded by the enclosing limits.
     */
    private static final class Budgets {
        @Nullable
        private Bucket node;

        private final LinkedHashMap<Bytes, Bucket> byChannel = lruMap();
        private final LinkedHashMap<String, Bucket> bySource = lruMap();

        /**
         * Charges one unit to the node's, the channel's and, unless {@code source} is {@code null}, the source's
         * budget, or to none of them.
         */
        boolean tryCharge(
                @NonNull final Bytes channelId,
                @Nullable final String source,
                final long nodeCapacity,
                final long channelCapacity,
                final long sourceCapacity,
                final long nowNanos) {
            node = Bucket.current(node, nodeCapacity, nowNanos);
            final var channel = Bucket.current(byChannel, channelId, channelCapacity, nowNanos);
            final var bySourceBucket =
                    source == null ? null : Bucket.current(bySource, source, sourceCapacity, nowNanos);
            if (!node.tryUse(nowNanos)) {
                return false;
            }
            if (!channel.tryUse(nowNanos)) {
                node.giveBack();
                return false;
            }
            if (bySourceBucket != null && !bySourceBucket.tryUse(nowNanos)) {
                node.giveBack();
                channel.giveBack();
                return false;
            }
            return true;
        }
    }

    /**
     * A bucket that holds one second of capacity and leaks continuously, driven by a monotonic clock. It is a
     * {@link DeterministicThrottle}, which counts in units fine enough that frequent calls lose no leak to rounding.
     */
    private static final class Bucket {
        /** Most units per second a bucket is built with; a higher configured rate is treated as this one. */
        private static final int MAX_CAPACITY = 1_000_000;

        private final long capacity;

        /** {@code null} when the capacity is zero, so nothing is allowed. */
        @Nullable
        private final DeterministicThrottle throttle;

        private long lastNanos;

        private Bucket(final long capacity, final long nowNanos) {
            this.capacity = capacity;
            this.throttle = capacity > 0 ? DeterministicThrottle.withTps((int) Math.min(capacity, MAX_CAPACITY)) : null;
            this.lastNanos = nowNanos;
        }

        /** Returns {@code bucket} if it still has {@code capacity}, otherwise a new, empty bucket with it. */
        @NonNull
        static Bucket current(@Nullable final Bucket bucket, final long capacity, final long nowNanos) {
            return bucket != null && bucket.capacity == capacity ? bucket : new Bucket(capacity, nowNanos);
        }

        @NonNull
        static <K> Bucket current(
                @NonNull final Map<K, Bucket> buckets, @NonNull final K key, final long capacity, final long nowNanos) {
            final var bucket = current(buckets.get(key), capacity, nowNanos);
            buckets.put(key, bucket);
            return bucket;
        }

        /** Uses one unit if the bucket has room for it after leaking since its last use. */
        boolean tryUse(final long nowNanos) {
            if (throttle == null) {
                return false;
            }
            // The throttle rejects a decision time before its last one, so the clock never goes back here.
            lastNanos = Math.max(lastNanos, nowNanos);
            return throttle.allow(1, Instant.EPOCH.plusNanos(lastNanos));
        }

        /** Returns a unit just used. */
        void giveBack() {
            if (throttle != null) {
                throttle.leakInstantaneous(1);
            }
        }
    }

    @NonNull
    private static <K> LinkedHashMap<K, Bucket> lruMap() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<K, Bucket> eldest) {
                return size() > MAX_TRACKED_KEYS;
            }
        };
    }

    /** The IPv4 address an IPv4-mapped IPv6 address carries, or {@code address} itself. */
    @NonNull
    private static InetAddress unmapped(@NonNull final InetAddress address) {
        if (address instanceof Inet6Address) {
            final var bytes = address.getAddress();
            final var mappedPrefix = new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff};
            if (Arrays.equals(bytes, 0, 12, mappedPrefix, 0, 12)) {
                try {
                    return InetAddress.getByAddress(Arrays.copyOfRange(bytes, 12, 16));
                } catch (final UnknownHostException impossible) {
                    // Four bytes always form an IPv4 address
                    throw new IllegalStateException(impossible);
                }
            }
        }
        return address;
    }

    @NonNull
    private static String metricSuffix(@NonNull final Rejection rejection) {
        return switch (rejection) {
            case NODE_LIMIT -> "nodeLimit";
            case SOURCE_LIMIT -> "sourceLimit";
        };
    }

    @NonNull
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    @NonNull
    private ClprConfig clprConfig() {
        return configProvider.getConfiguration().getConfigData(ClprConfig.class);
    }
}
