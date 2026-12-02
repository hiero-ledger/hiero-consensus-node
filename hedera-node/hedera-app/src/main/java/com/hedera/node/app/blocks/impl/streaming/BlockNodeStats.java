// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Queue;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks information for a block node across multiple connection instances.
 * This data persists beyond individual BlockNodeConnection lifecycles to properly
 * implement rate limiting and health monitoring.
 */
public class BlockNodeStats {
    /**
     * Maximum number of entries to track in the block proof timing dataset.
     */
    static final int MAX_BLOCK_PROOF_TRACKING_ENTRIES = 100;

    /**
     * Queue for tracking EndOfStream response timestamps for rate limiting.
     */
    private final Queue<Instant> endOfStreamTimestamps = new ConcurrentLinkedQueue<>();

    /**
     * Queue for tracking timestamps of EndOfStream responses received on observing connections, counted apart from
     * the streaming connection's so that observers never use up its limit.
     */
    private final Queue<Instant> observerEndOfStreamTimestamps = new ConcurrentLinkedQueue<>();

    /**
     * Queue for tracking BehindPublisher response timestamps for rate limiting.
     */
    private final Queue<Instant> behindPublisherTimestamps = new ConcurrentLinkedQueue<>();

    /**
     * Timestamp when the current BehindPublisher ignore period ends. Null if not currently ignoring.
     */
    private final AtomicReference<Instant> behindPublisherIgnoreUntil = new AtomicReference<>();

    /**
     * Map for tracking the timestamps when blocks are sent to the block node.
     * The key is the block number and the value is the timestamp when the block was sent.
     */
    private final ConcurrentMap<Long, Instant> blockProofSendTimestamps = new ConcurrentHashMap<>();

    /**
     * Counter for tracking consecutive high-latency events.
     */
    private final AtomicInteger consecutiveHighLatencyEvents = new AtomicInteger(0);

    /**
     * Returns the current count of EndOfStream events tracked.
     *
     * @return the number of EndOfStream events currently tracked
     */
    public int getEndOfStreamCount() {
        return endOfStreamTimestamps.size();
    }

    /**
     * Returns the current count of EndOfStream events tracked for observing connections.
     *
     * @return the number of EndOfStream events received on observing connections currently tracked
     */
    public int getObserverEndOfStreamCount() {
        return observerEndOfStreamTimestamps.size();
    }

    /**
     * Returns the current count of BehindPublisher events tracked.
     *
     * @return the number of BehindPublisher events currently tracked
     */
    public int getBehindPublisherCount() {
        return behindPublisherTimestamps.size();
    }

    /**
     * Adds a new EndOfStream event timestamp, prunes any old timestamps that are outside the time window,
     * and then checks if the number of EndOfStream events exceeds the configured maximum.
     *
     * @param timestamp the timestamp of the last EndOfStream response received
     * @param maxAllowed the maximum number of EndOfStream responses allowed in the time window
     * @param timeFrame the time window for counting EndOfStream responses
     * @return true if the number of EndOfStream responses exceeds the maximum, otherwise false
     */
    public boolean addEndOfStreamAndCheckLimit(
            @NonNull final Instant timestamp, final int maxAllowed, @NonNull final Duration timeFrame) {
        return addAndCheckLimit(endOfStreamTimestamps, timestamp, maxAllowed, timeFrame);
    }

    /**
     * Adds a new timestamp of an EndOfStream response received on an observing connection, prunes any old timestamps
     * that are outside the time window, and then checks if the number of these events exceeds the configured maximum.
     * These events are counted apart from {@link #addEndOfStreamAndCheckLimit(Instant, int, Duration)}.
     *
     * @param timestamp the timestamp of the last EndOfStream response received on an observing connection
     * @param maxAllowed the maximum number of EndOfStream responses allowed in the time window
     * @param timeFrame the time window for counting EndOfStream responses
     * @return true if the number of EndOfStream responses exceeds the maximum, otherwise false
     */
    public boolean addObserverEndOfStreamAndCheckLimit(
            @NonNull final Instant timestamp, final int maxAllowed, @NonNull final Duration timeFrame) {
        return addAndCheckLimit(observerEndOfStreamTimestamps, timestamp, maxAllowed, timeFrame);
    }

