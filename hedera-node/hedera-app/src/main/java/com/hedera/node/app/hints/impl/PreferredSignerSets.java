// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints.impl;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Learns, for the active hinTS construction, a <i>preferred signer set</i>: an exact set of nodes whose partial
 * signatures usually arrive in time, and whose weight exceeds the signing threshold. When consecutive blocks are
 * signed by exactly this set, they share one aggregate public key, so a verifier can authenticate that key and its
 * weight once and then check each block with a single BLS pairing.
 * <p>
 * The preference only ever affects which sufficient signature a node publishes; it never decides which partial
 * signatures are accepted. It is ephemeral, learned only from this node's own blocks, and kept with hysteresis:
 * <ul>
 *     <li>A node is <i>timely</i> for a block if its first valid partial signature arrived no later than the grace
 *     period after sufficient weight first arrived.</li>
 *     <li>The preference is kept while every member missed fewer than the miss threshold of the last
 *     {@link #HISTORY_LENGTH} blocks; isolated misses only cost those blocks a fallback signature.</li>
 *     <li>A member that misses too often is replaced, and is not preferred again until it has been timely for the
 *     recovery threshold of consecutive blocks.</li>
 *     <li>A replacement keeps every surviving member, that is, every member still under the miss threshold, even
 *     one that missed the latest block. It favors the most recent fallback signer set when that set keeps every
 *     survivor, is still minimal, and its other members were timely for the latest block, since verifiers have just
 *     seen its aggregate key; otherwise it adds the most consistently timely nodes to the survivors, then the
 *     heaviest, then the lowest node ids.</li>
 * </ul>
 * Observations settle at block starts, once a local attempt's grace deadline has passed, so a new preference only
 * applies to attempts opened after that block boundary; open attempts keep the preference they captured. All work
 * is bounded by the number of parties and {@link #MAX_PENDING_ATTEMPTS}, and none of it is native.
 */
final class PreferredSignerSets {
    private static final Logger log = LogManager.getLogger(PreferredSignerSets.class);

    /**
     * How many of the most recent local blocks are considered when counting a node's misses.
     */
    static final int HISTORY_LENGTH = 16;
    /**
     * The most local attempts that can wait to settle; the oldest is forgotten unobserved beyond this.
     */
    static final int MAX_PENDING_ATTEMPTS = 16;
    /**
     * The longest run of consecutive timely blocks a node's record can count, and so the highest effective recovery
     * threshold.
     */
    static final int MAX_RECOVERY_THRESHOLD = Long.SIZE;

    private static final long NO_CONSTRUCTION_ID = Long.MIN_VALUE;

    /**
     * A preferred signer set captured by a signing attempt.
     *
     * @param constructionId the construction whose weights the set was chosen for
     * @param generation the generation of the construction's preference, increasing with each change
     * @param nodeIds the ids of the nodes in the set
     */
    record Preference(
            long constructionId, long generation, @NonNull Set<Long> nodeIds) {
        Preference {
            nodeIds = Set.copyOf(requireNonNull(nodeIds));
        }
    }

    /**
     * What a settled local attempt shows about the signers of one block.
     *
     * @param constructionId the construction the attempt signed under
     * @param nodeWeights the construction's node weights the attempt captured
     * @param thresholdWeight the weight the attempt had to exceed
     * @param preference the preference the attempt captured, if any
     * @param timely the nodes whose first valid partial signature arrived by the grace deadline
     * @param atThreshold the nodes whose first valid partial signature arrived by the time the threshold was crossed
     * @param published the nodes in the published aggregate, if a signature was published by settlement
     */
    record Settlement(
            long constructionId,
            @NonNull Map<Long, Long> nodeWeights,
            long thresholdWeight,
            @Nullable Preference preference,
            @NonNull Set<Long> timely,
            @NonNull Set<Long> atThreshold,
            @Nullable Set<Long> published) {
        Settlement {
            requireNonNull(nodeWeights);
            timely = Set.copyOf(requireNonNull(timely));
            atThreshold = Set.copyOf(requireNonNull(atThreshold));
            published = published == null ? null : Set.copyOf(published);
        }
    }

    /**
     * A local signing attempt that can be settled once its grace deadline has passed.
     */
    interface LocalAttempt {
        /**
         * Returns the attempt's settlement, or null if it is not settled yet.
         *
         * @param nowNanos the current monotonic time
         * @return the settlement, or null if the attempt is not due yet
         */
        @Nullable
        Settlement settle(long nowNanos);

        /**
         * Whether the attempt ended without ever reaching sufficient weight, so it will never settle.
         */
        boolean isAbandoned();
    }

    /**
     * How a captured preference fared for a settled block.
     */
    enum Availability {
        /** Every member had signed when sufficient weight first arrived. */
        AT_THRESHOLD,
        /** Every member had signed by the grace deadline, but not when sufficient weight first arrived. */
        WITHIN_GRACE,
        /** Some member had not signed by the grace deadline. */
        MISSED
    }

    /**
     * Receives what the policy learns.
     */
    interface Listener {
        /**
         * Called when a block whose attempt captured a preference settles.
         *
         * @param availability how the preference fared
         */
        void onSettled(@NonNull Availability availability);

        /**
         * Called when the preference changes.
         */
        void onPreferenceChanged();
    }

    /**
     * One node's recent timeliness; bit {@code i} of {@code history} is set if the node was timely for the
     * {@code i}-th most recent observed block.
     */
    private static final class NodeRecord {
        private long history;
        private int observed;
        private boolean excluded;

        private void observe(final boolean timely, final int recoveryThreshold) {
            history = (history << 1) | (timely ? 1L : 0L);
            observed = Math.min(observed + 1, Long.SIZE);
            if (excluded && consecutiveTimely() >= recoveryThreshold) {
                // A recovered node starts over with only its recent run of timely blocks
                excluded = false;
                final int run = consecutiveTimely();
                history = run == Long.SIZE ? -1L : (1L << run) - 1;
                observed = run;
            }
        }

        private int misses() {
            final int window = Math.min(observed, HISTORY_LENGTH);
            final long mask = (1L << window) - 1;
            return window - Long.bitCount(history & mask);
        }

        private int consecutiveTimely() {
            return Math.min(observed, Long.numberOfTrailingZeros(~history));
        }
    }

    /**
     * The policy state of one construction.
     */
    private static final class ConstructionState {
        private final Map<Long, NodeRecord> records = new HashMap<>();
        private Map<Long, Long> nodeWeights = Map.of();
        private long thresholdWeight;
        private long generation;

        @Nullable
        private Set<Long> preferred;

        @Nullable
        private Set<Long> lastFallback;
    }

    private final Deque<LocalAttempt> pending = new ArrayDeque<>();
    private final Listener listener;

    private long constructionId = NO_CONSTRUCTION_ID;

    @Nullable
    private ConstructionState state;

    PreferredSignerSets(@NonNull final Listener listener) {
        this.listener = requireNonNull(listener);
    }

    /**
     * Returns the preference a new signing attempt under the given construction should capture, if there is one
     * whose members all still have positive weight, and whose weight exceeds the attempt's threshold.
     *
     * @param constructionId the construction the attempt signs under
     * @param nodeWeights the attempt's node weights
     * @param thresholdWeight the weight the attempt must exceed
     * @return the preference, or null if there is none
     */
    synchronized @Nullable Preference preferenceFor(
            final long constructionId, @NonNull final Map<Long, Long> nodeWeights, final long thresholdWeight) {
        requireNonNull(nodeWeights);
        if (constructionId != this.constructionId || state == null || state.preferred == null) {
            return null;
        }
        long weight = 0;
        for (final var nodeId : state.preferred) {
            final long nodeWeight = nodeWeights.getOrDefault(nodeId, 0L);
            if (nodeWeight <= 0) {
                return null;
            }
            weight += nodeWeight;
        }
        return weight > thresholdWeight ? new Preference(constructionId, state.generation, state.preferred) : null;
    }

    /**
     * Registers a signing attempt for one of this node's own blocks, so it can teach the policy once settled.
     *
     * @param attempt the attempt
     */
    synchronized void registerLocal(@NonNull final LocalAttempt attempt) {
        requireNonNull(attempt);
        if (pending.size() == MAX_PENDING_ATTEMPTS) {
            pending.removeFirst();
        }
        pending.addLast(attempt);
    }

    /**
     * Forgets everything learned about other constructions; only the given construction is learned from now on.
     *
     * @param constructionId the active construction
     */
    synchronized void retainOnly(final long constructionId) {
        if (constructionId != this.constructionId) {
            this.constructionId = constructionId;
            state = null;
        }
    }

    /**
     * Forgets everything, as after restoring a learned state.
     */
    synchronized void clear() {
        constructionId = NO_CONSTRUCTION_ID;
        state = null;
        pending.clear();
    }

    /**
     * Settles every registered attempt whose grace deadline has passed, in registration order, and updates the
     * preference from what they show. Called when a block starts.
     *
     * @param nowNanos the current monotonic time
     * @param missThreshold how many of the last {@link #HISTORY_LENGTH} blocks a member can miss before replacement;
     * treated as at least 1 and at most {@link #HISTORY_LENGTH}
     * @param recoveryThreshold how many consecutive timely blocks a replaced node needs before it is preferred again;
     * treated as at least 1 and at most {@link #MAX_RECOVERY_THRESHOLD}
     */
    synchronized void onBlockStarted(final long nowNanos, final int missThreshold, final int recoveryThreshold) {
        // Out-of-range thresholds would otherwise never replace a member, or never readmit a replaced node
        final int effectiveMissThreshold = Math.clamp(missThreshold, 1, HISTORY_LENGTH);
        final int effectiveRecoveryThreshold = Math.clamp(recoveryThreshold, 1, MAX_RECOVERY_THRESHOLD);
        final var iterator = pending.iterator();
        boolean observed = false;
        while (iterator.hasNext()) {
            final var attempt = iterator.next();
            if (attempt.isAbandoned()) {
                iterator.remove();
                continue;
            }
            final var settlement = attempt.settle(nowNanos);
            if (settlement != null) {
                iterator.remove();
                observed |= observe(settlement, effectiveRecoveryThreshold);
            }
        }
        if (observed) {
            updatePreference(effectiveMissThreshold, effectiveRecoveryThreshold);
        }
    }

    /**
     * Returns the current preferred node ids for the given construction, if any; for tests and diagnostics.
     */
    synchronized @Nullable Set<Long> preferredNodeIds(final long constructionId) {
        return constructionId == this.constructionId && state != null ? state.preferred : null;
    }

    private boolean observe(@NonNull final Settlement settlement, final int recoveryThreshold) {
        final var preference = settlement.preference();
        if (preference != null) {
            final Availability availability;
            if (settlement.atThreshold().containsAll(preference.nodeIds())) {
                availability = Availability.AT_THRESHOLD;
            } else if (settlement.timely().containsAll(preference.nodeIds())) {
                availability = Availability.WITHIN_GRACE;
            } else {
                availability = Availability.MISSED;
            }
            listener.onSettled(availability);
        }
        // Only blocks signed under the active construction teach the policy
        if (settlement.constructionId() != constructionId) {
            return false;
        }
        if (state == null) {
            state = new ConstructionState();
        }
        final var current = state;
        current.nodeWeights = settlement.nodeWeights();
        current.thresholdWeight = settlement.thresholdWeight();
        current.records.keySet().retainAll(current.nodeWeights.keySet());
        settlement.nodeWeights().forEach((nodeId, weight) -> {
            if (weight > 0) {
                current.records
                        .computeIfAbsent(nodeId, ignore -> new NodeRecord())
                        .observe(settlement.timely().contains(nodeId), recoveryThreshold);
            }
        });
        final var published = settlement.published();
        if (published != null && !published.equals(current.preferred)) {
            current.lastFallback = published;
        }
        return true;
    }

    private void updatePreference(final int missThreshold, final int recoveryThreshold) {
        final var current = requireNonNull(state);
        final var preferred = current.preferred;
        if (preferred != null && weightOf(preferred, current) > current.thresholdWeight) {
            boolean healthy = true;
            for (final var nodeId : preferred) {
                final var record = current.records.get(nodeId);
                if (record != null && record.misses() >= missThreshold) {
                    record.excluded = true;
                    healthy = false;
                }
            }
            if (healthy) {
                return;
            }
        }
        final var replacement = select(current, missThreshold, recoveryThreshold);
        if (replacement != null && replacement.equals(preferred)) {
            return;
        }
        if (replacement == null && preferred == null) {
            return;
        }
        current.preferred = replacement;
        current.generation++;
        listener.onPreferenceChanged();
        log.info(
                "Preferred hinTS signer set for construction #{} is now {} (generation {})",
                constructionId,
                replacement == null ? "unset" : new TreeSet<>(replacement),
                current.generation);
    }

    private @Nullable Set<Long> select(
            @NonNull final ConstructionState current, final int missThreshold, final int recoveryThreshold) {
        final var preferred = current.preferred == null ? Set.<Long>of() : current.preferred;
        final var eligible = new ArrayList<Long>();
        final var survivors = new HashSet<Long>();
        long eligibleWeight = 0;
        for (final var entry : current.records.entrySet()) {
            final long nodeId = entry.getKey();
            final var record = entry.getValue();
            // A surviving member stays eligible while it is under the miss threshold, just as it stays preferred;
            // any other node must have been timely for the latest block, and a replaced node must have recovered
            final boolean survivor = !record.excluded && preferred.contains(nodeId);
            final int requiredRun = record.excluded ? recoveryThreshold : survivor ? 0 : 1;
            if (record.misses() < missThreshold && record.consecutiveTimely() >= requiredRun) {
                eligible.add(nodeId);
                eligibleWeight += current.nodeWeights.getOrDefault(nodeId, 0L);
                if (survivor) {
                    survivors.add(nodeId);
                }
            }
        }
        if (eligibleWeight <= current.thresholdWeight) {
            return null;
        }
        final var fallback = current.lastFallback;
        if (fallback != null
                && fallback.containsAll(survivors)
                && eligible.containsAll(fallback)
                && isMinimalSufficient(fallback, current)) {
            return fallback;
        }
        final List<Long> ordered = new ArrayList<>(eligible);
        ordered.sort(Comparator.<Long, Boolean>comparing(nodeId -> !survivors.contains(nodeId))
                .thenComparing(
                        nodeId -> Math.min(
                                HISTORY_LENGTH, current.records.get(nodeId).consecutiveTimely()),
                        Comparator.reverseOrder())
                .thenComparing(nodeId -> current.nodeWeights.getOrDefault(nodeId, 0L), Comparator.reverseOrder())
                .thenComparing(Comparator.naturalOrder()));
        final var chosen = new ArrayList<Long>();
        long weight = 0;
        for (final var nodeId : ordered) {
            chosen.add(nodeId);
            weight += current.nodeWeights.getOrDefault(nodeId, 0L);
            if (weight > current.thresholdWeight) {
                break;
            }
        }
        // Each surplus member is one more node every future block depends on, so drop the least preferred first
        for (int i = chosen.size() - 1; i >= 0; i--) {
            final long memberWeight = current.nodeWeights.getOrDefault(chosen.get(i), 0L);
            if (weight - memberWeight > current.thresholdWeight) {
                weight -= memberWeight;
                chosen.remove(i);
            }
        }
        return Set.copyOf(chosen);
    }

    private static boolean isMinimalSufficient(
            @NonNull final Set<Long> nodeIds, @NonNull final ConstructionState state) {
        final long weight = weightOf(nodeIds, state);
        if (weight <= state.thresholdWeight) {
            return false;
        }
        for (final var nodeId : nodeIds) {
            if (weight - state.nodeWeights.getOrDefault(nodeId, 0L) > state.thresholdWeight) {
                return false;
            }
        }
        return true;
    }

    private static long weightOf(@NonNull final Set<Long> nodeIds, @NonNull final ConstructionState state) {
        long weight = 0;
        for (final var nodeId : nodeIds) {
            weight += state.nodeWeights.getOrDefault(nodeId, 0L);
        }
        return weight;
    }
}
