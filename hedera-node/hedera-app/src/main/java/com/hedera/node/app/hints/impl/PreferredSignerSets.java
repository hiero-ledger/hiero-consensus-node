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
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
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
 *     {@link #HISTORY_LENGTH} settled blocks; isolated misses only cost those blocks a fallback signature.</li>
 *     <li>A member that misses too often is replaced, and is not preferred again until it has been timely for the
 *     recovery threshold of consecutive settled blocks.</li>
 *     <li>A replacement keeps every surviving member, that is, every member still under the miss threshold, even
 *     one that missed the latest block. It favors the most recent fallback signer set when that set keeps every
 *     survivor, is still minimal, and its other members were timely for the latest block, since verifiers have just
 *     seen its aggregate key; otherwise it adds the most consistently timely nodes to the survivors, then the
 *     heaviest, then the lowest node ids.</li>
 * </ul>
 * Each local block gets a sequence number when its attempt is registered, and settles once its own grace deadline
 * has passed, so blocks can settle out of order. The miss window, the runs of timely blocks, and the most recent
 * fallback are therefore always taken in block order; a run never extends past a block that has yet to settle.
 * Observations settle at block starts, so a new preference only applies to attempts opened after that block boundary;
 * open attempts keep the preference they captured.
 * <p>
 * Observations are kept only while they can still teach. An attempt records arrivals before this node knows whether
 * it signs one of this node's own blocks, but at most {@link #MAX_PROVISIONAL_ATTEMPTS} attempts do so at once, and
 * at most {@link #MAX_PENDING_ATTEMPTS} local attempts wait to settle; an attempt beyond either bound, abandoned, or
 * settled forgets its observations. All work is bounded by the number of parties and these bounds, and none of it is
 * native.
 */
final class PreferredSignerSets {
    private static final Logger log = LogManager.getLogger(PreferredSignerSets.class);

    /**
     * How many of the most recent settled local blocks are considered when counting a node's misses.
     */
    static final int HISTORY_LENGTH = 16;
    /**
     * The most local attempts that can wait to settle; the oldest forgets its observations beyond this.
     */
    static final int MAX_PENDING_ATTEMPTS = 16;
    /**
     * The most attempts that can keep observations before this node knows whether they sign one of its own blocks;
     * the oldest forgets its observations beyond this.
     */
    static final int MAX_PROVISIONAL_ATTEMPTS = 16;
    /**
     * How many of the most recent settled local blocks are remembered for each construction; so also the longest run
     * of timely blocks that can be counted, and the highest effective recovery threshold.
     */
    static final int MAX_RECOVERY_THRESHOLD = 64;

    private static final long NO_CONSTRUCTION_ID = Long.MIN_VALUE;
    private static final long NO_SEQUENCE = Long.MIN_VALUE;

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
     * @param atThreshold the nodes whose partial signatures had been admitted when sufficient weight first arrived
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
     * A signing attempt whose observations can teach the policy once it settles, if it signs one of this node's
     * own blocks.
     */
    interface LocalAttempt {
        /**
         * Returns the attempt's settlement once its grace deadline has passed, after which the attempt forgets its
         * observations; or null if it is not due yet.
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

        /**
         * Forgets the attempt's observations and stops recording new ones; it never settles after this.
         */
        void forgetObservations();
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
     * A local attempt waiting to settle, with the sequence number of its block among this node's own blocks.
     */
    private record Pending(long sequence, @NonNull LocalAttempt attempt) {}

    /**
     * Whether one node is excluded from the preference, and which settled blocks still count for it.
     */
    private static final class NodeRecord {
        private boolean excluded;
        // Blocks before this sequence number no longer count for the node, since it recovered after them
        private long countsFrom = NO_SEQUENCE;
    }

    /**
     * The policy state of one construction.
     */
    private static final class ConstructionState {
        // The nodes that were timely for each remembered settled block, by the block's sequence number
        private final NavigableMap<Long, Set<Long>> timelyBySequence = new TreeMap<>();
        private final Map<Long, NodeRecord> records = new HashMap<>();
        private Map<Long, Long> nodeWeights = Map.of();
        private long thresholdWeight;
        private long generation;

        @Nullable
        private Set<Long> preferred;

        @Nullable
        private Set<Long> lastFallback;

        private long lastFallbackSequence = NO_SEQUENCE;

        /**
         * Counts the blocks the node missed among the last {@link #HISTORY_LENGTH} settled blocks that still count
         * for it.
         */
        private int misses(final long nodeId, @NonNull final NodeRecord record) {
            int window = 0;
            int misses = 0;
            for (final var entry : timelyBySequence.descendingMap().entrySet()) {
                if (window == HISTORY_LENGTH || entry.getKey() < record.countsFrom) {
                    break;
                }
                window++;
                if (!entry.getValue().contains(nodeId)) {
                    misses++;
                }
            }
            return misses;
        }

        /**
         * Counts the consecutive settled blocks, ending with the latest, for which the node was timely; the run
         * stops at any block that no longer counts for the node, and before any block older than the given barrier.
         */
        private int consecutiveTimely(final long nodeId, @NonNull final NodeRecord record, final long barrier) {
            int run = 0;
            for (final var entry : timelyBySequence.descendingMap().entrySet()) {
                final long sequence = entry.getKey();
                if (sequence < record.countsFrom
                        || sequence < barrier
                        || !entry.getValue().contains(nodeId)) {
                    break;
                }
                run++;
            }
            return run;
        }
    }

    private final Deque<LocalAttempt> provisional = new ArrayDeque<>();
    private final Deque<Pending> pending = new ArrayDeque<>();
    private final Listener listener;

    private long constructionId = NO_CONSTRUCTION_ID;
    private long nextSequence;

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
     * Registers a new signing attempt that may turn out to sign one of this node's own blocks; until it does, it is
     * one of at most {@link #MAX_PROVISIONAL_ATTEMPTS} provisional attempts, and the oldest forgets its observations
     * beyond that bound.
     *
     * @param attempt the attempt
     */
    synchronized void registerProvisional(@NonNull final LocalAttempt attempt) {
        requireNonNull(attempt);
        if (provisional.size() == MAX_PROVISIONAL_ATTEMPTS) {
            provisional.removeFirst().forgetObservations();
        }
        provisional.addLast(attempt);
    }

    /**
     * Registers a provisional attempt as signing this node's next own block, so it can teach the policy once
     * settled; an attempt that is no longer provisional has forgotten its observations, so it is ignored.
     *
     * @param attempt the attempt
     */
    synchronized void registerLocal(@NonNull final LocalAttempt attempt) {
        requireNonNull(attempt);
        if (!provisional.remove(attempt)) {
            return;
        }
        if (pending.size() == MAX_PENDING_ATTEMPTS) {
            pending.removeFirst().attempt().forgetObservations();
        }
        pending.addLast(new Pending(nextSequence++, attempt));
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
     * Forgets everything, as after restoring a learned state; every registered attempt forgets its observations.
     */
    synchronized void clear() {
        constructionId = NO_CONSTRUCTION_ID;
        state = null;
        provisional.forEach(LocalAttempt::forgetObservations);
        provisional.clear();
        pending.forEach(next -> next.attempt().forgetObservations());
        pending.clear();
    }

    /**
     * Settles every local attempt whose grace deadline has passed, and updates the preference from what they show,
     * taking their blocks in block order. Attempts that ended without sufficient weight forget their observations.
     * Called when a block starts.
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
        provisional.removeIf(attempt -> {
            final boolean abandoned = attempt.isAbandoned();
            if (abandoned) {
                attempt.forgetObservations();
            }
            return abandoned;
        });
        final var iterator = pending.iterator();
        boolean observed = false;
        while (iterator.hasNext()) {
            final var next = iterator.next();
            final var attempt = next.attempt();
            if (attempt.isAbandoned()) {
                iterator.remove();
                attempt.forgetObservations();
                continue;
            }
            final var settlement = attempt.settle(nowNanos);
            if (settlement != null) {
                iterator.remove();
                observed |= observe(settlement, next.sequence());
            }
        }
        if (observed) {
            final var current = requireNonNull(state);
            final long barrier = barrierFor(current);
            recover(current, effectiveRecoveryThreshold, barrier);
            updatePreference(current, effectiveMissThreshold, effectiveRecoveryThreshold, barrier);
        }
    }

    /**
     * Returns the current preferred node ids for the given construction, if any; for tests and diagnostics.
     */
    synchronized @Nullable Set<Long> preferredNodeIds(final long constructionId) {
        return constructionId == this.constructionId && state != null ? state.preferred : null;
    }

    private boolean observe(@NonNull final Settlement settlement, final long sequence) {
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
        final var remembered = current.timelyBySequence;
        current.nodeWeights = settlement.nodeWeights();
        current.thresholdWeight = settlement.thresholdWeight();
        current.records.keySet().retainAll(current.nodeWeights.keySet());
        current.nodeWeights.forEach((nodeId, weight) -> {
            if (weight > 0) {
                current.records.computeIfAbsent(nodeId, ignore -> new NodeRecord());
            }
        });
        remembered.put(sequence, settlement.timely());
        if (remembered.size() > MAX_RECOVERY_THRESHOLD
                && remembered.pollFirstEntry().getKey() == sequence) {
            // Older than every remembered block, so it can no longer count for anything
            return false;
        }
        final var published = settlement.published();
        if (published != null && sequence > current.lastFallbackSequence && !published.equals(current.preferred)) {
            current.lastFallback = published;
            current.lastFallbackSequence = sequence;
        }
        return true;
    }

    /**
     * Returns the sequence number of the latest block still waiting to settle that is older than the latest settled
     * block, if any; a run of timely blocks cannot reach past it until it settles.
     */
    private long barrierFor(@NonNull final ConstructionState current) {
        final long latestSettled = current.timelyBySequence.lastKey();
        long barrier = NO_SEQUENCE;
        for (final var next : pending) {
            if (next.sequence() < latestSettled) {
                barrier = Math.max(barrier, next.sequence());
            }
        }
        return barrier;
    }

    /**
     * Readmits every replaced node that has now been timely for the recovery threshold of consecutive blocks; a
     * recovered node starts over with only that run.
     */
    private static void recover(
            @NonNull final ConstructionState current, final int recoveryThreshold, final long barrier) {
        current.records.forEach((nodeId, record) -> {
            if (!record.excluded) {
                return;
            }
            final int run = current.consecutiveTimely(nodeId, record, barrier);
            if (run >= recoveryThreshold) {
                record.excluded = false;
                // The run's oldest block is the run-th most recent one
                record.countsFrom = current.timelyBySequence.descendingKeySet().stream()
                        .skip(run - 1L)
                        .findFirst()
                        .orElseThrow();
            }
        });
    }

    private void updatePreference(
            @NonNull final ConstructionState current,
            final int missThreshold,
            final int recoveryThreshold,
            final long barrier) {
        final var preferred = current.preferred;
        if (preferred != null && weightOf(preferred, current) > current.thresholdWeight) {
            boolean healthy = true;
            for (final var nodeId : preferred) {
                final var record = current.records.get(nodeId);
                if (record != null && current.misses(nodeId, record) >= missThreshold) {
                    record.excluded = true;
                    healthy = false;
                }
            }
            if (healthy) {
                return;
            }
        }
        final var replacement = select(current, missThreshold, recoveryThreshold, barrier);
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
            @NonNull final ConstructionState current,
            final int missThreshold,
            final int recoveryThreshold,
            final long barrier) {
        final var preferred = current.preferred == null ? Set.<Long>of() : current.preferred;
        final var eligible = new ArrayList<Long>();
        final var survivors = new HashSet<Long>();
        final Map<Long, Integer> runs = new HashMap<>();
        long eligibleWeight = 0;
        for (final var entry : current.records.entrySet()) {
            final long nodeId = entry.getKey();
            final var record = entry.getValue();
            // A surviving member stays eligible while it is under the miss threshold, just as it stays preferred;
            // any other node must have been timely for the latest block, and a replaced node must have recovered
            final boolean survivor = !record.excluded && preferred.contains(nodeId);
            final int requiredRun = record.excluded ? recoveryThreshold : survivor ? 0 : 1;
            final int run = current.consecutiveTimely(nodeId, record, barrier);
            if (current.misses(nodeId, record) < missThreshold && run >= requiredRun) {
                eligible.add(nodeId);
                runs.put(nodeId, run);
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
                .thenComparing(nodeId -> Math.min(HISTORY_LENGTH, runs.get(nodeId)), Comparator.reverseOrder())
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