    /**
     * Adds a new BehindPublisher event timestamp, prunes any old timestamps that are outside the time window,
     * and then checks if the number of BehindPublisher events exceeds the configured maximum.
     *
     * @param timestamp the timestamp of the last BehindPublisher response received
     * @param maxAllowed the maximum number of BehindPublisher responses allowed in the time window
     * @param timeFrame the time window for counting BehindPublisher responses
     * @return true if the number of BehindPublisher responses exceeds the maximum, otherwise false
     */
    public boolean addBehindPublisherAndCheckLimit(
            @NonNull final Instant timestamp, final int maxAllowed, @NonNull final Duration timeFrame) {
        return addAndCheckLimit(behindPublisherTimestamps, timestamp, maxAllowed, timeFrame);
    }

    /**
     * Adds the timestamp to the specified sliding window, prunes the timestamps that are outside the time window, and
     * then checks if the number of events in the window exceeds the maximum.
     *
     * @param timestamps the sliding window to add the timestamp to
     * @param timestamp the timestamp of the event
     * @param maxAllowed the maximum number of events allowed in the time window
     * @param timeFrame the time window for counting events
     * @return true if the number of events exceeds the maximum, otherwise false
     */
    private static boolean addAndCheckLimit(
            @NonNull final Queue<Instant> timestamps,
            @NonNull final Instant timestamp,
            final int maxAllowed,
            @NonNull final Duration timeFrame) {
        requireNonNull(timestamp, "timestamp must not be null");
        requireNonNull(timeFrame, "timeFrame must not be null");

        // Add the current timestamp to the queue
        timestamps.add(timestamp);

        final Instant now = Instant.now();
        final Instant cutoff = now.minus(timeFrame);

        // Remove expired timestamps
        final Iterator<Instant> it = timestamps.iterator();
        while (it.hasNext()) {
            final Instant eventTimestamp = it.next();
            if (eventTimestamp.isBefore(cutoff)) {
                it.remove();
            } else {
                break;
            }
        }
        return timestamps.size() > maxAllowed;
    }

    /**
     * Checks if the current BehindPublisher message should be ignored based on the ignore period.
     * If the BehindPublisher queue is empty (new window), resets the ignore period.
     * If not currently ignoring, starts a new ignore period.
     *
     * @param now the current timestamp
     * @param ignorePeriod the duration of the ignore period
     * @param timeFrame the time window for counting BehindPublisher responses
     * @return true if the BehindPublisher message should be ignored, false if it should be processed
     */
    public boolean shouldIgnoreBehindPublisher(
            @NonNull final Instant now, @NonNull final Duration ignorePeriod, @NonNull final Duration timeFrame) {
        requireNonNull(now, "now must not be null");
        requireNonNull(ignorePeriod, "ignorePeriod must not be null");
        requireNonNull(timeFrame, "timeFrame must not be null");

        final Instant cutoff = now.minus(timeFrame);

        // Remove expired timestamps from the queue
        final Iterator<Instant> it = behindPublisherTimestamps.iterator();
        while (it.hasNext()) {
            final Instant timestamp = it.next();
            if (timestamp.isBefore(cutoff)) {
                it.remove();
            } else {
                break;
            }
        }

        // If the queue is empty, we're in a new window - reset the ignore period
        if (behindPublisherTimestamps.isEmpty()) {
            behindPublisherIgnoreUntil.set(null);
        }

        // Check if we're within the ignore period
        final Instant ignoreUntilTimestamp = behindPublisherIgnoreUntil.get();
        if (ignoreUntilTimestamp != null && now.isBefore(ignoreUntilTimestamp)) {
            return true;
        }

        // Start a new ignore period
        behindPublisherIgnoreUntil.set(now.plus(ignorePeriod));
        return false;
    }

