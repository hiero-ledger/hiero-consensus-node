// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.swirlds.base.time.Time;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Node-local limit on the inbound streams that callers of this node's CLPR {@code sync} RPC can hold open at once.
 *
 * <p>{@link #tryAdmit} returns a {@link Permit} only while fewer than {@code clpr.inboundSyncMaxStreams} streams are
 * admitted, and the permit holds its slot until it is closed. The node's own outbound syncs are not counted here; this
 * node's sync schedule bounds them.
 *
 * <p>Every decision updates metrics in the {@code clpr} category. Each refusal is logged at DEBUG, and refusals are
 * summarized at WARN at most once a minute; this is the only place that reports them.
 *
 * <p>Thread-safe.
 */
public final class ClprInboundSyncLimits {
    private static final Logger logger = LogManager.getLogger(ClprInboundSyncLimits.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    private final ConfigProvider configProvider;

    // Guarded by this
    private int openStreams;

    private final IntegerGauge streamsOpen;
    private final Counter streamsRejected;
    private final RateLimitedLogger rejectionLog;

    /**
     * Creates the limits, read from {@code clpr} configuration on every decision so updates apply at once.
     *
     * @param configProvider supplies the current limit
     * @param metrics where the limits report admissions and refusals
     */
    public ClprInboundSyncLimits(@NonNull final ConfigProvider configProvider, @NonNull final Metrics metrics) {
        this.configProvider = requireNonNull(configProvider);
        requireNonNull(metrics);
        streamsOpen = metrics.getOrCreate(new IntegerGauge.Config("clpr", "inboundSyncStreamsOpen")
                .withDescription("Inbound CLPR sync streams currently admitted"));
        streamsRejected = metrics.getOrCreate(new Counter.Config("clpr", "inboundSyncStreamsRejected")
                .withDescription("Inbound CLPR sync streams refused because the node-wide stream limit was full"));
        rejectionLog = new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    /**
     * Admits a stream if the node-wide stream limit has room.
     *
     * @return the stream's permit, which the caller must close when the stream ends; or {@code null} if refused
     */
    @Nullable
    public Permit tryAdmit() {
        final int limit = configProvider
                .getConfiguration()
                .getConfigData(ClprConfig.class)
                .inboundSyncMaxStreams();
        synchronized (this) {
            if (openStreams < limit) {
                streamsOpen.set(++openStreams);
                return new Permit();
            }
        }
        // The refusal is decided; counting and logging it need not hold the lock.
        streamsRejected.increment();
        logger.debug("[CLPR-STREAM-INBOUND] refused an inbound sync stream: {} streams admitted", limit);
        rejectionLog.warn(CLPR, "Refused inbound CLPR sync streams: the node-wide limit of {} is full", limit);
        return null;
    }

    /** Inbound sync streams currently admitted. */
    @VisibleForTesting
    synchronized int openStreams() {
        return openStreams;
    }

    private synchronized void release() {
        streamsOpen.set(--openStreams);
    }

    /**
     * One admitted inbound stream, which holds a stream slot until {@link #close() closed}.
     *
     * <p>Thread-safe.
     */
    public final class Permit implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit() {}

        /** Releases this stream's slot; later calls do nothing. */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release();
            }
        }
    }
}
