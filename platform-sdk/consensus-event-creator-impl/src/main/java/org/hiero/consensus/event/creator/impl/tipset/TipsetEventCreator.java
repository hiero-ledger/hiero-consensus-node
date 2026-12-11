// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.creator.impl.tipset;

import static com.swirlds.logging.legacy.LogMarker.INVALID_EVENT_ERROR;
import static java.util.Objects.requireNonNull;

import com.swirlds.base.time.Time;
import com.swirlds.base.utility.Pair;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.legacy.LogMarker;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;
import org.hiero.base.crypto.BytesSigner;
import org.hiero.base.utility.ListUtils;
import org.hiero.consensus.crypto.PbjStreamHasher;
import org.hiero.consensus.event.creator.config.EventCreationConfig;
import org.hiero.consensus.event.creator.impl.EventCreator;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.QuiescenceCommand;
import org.hiero.consensus.main.model.TimestampedTransaction;
import org.hiero.consensus.main.model.legacy.EventTransactionSupplier;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.event.UnsignedEvent;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceIds;
import org.hiero.consensus.tracing.Tracer;

/**
 * Responsible for creating new events using the tipset algorithm.
 */
public class TipsetEventCreator implements EventCreator {

    private static final Logger logger = LogManager.getLogger(TipsetEventCreator.class);

    private final Time time;
    private final SecureRandom random;
    private final BytesSigner signer;
    private final NodeId selfId;
    private final TipsetTracker tipsetTracker;
    private final TipsetWeightCalculator tipsetWeightCalculator;
    private final ChildlessEventTracker childlessOtherEventTracker;
    private final EventTransactionSupplier transactionSupplier;
    private final int maxOtherParents;
    private EventWindow eventWindow;
    /** The wall-clock time when the event window was last updated */
    private Instant lastReceivedEventWindow;

    /**
     * The address book for the current network.
     */
    private final RosterWrapper roster;

    /**
     * The size of the current address book.
     */
    private final int networkSize;

    /**
     * The selfishness score is divided by this number to get the probability of creating an event that reduces the
     * selfishness score. The higher this number is, the lower the probability is that an event will be created that
     * reduces the selfishness score.
     */
    private final double antiSelfishnessFactor;

    /**
     * The metrics for the tipset algorithm.
     */
    private final TipsetMetrics tipsetMetrics;

    /**
     * The last event created by this node.
     */
    private PlatformEvent lastSelfEvent;

    private final RateLimitedLogger zeroAdvancementWeightLogger;
    private final RateLimitedLogger noParentFoundLogger;

    /**
     * Event hasher for unsigned events.
     */
    private final PbjStreamHasher eventHasher;

    /**
     * Current QuiescenceCommand of the system
     */
    private QuiescenceCommand quiescenceCommand = QuiescenceCommand.DONT_QUIESCE;

    /**
     * We want to allow creation of only one event to break quiescence until normal events starts flowing through
     */
    private boolean breakQuiescenceEventCreated;