    /**
     * Records the time when a block proof was sent to a block node.
     *
     * @param blockNumber the block number of the sent proof
     * @param timestamp the time the block was sent
     */
    public void recordBlockProofSent(final long blockNumber, @NonNull final Instant timestamp) {
        requireNonNull(timestamp, "timestamp must not be null");
        blockProofSendTimestamps.put(blockNumber, timestamp);

        if (blockProofSendTimestamps.size() > MAX_BLOCK_PROOF_TRACKING_ENTRIES) {
            // There are a lot of block proof timestamps held that aren't being cleared, likely because we are not
            // receiving acknowledgements fast enough. To guard against a slow memory leak, prune the oldest entries.
            final int numToRemove = blockProofSendTimestamps.size() - MAX_BLOCK_PROOF_TRACKING_ENTRIES;
            final SortedSet<Long> sortedKeys = new TreeSet<>(blockProofSendTimestamps.keySet());
            for (int i = 0; i < numToRemove; ++i) {
                final long blockNumberToRemove = sortedKeys.removeFirst();
                blockProofSendTimestamps.remove(blockNumberToRemove);
            }
        }
    }

    /**
     * Records an acknowledgement for a block and evaluates whether the latency is considered high.
     * If the latency exceeds the specified threshold, increments the consecutive high-latency counter.
     * If the latency is below or equal to the threshold, resets the counter.
     *
     * @param blockNumber the acknowledged block number
     * @param acknowledgedTime the time the acknowledgement was received
     * @param highLatencyThreshold threshold above which latency is considered high
     * @param eventsBeforeSwitching the number of consecutive high-latency events that triggers a switch
     * @return a result describing the evaluation: latency (ms), consecutive count, and whether the threshold was exceeded enough to switch
     */
    public HighLatencyResult recordAcknowledgementAndEvaluate(
            final long blockNumber,
            @NonNull final Instant acknowledgedTime,
            final Duration highLatencyThreshold,
            final int eventsBeforeSwitching) {
        requireNonNull(acknowledgedTime, "acknowledgedTime must not be null");

        final Instant sendTime = blockProofSendTimestamps.get(blockNumber);

        // Prune the map of all entries with block numbers less than or equal to the acknowledged block number.
        blockProofSendTimestamps.keySet().removeIf(key -> key <= blockNumber);

        if (sendTime == null) {
            // No sent timestamp found; treat as no-op for high-latency accounting
            return new HighLatencyResult(0L, consecutiveHighLatencyEvents.get(), false, false);
        }

        final long latencyMs = Duration.between(sendTime, acknowledgedTime).toMillis();
        final boolean isHighLatency = latencyMs > highLatencyThreshold.toMillis();
        final int consecutiveCount;
        boolean shouldSwitch = false;

        synchronized (consecutiveHighLatencyEvents) {
            if (isHighLatency) {
                consecutiveCount = consecutiveHighLatencyEvents.incrementAndGet();
                if (consecutiveCount >= eventsBeforeSwitching) {
                    shouldSwitch = true;
                    // Reset after indicating switch to prevent repeated triggers without new evidence
                    consecutiveHighLatencyEvents.set(0);
                }
            } else {
                consecutiveHighLatencyEvents.set(0);
                consecutiveCount = 0;
            }
        }

        return new HighLatencyResult(latencyMs, consecutiveCount, isHighLatency, shouldSwitch);
    }

    /**
     * A simple immutable result describing the outcome of a latency evaluation.
     * @param latencyMs the latency in milliseconds
     * @param consecutiveHighLatencyEvents the number of consecutive high-latency events
     * @param isHighLatency whether the latency is considered high enough to trigger a switch
     * @param shouldSwitch whether the latency should trigger a switch
     */
    public record HighLatencyResult(
            long latencyMs, int consecutiveHighLatencyEvents, boolean isHighLatency, boolean shouldSwitch) {}
}
