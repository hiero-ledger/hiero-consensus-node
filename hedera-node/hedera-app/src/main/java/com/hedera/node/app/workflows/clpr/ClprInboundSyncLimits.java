// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.net.InetAddresses;
import com.hedera.hapi.node.state.clpr.ClprChannel;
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
 * per-source-address stream limits have room, and the permit holds its slot until it is closed. The permit then charges
 * the stream's costly work before that work starts: local verifier calls, each of which may use up to
 * {@code clpr.verifierGasLimit} gas, and bundles this node builds in reply. Each charge must fit a per-second budget
 * for the node, for the channel, and for the source address, or nothing is charged and the caller skips the work.
 *
 * <p>A verifier call is charged in full, never refunded by the gas it reports, since reported gas does not track the
 * CPU that system contracts cost.
 *
 * <p><b>Listed peers.</b> A caller whose source address the channel's peer manifest lists, as a numeric address, has
 * verifications set aside for it: {@code clpr.inboundVerificationsReservedPerSecond} node-wide and
 * {@code ...ReservedPerSecondPerChannel}, which it uses before the shared budgets, and which no other caller can use.
 * So callers that are not listed cannot use up every verification a channel's peers need. A loopback caller counts as
 * listed. A manifest entry with a DNS name is not resolved here, so it lists no address.
 *
 * <p><b>Failing callers.</b> When a bundle from a source address fails verification, that address waits
 * {@code clpr.inboundVerificationFailureBackoff} before the shared budgets verify another of its bundles, twice as long
 * after each further failure, at most {@code clpr.inboundVerificationFailureMaxBackoff}; a bundle that verifies ends
 * the wait. The share set aside for listed peers is not held back this way.
 *
 * <p>A source address is the caller's IPv4 address or IPv6 /64 as the transport reports it ({@link #sourceAddressOf}),
 * so callers behind one proxy or NAT share one. No header a caller sends is used in its place. Per-source-address
 * limits skip loopback callers, which share this host's trust boundary, and on which a local test network runs all of
 * its nodes; node-wide and per-channel limits still apply to them. Callers the transport reports no IP address for
 * share the source address {@value #UNKNOWN_SOURCE_ADDRESS}.
 *
 * <p>The node's own outbound syncs are not charged here. This node's sync schedule bounds them, and while inbound
 * budgets are exhausted they still carry bundles both ways on every channel this node has something to send on.
 *
 * <p>Every decision updates metrics in the {@code clpr} category. Each refusal and denial is logged at DEBUG; refused
 * streams are summarized at WARN, and budget denials at INFO, at most once a minute each, and this is the only place
 * that reports them. An exhausted budget is the intended response to load, not a fault.
 *
 * <p>Thread-safe.
 */
public final class ClprInboundSyncLimits {
    private static final Logger logger = LogManager.getLogger(ClprInboundSyncLimits.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    /** The source address of callers the transport reports no IP address for. */
    public static final String UNKNOWN_SOURCE_ADDRESS = "unknown";

    /** The longest wait after failed verifications, whatever the configuration says: about 73 years. */
    private static final Duration MAX_BACKOFF = Duration.ofNanos(Long.MAX_VALUE / 4);

    /**
     * Most channels, and most source addresses, whose budgets are tracked; the least recently used are dropped beyond
     * this, which only gives them a fresh budget.
     */
    @VisibleForTesting
    static final int MAX_TRACKED_KEYS = 1024;

    /** What {@link #tryAdmit} decided. */
    public sealed interface Admission permits Admitted, Refused {}

    /**
     * An admitted stream.
     *
     * @param permit the stream's permit, which the caller must close when the stream ends
     */
    public record Admitted(@NonNull Permit permit) implements Admission {
        public Admitted {
            requireNonNull(permit);
        }
    }

    /**
     * A refused stream.
     *
     * @param reason the reason to close the stream with, {@link ClprSyncCloseReason#BUSY} for the node-wide limit or
     *     {@link ClprSyncCloseReason#SOURCE_ADDRESS_BUSY} for the per-source-address one
     */
    public record Refused(@NonNull ClprSyncCloseReason reason) implements Admission {
        public Refused {
            requireNonNull(reason);
        }
    }

    private final ConfigProvider configProvider;
    private final LongSupplier nanoClock;

    // Guarded by this
    private int openStreams;
    private final Map<String, Integer> openStreamsBySourceAddress = new HashMap<>();
    private final Budgets verificationBudgets = new Budgets();
    private final Budgets reservedVerificationBudgets = new Budgets();
    private final Budgets bundleBuildBudgets = new Budgets();
    private final LinkedHashMap<String, Backoff> verificationBackoffs = lruMap();

    private final IntegerGauge streamsOpen;
    private final Counter streamsRejected;
    private final Counter streamsRejectedPerSourceAddress;
    private final RateLimitedLogger rejectionLog = summaryLog();
    private final RateLimitedLogger sourceAddressRejectionLog = summaryLog();
    private final Counter verificationsStarted;
    private final Counter verificationsDenied;
    private final Counter verificationsReserved;
    private final Counter verificationsDeniedAfterFailures;
    private final Counter verificationFailures;
    private final Counter bundleBuildsStarted;
    private final Counter bundleBuildsDenied;
    private final RateLimitedLogger verificationDenialLog = summaryLog();
    private final RateLimitedLogger buildDenialLog = summaryLog();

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
        streamsRejected = metrics.getOrCreate(new Counter.Config("clpr", "inboundSyncStreamsRejected")
                .withDescription("Inbound CLPR sync streams refused because the node-wide stream limit was full"));
        streamsRejectedPerSourceAddress = metrics.getOrCreate(new Counter.Config(
                        "clpr", "inboundSyncStreamsRejectedPerSourceAddress")
                .withDescription("Inbound CLPR sync streams refused because the caller's source address already "
                        + "held its limit of streams"));
        verificationsStarted = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerifications")
                .withDescription("Local verifier calls for bundles received on inbound CLPR sync streams"));
        verificationsDenied = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerificationsDenied")
                .withDescription("Inbound CLPR bundles not verified because a verification budget was exhausted"));
        verificationsReserved = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerificationsReserved")
                .withDescription("Local verifier calls charged to the share set aside for callers that a channel's "
                        + "peer manifest lists"));
        verificationsDeniedAfterFailures = metrics.getOrCreate(new Counter.Config(
                        "clpr", "inboundVerificationsDeniedAfterFailures")
                .withDescription("Inbound CLPR bundles not verified because their source address is waiting after "
                        + "bundles that failed verification"));
        verificationFailures = metrics.getOrCreate(new Counter.Config("clpr", "inboundVerificationFailures")
                .withDescription("Inbound CLPR bundles that failed local verification"));
        bundleBuildsStarted = metrics.getOrCreate(new Counter.Config("clpr", "inboundBundleBuilds")
                .withDescription("Bundles built in reply to inbound CLPR sync streams"));
        bundleBuildsDenied = metrics.getOrCreate(new Counter.Config("clpr", "inboundBundleBuildsDenied")
                .withDescription("Replies to inbound CLPR sync streams sent without a bundle because a build budget "
                        + "was exhausted"));
    }

    /**
     * Returns the source address a caller is limited by.
     *
     * @param remoteAddress the caller's transport address, if known
     * @return the caller's IPv4 address, or its IPv6 /64; {@code null} for a loopback caller, which per-source-address
     *     limits skip; or {@value #UNKNOWN_SOURCE_ADDRESS} when the transport reports no IP address
     */
    @Nullable
    public static String sourceAddressOf(@Nullable final SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress socketAddress) || socketAddress.getAddress() == null) {
            return UNKNOWN_SOURCE_ADDRESS;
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
     * Admits a stream from {@code sourceAddress} if the node-wide and per-source-address stream limits have room.
     *
     * @param sourceAddress the caller's source address from {@link #sourceAddressOf}, or {@code null} to skip the
     *     per-source-address limit
     * @return the stream's permit, or the reason it was refused
     */
    @NonNull
    public Admission tryAdmit(@Nullable final String sourceAddress) {
        final var config = clprConfig();
        final boolean nodeLimit;
        synchronized (this) {
            nodeLimit = openStreams >= config.inboundSyncMaxStreams();
            if (!nodeLimit
                    && (sourceAddress == null
                            || openStreamsBySourceAddress.getOrDefault(sourceAddress, 0)
                                    < config.inboundSyncMaxStreamsPerSourceAddress())) {
                openStreams++;
                if (sourceAddress != null) {
                    openStreamsBySourceAddress.merge(sourceAddress, 1, Integer::sum);
                }
                streamsOpen.set(openStreams);
                return new Admitted(new Permit(sourceAddress));
            }
        }
        // The refusal is decided; counting and logging it need not hold the lock.
        if (nodeLimit) {
            streamsRejected.increment();
            logger.debug(
                    "[CLPR-STREAM-INBOUND] refused an inbound sync stream from {}: node-wide limit", sourceAddress);
            rejectionLog.warn(
                    CLPR,
                    "Refused inbound CLPR sync streams: the node-wide limit of {} is full (latest source address {})",
                    config.inboundSyncMaxStreams(),
                    sourceAddress);
            return new Refused(ClprSyncCloseReason.BUSY);
        }
        streamsRejectedPerSourceAddress.increment();
        logger.debug(
                "[CLPR-STREAM-INBOUND] refused an inbound sync stream from {}: per-source-address limit",
                sourceAddress);
        sourceAddressRejectionLog.warn(
                CLPR,
                "Refused inbound CLPR sync streams: a source address already holds its limit of {} (latest {})",
                config.inboundSyncMaxStreamsPerSourceAddress(),
                sourceAddress);
        return new Refused(ClprSyncCloseReason.SOURCE_ADDRESS_BUSY);
    }

    /** Inbound sync streams currently admitted. */
    @VisibleForTesting
    synchronized int openStreams() {
        return openStreams;
    }

    /** Inbound sync streams currently admitted from {@code sourceAddress}. */
    @VisibleForTesting
    synchronized int openStreams(@NonNull final String sourceAddress) {
        return openStreamsBySourceAddress.getOrDefault(sourceAddress, 0);
    }

    /** Source addresses with streams admitted; one is tracked only while it has any. */
    @VisibleForTesting
    synchronized int sourceAddressesWithOpenStreams() {
        return openStreamsBySourceAddress.size();
    }

    private synchronized void release(@Nullable final String sourceAddress) {
        openStreams--;
        if (sourceAddress != null) {
            openStreamsBySourceAddress.computeIfPresent(
                    sourceAddress, (ignored, count) -> count == 1 ? null : count - 1);
        }
        streamsOpen.set(openStreams);
    }

    /**
     * Returns whether {@code channel}'s peer manifest lists {@code sourceAddress}: one of its endpoints has a numeric
     * address whose source address, as {@link #sourceAddressOf} reports it, is this one. A loopback caller, with no
     * source address, counts as listed.
     *
     * @param sourceAddress the caller's source address, or {@code null} for a loopback caller
     * @param channel the channel whose peer manifest to search
     * @return whether the caller counts as one of the channel's listed peers
     */
    public static boolean isListedPeer(@Nullable final String sourceAddress, @NonNull final ClprChannel channel) {
        requireNonNull(channel);
        if (sourceAddress == null) {
            return true;
        }
        if (UNKNOWN_SOURCE_ADDRESS.equals(sourceAddress) || !channel.hasEndpointManifest()) {
            return false;
        }
        for (final var endpoint : channel.endpointManifestOrThrow().endpoints()) {
            final var serviceEndpoint = endpoint.serviceEndpoint();
            if (serviceEndpoint == null || !InetAddresses.isInetAddress(serviceEndpoint.ipAddress())) {
                continue;
            }
            final var address = InetAddresses.forString(serviceEndpoint.ipAddress());
            if (sourceAddress.equals(sourceAddressOf(new InetSocketAddress(address, 0)))) {
                return true;
            }
        }
        return false;
    }

    private boolean tryStartVerification(
            @NonNull final Bytes channelId, @Nullable final String sourceAddress, final boolean listed) {
        final var config = clprConfig();
        final boolean allowed;
        boolean reserved = false;
        boolean backingOff = false;
        synchronized (this) {
            final long now = nanoClock.getAsLong();
            if (listed
                    && reservedVerificationBudgets.tryCharge(
                            channelId,
                            null,
                            config.inboundVerificationsReservedPerSecond(),
                            config.inboundVerificationsReservedPerSecondPerChannel(),
                            0,
                            now)) {
                allowed = true;
                reserved = true;
            } else if (sourceAddress != null && isBackingOff(sourceAddress, now)) {
                allowed = false;
                backingOff = true;
            } else {
                allowed = verificationBudgets.tryCharge(
                        channelId,
                        sourceAddress,
                        config.inboundVerificationsPerSecond(),
                        config.inboundVerificationsPerSecondPerChannel(),
                        config.inboundVerificationsPerSecondPerSourceAddress(),
                        now);
            }
        }
        // The charge is decided; counting and logging it need not hold the lock.
        if (allowed) {
            verificationsStarted.increment();
            if (reserved) {
                verificationsReserved.increment();
            }
        } else if (backingOff) {
            verificationsDenied.increment();
            verificationsDeniedAfterFailures.increment();
            logger.debug(
                    "[CLPR-SUBMIT] source address waiting after failed verifications channel={} sourceAddress={}",
                    channelId,
                    sourceAddress);
            verificationDenialLog.info(
                    CLPR,
                    "Skipped verifying inbound CLPR bundles: their source address is waiting after bundles that "
                            + "failed verification (latest channel {}, source address {})",
                    channelId,
                    sourceAddress);
        } else {
            verificationsDenied.increment();
            logger.debug(
                    "[CLPR-SUBMIT] verification budget exhausted channel={} sourceAddress={}",
                    channelId,
                    sourceAddress);
            verificationDenialLog.info(
                    CLPR,
                    "Skipped verifying inbound CLPR bundles: verification budget exhausted "
                            + "(latest channel {}, source address {})",
                    channelId,
                    sourceAddress);
        }
        return allowed;
    }

    /** Whether {@code sourceAddress} still waits after bundles that failed verification. Called under the lock. */
    private boolean isBackingOff(@NonNull final String sourceAddress, final long nowNanos) {
        final var backoff = verificationBackoffs.get(sourceAddress);
        return backoff != null && backoff.untilNanos() - nowNanos > 0;
    }

    /**
     * Makes {@code sourceAddress} wait before the shared budgets verify another of its bundles: the configured backoff
     * after its first failure since its last bundle that verified, twice as long after each further one, at most the
     * configured maximum.
     */
    private void recordVerificationFailure(@Nullable final String sourceAddress) {
        verificationFailures.increment();
        if (sourceAddress == null) {
            return;
        }
        final var config = clprConfig();
        final var base = config.inboundVerificationFailureBackoff();
        final var max = config.inboundVerificationFailureMaxBackoff();
        synchronized (this) {
            if (base == null || !base.isPositive() || max == null || !max.isPositive()) {
                verificationBackoffs.remove(sourceAddress);
                return;
            }
            final var previous = verificationBackoffs.get(sourceAddress);
            final int failures = previous == null ? 1 : Math.min(previous.failures() + 1, Integer.MAX_VALUE - 1);
            final long now = nanoClock.getAsLong();
            verificationBackoffs.put(sourceAddress, new Backoff(failures, now + backoffNanos(base, max, failures)));
        }
    }

    /** Ends {@code sourceAddress}'s wait after a bundle of it verified. */
    private synchronized void recordVerificationSuccess(@Nullable final String sourceAddress) {
        if (sourceAddress != null) {
            verificationBackoffs.remove(sourceAddress);
        }
    }

    /**
     * {@code base} doubled for each failure after the first, at most {@code max}, in nanoseconds; never more than a
     * quarter of {@code Long.MAX_VALUE}, so the difference between the end of a wait and a reading of the monotonic
     * clock stays exact.
     */
    @VisibleForTesting
    static long backoffNanos(@NonNull final Duration base, @NonNull final Duration max, final int failures) {
        final var cap = min(max, MAX_BACKOFF);
        var delay = min(base, cap);
        for (int i = 1; i < failures && delay.compareTo(cap) < 0; i++) {
            delay = min(delay.multipliedBy(2), cap);
        }
        return delay.toNanos();
    }

    private static Duration min(@NonNull final Duration a, @NonNull final Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private boolean tryStartBundleBuild(@NonNull final Bytes channelId, @Nullable final String sourceAddress) {
        final var config = clprConfig();
        final boolean allowed;
        synchronized (this) {
            allowed = bundleBuildBudgets.tryCharge(
                    channelId,
                    sourceAddress,
                    config.inboundBundleBuildsPerSecond(),
                    config.inboundBundleBuildsPerSecondPerChannel(),
                    config.inboundBundleBuildsPerSecondPerSourceAddress(),
                    nanoClock.getAsLong());
        }
        // The charge is decided; counting and logging it need not hold the lock.
        if (allowed) {
            bundleBuildsStarted.increment();
        } else {
            bundleBuildsDenied.increment();
            logger.debug(
                    "[CLPR-STREAM-INBOUND] bundle build budget exhausted channel={} sourceAddress={}",
                    channelId,
                    sourceAddress);
            buildDenialLog.info(
                    CLPR,
                    "Replied to inbound CLPR sync streams without a bundle: build budget exhausted "
                            + "(latest channel {}, source address {})",
                    channelId,
                    sourceAddress);
        }
        return allowed;
    }

    /**
     * One admitted inbound stream. It holds a stream slot until {@link #close() closed}, and charges the stream's work
     * to the node's, the channel's and its source address's budgets.
     *
     * <p>Thread-safe.
     */
    public final class Permit implements AutoCloseable {
        @Nullable
        private final String sourceAddress;

        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(@Nullable final String sourceAddress) {
            this.sourceAddress = sourceAddress;
        }

        /** The source address this stream is limited by, or {@code null} for a loopback caller. */
        @Nullable
        public String sourceAddress() {
            return sourceAddress;
        }

        /**
         * Charges one local verifier call on {@code channelId} to the budgets every caller shares.
         *
         * @param channelId the channel whose verifier would be called
         * @return whether the call may run; if not, the bundle must not be verified
         */
        public boolean tryStartVerification(@NonNull final Bytes channelId) {
            requireNonNull(channelId);
            return ClprInboundSyncLimits.this.tryStartVerification(channelId, sourceAddress, false);
        }

        /**
         * Charges one local verifier call on {@code channel}: first to the share set aside for the channel's listed
         * peers, if {@link #isListedPeer its peer manifest lists} this stream's source address and the share has room,
         * otherwise to the budgets every caller shares.
         *
         * @param channel the channel whose verifier would be called
         * @return whether the call may run; if not, the bundle must not be verified
         */
        public boolean tryStartVerification(@NonNull final ClprChannel channel) {
            requireNonNull(channel);
            return ClprInboundSyncLimits.this.tryStartVerification(
                    channel.channelId(), sourceAddress, isListedPeer(sourceAddress, channel));
        }

        /**
         * Reports that a bundle this stream's verification was charged for failed verification, so its source address
         * waits before the shared budgets verify another of its bundles.
         */
        public void recordVerificationFailure() {
            ClprInboundSyncLimits.this.recordVerificationFailure(sourceAddress);
        }

        /** Reports that a bundle this stream's verification was charged for verified, which ends any wait. */
        public void recordVerificationSuccess() {
            ClprInboundSyncLimits.this.recordVerificationSuccess(sourceAddress);
        }

        /**
         * Charges one bundle build on {@code channelId}.
         *
         * @param channelId the channel the bundle is built for
         * @return whether the build may run; if not, reply without a bundle
         */
        public boolean tryStartBundleBuild(@NonNull final Bytes channelId) {
            requireNonNull(channelId);
            return ClprInboundSyncLimits.this.tryStartBundleBuild(channelId, sourceAddress);
        }

        /** Releases this stream's slot; later calls do nothing. */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release(sourceAddress);
            }
        }
    }

    /**
     * Per-second budgets for one kind of work: one for the node, one per channel, and one per source address. Not
     * thread-safe; guarded by the enclosing limits.
     */
    private static final class Budgets {
        @Nullable
        private Bucket node;

        private final LinkedHashMap<Bytes, Bucket> byChannel = lruMap();
        private final LinkedHashMap<String, Bucket> bySourceAddress = lruMap();

        /**
         * Charges one unit to the node's, the channel's and, unless {@code sourceAddress} is {@code null}, the source
         * address's budget, or to none of them.
         */
        boolean tryCharge(
                @NonNull final Bytes channelId,
                @Nullable final String sourceAddress,
                final long nodeCapacity,
                final long channelCapacity,
                final long sourceAddressCapacity,
                final long nowNanos) {
            node = Bucket.current(node, nodeCapacity, nowNanos);
            final var channel = Bucket.current(byChannel, channelId, channelCapacity, nowNanos);
            final var source = sourceAddress == null
                    ? null
                    : Bucket.current(bySourceAddress, sourceAddress, sourceAddressCapacity, nowNanos);
            if (!node.tryUse(nowNanos)) {
                return false;
            }
            if (!channel.tryUse(nowNanos)) {
                node.giveBack();
                return false;
            }
            if (source != null && !source.tryUse(nowNanos)) {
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

    /**
     * How long a source address waits after bundles that failed verification.
     *
     * @param failures its failures since its last bundle that verified
     * @param untilNanos the monotonic clock's reading at which the wait ends
     */
    private record Backoff(int failures, long untilNanos) {}

    /**
     * Returns a map that keeps at most {@link #MAX_TRACKED_KEYS} entries and drops the least recently used beyond that.
     */
    @NonNull
    private static <K, V> LinkedHashMap<K, V> lruMap() {
        // 16 and 0.75 are LinkedHashMap's usual initial capacity and load factor. They are passed only to reach the
        // constructor whose third argument, true, orders entries by access, so the least recently used entry is the
        // eldest one removeEldestEntry drops. MAX_TRACKED_KEYS, not the initial capacity, bounds the map.
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<K, V> eldest) {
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
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    @NonNull
    private ClprConfig clprConfig() {
        return configProvider.getConfiguration().getConfigData(ClprConfig.class);
    }
}