    /**
     * Create a new tipset event creator.
     *
     * @param configuration       the configuration for the event creator
     * @param metrics             the metrics for the event creator
     * @param time                provides the time source for the event creator
     * @param random              a source of randomness that must be cryptographically secure
     * @param signer              used for signing things with this node's private key
     * @param roster              the active roster
     * @param selfId              this node's ID
     * @param transactionSupplier provides transactions to be included in new events
     * @param tipsetTracker       tracks the tipsets of the events, for this node and the same roster
     */
    public TipsetEventCreator(
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final SecureRandom random,
            @NonNull final BytesSigner signer,
            @NonNull final RosterWrapper roster,
            @NonNull final NodeId selfId,
            @NonNull final EventTransactionSupplier transactionSupplier,
            @NonNull final TipsetTracker tipsetTracker) {

        this.time = requireNonNull(time);
        this.random = requireNonNull(random);
        this.signer = requireNonNull(signer);
        this.selfId = requireNonNull(selfId);
        this.transactionSupplier = requireNonNull(transactionSupplier);
        this.roster = requireNonNull(roster);
        this.tipsetTracker = requireNonNull(tipsetTracker);

        final EventCreationConfig eventCreationConfig = configuration.getConfigData(EventCreationConfig.class);

        antiSelfishnessFactor = Math.max(1.0, eventCreationConfig.antiSelfishnessFactor());
        tipsetMetrics = new TipsetMetrics(configuration, metrics, time, roster);
        childlessOtherEventTracker = new ChildlessEventTracker();
        tipsetWeightCalculator = new TipsetWeightCalculator(
                configuration, time, roster, selfId, tipsetTracker, childlessOtherEventTracker);
        networkSize = roster.size();

        zeroAdvancementWeightLogger = new RateLimitedLogger(logger, time, Duration.ofMinutes(1));
        noParentFoundLogger = new RateLimitedLogger(logger, time, Duration.ofMinutes(1));

        eventWindow = EventWindow.getGenesisEventWindow();
        lastReceivedEventWindow = time.now();
        eventHasher = new PbjStreamHasher();
        maxOtherParents = eventCreationConfig.maxOtherParents();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Advancing {@code lastSelfEvent} relies on self events arriving in topological order, so that the child of the
     * held event is offered before any of its own descendants. Nothing here enforces that; it is a property of the
     * intake pipeline, which the orphan buffer establishes and the stages below it preserve.
     */
    @Override
    public void registerEvent(@NonNull final PlatformEvent event) {
        if (eventWindow.isAncient(event)) {
            return;
        }

        final NodeId eventCreator = event.getCreatorId();
        if (!roster.contains(eventCreator)) {
            return;
        }
        final boolean selfEvent = eventCreator.equals(selfId);

        if (selfEvent) {
            if (lastSelfEvent == null) {
                updateLastSelfEvent(event);
            } else if (event.getBirthRound() > lastSelfEvent.getBirthRound()) {
                // The incoming self event has a higher birth round than lastSelfEvent, therefore it is
                // either higher in the hashgraph as a non-branched event, or it is a branched event.
                // In the first case, it must be adopted. In the second case, it might not be as higher
                // as lastSelfEvent structurally, but since it has a higher birth round it was created
                // at a later point in consensus and there is no downside in adopting it.
                updateLastSelfEvent(event);
            } else if (event.getSelfParent() != null && event.getSelfParent().equals(lastSelfEvent.getDescriptor())) {
                // If we ingest a self event that is a child of lastSelfEvent, it is by definition higher
                // in the hashgraph and must be adopted.
                updateLastSelfEvent(event);
            }
        } else {
            tipsetTracker.addPeerEvent(event);
            childlessOtherEventTracker.addEvent(event);
        }
    }

    private void updateLastSelfEvent(@NonNull final PlatformEvent selfEvent) {
        lastSelfEvent = selfEvent;
        childlessOtherEventTracker.registerSelfEventParents(selfEvent.getOtherParents());
        tipsetTracker.addSelfEvent(selfEvent.getDescriptor(), selfEvent.getAllParents());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setEventWindow(@NonNull final EventWindow eventWindow) {
        this.eventWindow = requireNonNull(eventWindow);
        this.lastReceivedEventWindow = time.now();
        tipsetTracker.setEventWindow(eventWindow);
        childlessOtherEventTracker.pruneOldEvents(eventWindow);
    }

    @Override
    public void quiescenceCommand(@NonNull final QuiescenceCommand quiescenceCommand) {
        this.quiescenceCommand = requireNonNull(quiescenceCommand);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Nullable
    public PlatformEvent maybeCreateEvent() {
        if (quiescenceCommand == QuiescenceCommand.QUIESCE) {
            return null;
        }
        UnsignedEvent event = maybeCreateUnsignedEvent();
        if (event != null) {
            breakQuiescenceEventCreated = false;
        } else if (quiescenceCommand == QuiescenceCommand.BREAK_QUIESCENCE && !breakQuiescenceEventCreated) {
            event = createQuiescenceBreakEvent();
            breakQuiescenceEventCreated = true;
            logger.info(LogMarker.STARTUP.getMarker(), "Created quiescence breaking event ({})", event.getDescriptor());
        }
        if (event != null) {
            lastSelfEvent = signEvent(event);
            return lastSelfEvent;
        }
        return null;
    }

    /**
     * For simplicity, we will always create an event based only on single self parent; this is a special rare case and
     * it will unblock the network
     *
     * @return new event based only on self parent
     */
    @NonNull
    private UnsignedEvent createQuiescenceBreakEvent() {
        return buildAndProcessEvent();
    }

    @Nullable
    private UnsignedEvent maybeCreateUnsignedEvent() {
        if (networkSize == 1) {
            // Special case: network of size 1.
            // We can always create a new event, no need to run the tipset algorithm.
            // In a network of size one, we create events without other parents.
            return buildAndProcessEvent();
        }

        return createEventCombinedAlgorithm();
    }

    @NonNull
    private PlatformEvent signEvent(final UnsignedEvent event) {
        final PlatformEvent platformEvent =
                new PlatformEvent(event, signer.sign(event.getHash().getBytes()), EventOrigin.RUNTIME);
        platformEvent.setTimeReceived(time.now());
        return platformEvent;
    }

    /**
     * Create an event using the other parent with the best tipset advancement weight, possibly mixing a single other
     * parent to reduce selfishness.
     *
     * @return the new event, or null if it is not legal to create a new event
     */
    @Nullable
    private UnsignedEvent createEventCombinedAlgorithm() {
        final List<PlatformEvent> possibleOtherParents =
                new ArrayList<>(childlessOtherEventTracker.getChildlessEvents());
        Collections.shuffle(possibleOtherParents, random);

        final List<PlatformEvent> bestParents = possibleOtherParents.stream()
                .map(op -> {
                    final List<EventDescriptorWrapper> parents = new ArrayList<>(2);
                    parents.add(op.getDescriptor());
                    if (lastSelfEvent != null) {
                        parents.add(lastSelfEvent.getDescriptor());
                    }
                    return new Pair<>(op, tipsetWeightCalculator.getTheoreticalAdvancementWeight(parents));
                })
                .filter(p -> p.right().isNonZero())
                .sorted(Comparator.comparing(Pair::right))
                .map(Pair::left)
                .toList();

        final PlatformEvent[] chosenBestParents;
        if (bestParents.size() > maxOtherParents) {
            chosenBestParents = bestParents
                    .subList(bestParents.size() - maxOtherParents, bestParents.size())
                    .toArray(new PlatformEvent[0]);
        } else {
            chosenBestParents = bestParents.toArray(new PlatformEvent[0]);
        }

        if (chosenBestParents.length == 0) {
            // If there are no available other parents, it is only legal to create a new event if we are
            // creating a genesis event. In order to create a genesis event, we must have never created
            // an event before and the current event window must have never been advanced.
            if (!eventWindow.isGenesis() || lastSelfEvent != null) {
                // event creation isn't legal
                return null;
            }

            // we are creating a genesis event, so we can use a null other parent
            return buildAndProcessEvent();
        }

        final long selfishness = tipsetWeightCalculator.getMaxSelfishnessScore();
        tipsetMetrics.getSelfishnessMetric().update(selfishness);

        // Never bother with anti-selfishness techniques if we have a selfishness score of 1.
        // We are pretty much guaranteed to be selfish to ~1/3 of other nodes by a score of 1.
        final double beNiceChance = (selfishness - 1) / antiSelfishnessFactor;

        boolean replacedBestParentForSelfishness = false;

        if (beNiceChance > 0 && random.nextDouble() < beNiceChance) {
            // replace one of the best parents with the one chosen to reduce selfishness
            final PlatformEvent selflessParent = selectParentToReduceSelfishness();
            // in ideal case, it shouldn't be null, but there is certain chance of tipset indices getting corrupted
            // so we want to fall back to weight advancement
            if (selflessParent != null) {
                // if we already contain that event, everything is good
                if (!contains(chosenBestParents, selflessParent)) {
                    // otherwise, replace the least important parent with one we have chosen to reduce selfishness
                    // please note in case of single-parent events, this will replace the only parent
                    chosenBestParents[0] = selflessParent;
                    replacedBestParentForSelfishness = true;
                }
            }
        }

        for (int i = 0; i < chosenBestParents.length; i++) {
            if (replacedBestParentForSelfishness && i == 0) {
                tipsetMetrics
                        .getPityParentMetric(chosenBestParents[i].getCreatorId())
                        .cycle();
            } else {
                tipsetMetrics
                        .getTipsetParentMetric(chosenBestParents[i].getCreatorId())
                        .cycle();
            }
        }

        return buildAndProcessEvent(chosenBestParents);
    }

    /**
     * Check if given element is present inside the array
     * @param array collection to check
     * @param element element to look for
     * @return true if element is contained in array, false otherwise
     */
    private static <T> boolean contains(@NonNull final T[] array, @NonNull final T element) {
        for (final T entry : array) {
            if (element.equals(entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Select a parent event that reduces the selfishness score.
     *
     * @return parent to reduce selfishness
     */
    @Nullable
    private PlatformEvent selectParentToReduceSelfishness() {
        final Collection<PlatformEvent> possibleOtherParents = childlessOtherEventTracker.getChildlessEvents();
        final List<PlatformEvent> ignoredNodes = new ArrayList<>(possibleOtherParents.size());

        // Choose a random ignored node, weighted by how much it is currently being ignored.

        // First, figure out who is an ignored node and sum up all selfishness scores.
        int selfishnessSum = 0;
        final List<Integer> selfishnessScores = new ArrayList<>(possibleOtherParents.size());
        for (final PlatformEvent possibleIgnoredNode : possibleOtherParents) {
            final int selfishness =
                    tipsetWeightCalculator.getSelfishnessScoreForNode(possibleIgnoredNode.getCreatorId());

            final List<EventDescriptorWrapper> theoreticalParents = new ArrayList<>(2);
            theoreticalParents.add(possibleIgnoredNode.getDescriptor());
            if (lastSelfEvent == null) {
                throw new IllegalStateException("lastSelfEvent is null");
            }
            theoreticalParents.add(lastSelfEvent.getDescriptor());

            final TipsetAdvancementWeight advancementWeight =
                    tipsetWeightCalculator.getTheoreticalAdvancementWeight(theoreticalParents);

            if (selfishness > 1) {
                if (advancementWeight.isNonZero()) {
                    ignoredNodes.add(possibleIgnoredNode);
                    selfishnessScores.add(selfishness);
                    selfishnessSum += selfishness;
                } else {
                    // Note: if selfishness score is greater than 1, it is mathematically not possible
                    // for the advancement score to be zero. But in the interest in extreme caution,
                    // we check anyway, since it is very important never to create events with
                    // an advancement score of zero.
                    zeroAdvancementWeightLogger.warn(
                            INVALID_EVENT_ERROR.getMarker(),
                            "selfishness score is {} but advancement score is zero for {}.\n{}",
                            selfishness,
                            possibleIgnoredNode,
                            this);
                }
            }
        }

        if (ignoredNodes.isEmpty()) {
            // Note: this should be impossible, since we will not enter this method in the first
            // place if there are no ignored nodes. But better to be safe than sorry, and returning null
            // is an acceptable way of saying "I can't create an event right now".
            noParentFoundLogger.warn(
                    INVALID_EVENT_ERROR.getMarker(), "failed to locate eligible ignored node to use as a parent");
            return null;
        }

        // Choose a random ignored node.
        final int choice = random.nextInt(selfishnessSum);
        int runningSum = 0;
        for (int i = 0; i < ignoredNodes.size(); i++) {
            runningSum += selfishnessScores.get(i);
            if (choice < runningSum) {
                final PlatformEvent ignoredNode = ignoredNodes.get(i);
                return ignoredNode;
            }
        }

        // This should be impossible.
        throw new IllegalStateException("Failed to find an other parent");
    }

    /**
     * Given the list of other parents, build the next self event and process it.
     *
     * @param otherParents the other parents, or zero length arglist if there is no other parents
     * @return the new event
     */
    @NonNull
    private UnsignedEvent buildAndProcessEvent(@NonNull final PlatformEvent... otherParents) {
        final List<EventDescriptorWrapper> otherParentDescriptors;

        if (otherParents.length == 0) {
            otherParentDescriptors = List.of();
        } else {
            otherParentDescriptors = ListUtils.mapToCopy(otherParents, PlatformEvent::getDescriptor);
        }
        final UnsignedEvent event = assembleEventObject(otherParents);

        tipsetTracker.addSelfEvent(event.getDescriptor(), event.getMetadata().getAllParents());
        final TipsetAdvancementWeight advancementWeight =
                tipsetWeightCalculator.addEventAndGetAdvancementWeight(event.getDescriptor());
        final double weightRatio = advancementWeight.advancementWeight()
                / (double) tipsetWeightCalculator.getMaximumPossibleAdvancementWeight();
        tipsetMetrics.getTipsetAdvancementMetric().update(weightRatio);
        tipsetMetrics.getMopMetric().update(otherParents.length);

        childlessOtherEventTracker.registerSelfEventParents(otherParentDescriptors);

        return event;
    }

    /**
     * Given the parents, assemble the event object.
     *
     * @param otherParents list of the other parents
     * @return the event
     */
    @NonNull
    private UnsignedEvent assembleEventObject(final PlatformEvent... otherParents) {
        final Instant timeTransactionsTaken = time.now();
        final List<TimestampedTransaction> transactions = transactionSupplier.getTransactionsForEvent();
        // the transaction latency leaves out priority transactions: they overtake the others in the pool, and most of
        // them are state signatures, which arrive at the rate of rounds rather than with the load
        final List<Instant> transactionReceivedTimes = new ArrayList<>(transactions.size());
        for (final TimestampedTransaction transaction : transactions) {
            if (!transaction.priority()) {
                transactionReceivedTimes.add(transaction.receivedTime());
            }
        }
        tipsetMetrics.recordPoolWait(timeTransactionsTaken, transactionReceivedTimes);
        final List<PlatformEvent> allParents = new ArrayList<>(1 + otherParents.length);
        if (lastSelfEvent != null) {
            allParents.add(lastSelfEvent);
        }
        for (final PlatformEvent otherParent : otherParents) {
            if (otherParent != null) {
                allParents.add(otherParent);
            }
        }
        final List<EventDescriptorWrapper> allParentDescriptors =
                ListUtils.mapToCopy(allParents, PlatformEvent::getDescriptor);

        // Captured once and reused below (both for the trace ID and the event itself) rather than
        // calling calculateNewEventCreationTime() twice -- the two calls could otherwise observe
        // different wall-clock instants and disagree, and TraceIds.eventTraceId() needs the exact
        // same creation time the constructed event ends up with for the ID to be reproducible.
        final Instant newEventCreationTime = calculateNewEventCreationTime(lastSelfEvent, allParents, transactions);
        final long newEventId = Tracer.ENABLED
                ? TraceIds.eventTraceId(
                        selfId.id(),
                        eventWindow.newEventBirthRound(),
                        newEventCreationTime.getEpochSecond(),
                        newEventCreationTime.getNano())
                : 0L;
        if (Tracer.ENABLED) {
            for (final TimestampedTransaction tx : transactions) {
                Tracer.transaction(tx.traceId(), newEventId, Point.CN_ASSIGNED_TO_EVENT);
            }
        }

        final UnsignedEvent event = new UnsignedEvent(
                selfId,
                allParentDescriptors,
                eventWindow.newEventBirthRound(),
                newEventCreationTime,
                ListUtils.mapToCopy(transactions, TimestampedTransaction::transaction),
                random.nextLong(0, roster.size() + 1),
                timeTransactionsTaken,
                transactionReceivedTimes);
        eventHasher.hashUnsignedEvent(event);
        if (Tracer.ENABLED) {
            Tracer.event(newEventId, 0L, Point.EVENT_HASHED);
        }

        return event;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void clear() {
        tipsetTracker.clear();
        childlessOtherEventTracker.clear();
        tipsetWeightCalculator.clear();
        eventWindow = EventWindow.getGenesisEventWindow();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        sb.append("Event window: ").append(tipsetTracker.getEventWindow()).append("\n");
        sb.append("Latest self event: ").append(lastSelfEvent).append("\n");
        sb.append(tipsetWeightCalculator);

        sb.append("Childless events:");
        final Collection<PlatformEvent> childlessEvents = childlessOtherEventTracker.getChildlessEvents();
        if (childlessEvents.isEmpty()) {
            sb.append(" none\n");
        } else {
            sb.append("\n");
            for (final PlatformEvent event : childlessEvents) {
                final Tipset tipset = tipsetTracker.getTipset(event.getDescriptor());
                sb.append("  - ").append(event).append(" ").append(tipset).append("\n");
            }
        }

        return sb.toString();
    }

    /**
     * Calculate the creation time for a new event. The creation time should be the wall clock time at which the latest
     * information affecting this event was received by this node. The information received is:
     * <ul>
     *     <li>the parent, if any</li>
     *     <li>the transactions, if any</li>
     *     <li>the birth round</li>
     * </ul>
     * <p>
     * If there are no parents or transactions, and the birth round is the first one ever, then the creation time is
     * simply the current wall clock time.
     * <p>
     * Regardless of whatever the host computer's clock says, the event creation time must always advance from self
     * parent to child.
     *
     * @param selfParent   the self parent
     * @param allParents   list of all the parents, including self parent in the first position
     * @param transactions the transactions to be included in the new event
     * @return the creation time for the new event
     */
    @NonNull
    private Instant calculateNewEventCreationTime(
            @Nullable final PlatformEvent selfParent,
            @NonNull final List<PlatformEvent> allParents,
            @NonNull final List<TimestampedTransaction> transactions) {
        final Instant maxReceivedTime = Stream.of(
                        allParents.stream().map(p -> p == selfParent ? p.getTimeCreated() : p.getTimeReceived()),
                        transactions.stream().map(TimestampedTransaction::receivedTime),
                        Stream.of(lastReceivedEventWindow))
                // flatten the stream of streams
                .flatMap(Function.identity())
                .max(Instant::compareTo)
                // if it's a genesis event, just use the current time
                .orElse(time.now());

        // This is a fallback in case the system clock malfunctions for some reason.
        // We must ensure the new event is after its self parent, otherwise it will be rejected by the network.
        if (selfParent != null && !maxReceivedTime.isAfter(selfParent.getTimeCreated())) {
            return selfParent.getTimeCreated().plus(Duration.ofNanos(1));
        }

        return maxReceivedTime;
    }
}
