// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.orphan;

import static com.swirlds.metrics.api.Metrics.PLATFORM_CATEGORY;
import static org.hiero.consensus.model.event.NonDeterministicGeneration.assignNGen;

import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.hiero.base.sequence.map.SequenceMap;
import org.hiero.base.sequence.map.StandardSequenceMap;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.metrics.FunctionGauge;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceIds;
import org.hiero.consensus.tracing.Tracer;

/**
 * Takes as input an unordered stream of {@link PlatformEvent}s and emits a stream of {@link PlatformEvent}s in
 * topological order.
 */
public class DefaultOrphanBuffer implements OrphanBuffer {
    /**
     * Initial capacity of {@link #eventsWithParents} and {@link #missingParentMap}.
     */
    private static final int INITIAL_CAPACITY = 1024;

    /**
     * Avoid the creation of lambdas for Map.computeIfAbsent() by reusing this lambda.
     */
    private static final Function<EventDescriptorWrapper, List<OrphanedEvent>> EMPTY_LIST =
            ignored -> new ArrayList<>();

    /**
     * The current event window.
     */
    private EventWindow eventWindow;

    /**
     * The number of orphans currently in the buffer.
     */
    private int currentOrphanCount;

    /**
     * Keeps track of the number of events in the intake pipeline from each peer
     */
    private final IntakeEventCounter intakeEventCounter;

    /**
     * A map of descriptors to events for all non-ancient events that have found their parents (or whose parents have
     * become ancient).
     */
    private final SequenceMap<EventDescriptorWrapper, PlatformEvent> eventsWithParents;

    /**
     * A map where the key is the descriptor of a missing parent, and the value is a list of orphans that are missing
     * that parent.
     */
    private final SequenceMap<EventDescriptorWrapper, List<OrphanedEvent>> missingParentMap;

    /**
     * First sequence number assigned to an event. Has to be greater than {@link PlatformEvent#UNASSIGNED_SEQUENCE_NUMBER}
     */
    private final long FIRST_ASSIGNED_SEQUENCE_NUMBER = 1;

    /**
     * Tracks a monotonically increasing sequence number for events in the buffer.
     * <p>
     * This variable is used to assign a unique, sequential identifier to each event as it is released from the orphan
     * buffer. The sequence number ensures that events can be ordered topologically, even if they arrive out of order.
     */
    private final AtomicLong eventSequenceNumber = new AtomicLong(FIRST_ASSIGNED_SEQUENCE_NUMBER);

    /**
     * Constructor
     *
     * @param metrics            the metrics instance to use
     * @param intakeEventCounter keeps track of the number of events in the intake pipeline from each peer
     */
    public DefaultOrphanBuffer(@NonNull final Metrics metrics, @NonNull final IntakeEventCounter intakeEventCounter) {

        this.intakeEventCounter = Objects.requireNonNull(intakeEventCounter);
        this.currentOrphanCount = 0;

        metrics.getOrCreate(new FunctionGauge.Config<>(
                        PLATFORM_CATEGORY, "orphanBufferSize", Integer.class, this::getCurrentOrphanCount)
                .withDescription("number of orphaned events currently in the orphan buffer")
                .withUnit("events"));
        this.eventWindow = EventWindow.getGenesisEventWindow();
        missingParentMap = new StandardSequenceMap<>(0, INITIAL_CAPACITY, true, EventDescriptorWrapper::birthRound);
        eventsWithParents = new StandardSequenceMap<>(0, INITIAL_CAPACITY, true, EventDescriptorWrapper::birthRound);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public List<PlatformEvent> handleEvent(@NonNull final PlatformEvent event) {
        if (eventWindow.isAncient(event)) {
            // Ancient events can be safely ignored.
            intakeEventCounter.eventExitedIntakePipeline(event.getSenderId());
            return List.of();
        }

        if (Tracer.ENABLED) {
            Tracer.event(
                    TraceIds.eventTraceId(
                            event.getCreatorId().id(),
                            event.getBirthRound(),
                            event.getTimeCreated().getEpochSecond(),
                            event.getTimeCreated().getNano()),
                    0L,
                    Point.EVENT_ORPHAN_START);
        }

        currentOrphanCount++;

        final List<EventDescriptorWrapper> missingParents = getMissingParents(event);
        if (missingParents.isEmpty()) {
            return eventIsNotAnOrphan(event);
        } else {
            final OrphanedEvent orphanedEvent = new OrphanedEvent(event, missingParents);
            for (final EventDescriptorWrapper missingParent : missingParents) {
                this.missingParentMap.computeIfAbsent(missingParent, EMPTY_LIST).add(orphanedEvent);
            }

            return List.of();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public List<PlatformEvent> setEventWindow(@NonNull final EventWindow eventWindow) {
        this.eventWindow = Objects.requireNonNull(eventWindow);

        eventsWithParents.shiftWindow(eventWindow.ancientThreshold());

        // As the map is cleared out, we need to gather the ancient parents and their orphans. We can't
        // modify the data structure as the window is being shifted, so we collect that data and act on
        // it once the window has finished shifting.
        final List<ParentAndOrphans> ancientParents = new ArrayList<>();
        missingParentMap.shiftWindow(
                eventWindow.ancientThreshold(),
                (parent, orphans) -> ancientParents.add(new ParentAndOrphans(parent, orphans)));

        final List<PlatformEvent> unorphanedEvents = new ArrayList<>();
        ancientParents.forEach(
                parentAndOrphans -> unorphanedEvents.addAll(missingParentBecameAncient(parentAndOrphans)));

        return unorphanedEvents;
    }

    /**
     * Called when a parent becomes ancient.
     * <p>
     * Accounts for events potentially becoming un-orphaned as a result of the parent becoming ancient.
     *
     * @param parentAndOrphans the parent that became ancient, along with its orphans
     * @return the list of events that are no longer orphans as a result of this parent becoming ancient
     */
    @NonNull
    private List<PlatformEvent> missingParentBecameAncient(@NonNull final ParentAndOrphans parentAndOrphans) {
        final List<PlatformEvent> unorphanedEvents = new ArrayList<>();

        final EventDescriptorWrapper parentDescriptor = parentAndOrphans.parent();

        for (final OrphanedEvent orphan : parentAndOrphans.orphans()) {
            orphan.missingParents().remove(parentDescriptor);

            if (orphan.missingParents().isEmpty()) {
                unorphanedEvents.addAll(eventIsNotAnOrphan(orphan.orphan()));
            }
        }

        return unorphanedEvents;
    }

    /**
     * Get the parents of an event that are currently missing.
     *
     * @param event the event whose missing parents to find
     * @return the list of missing parents, empty if no parents are missing
     */
    @NonNull
    private List<EventDescriptorWrapper> getMissingParents(@NonNull final PlatformEvent event) {
        final List<EventDescriptorWrapper> missingParents = new ArrayList<>();

        for (final EventDescriptorWrapper parent : event.getAllParents()) {
            if (!eventsWithParents.containsKey(parent) && !eventWindow.isAncient(parent)) {
                missingParents.add(parent);
            }
        }

        return missingParents;
    }

    /**
     * Signal that an event is not an orphan.
     * <p>
     * Accounts for events potentially becoming un-orphaned as a result of this event not being an orphan.
     *
     * @param event the event that is not an orphan
     * @return the list of events that are no longer orphans as a result of this event not being an orphan
     */
    @NonNull
    private List<PlatformEvent> eventIsNotAnOrphan(@NonNull final PlatformEvent event) {
        final List<PlatformEvent> unorphanedEvents = new ArrayList<>();

        final Deque<PlatformEvent> nonOrphanStack = new LinkedList<>();
        nonOrphanStack.push(event);

        // When a missing parent is found, there may be many descendants of that parent who end up
        // being un-orphaned. This loop frees all such orphans non-recursively (recursion yields pretty
        // code but can thrash the stack).
        while (!nonOrphanStack.isEmpty()) {
            currentOrphanCount--;

            final PlatformEvent nonOrphan = nonOrphanStack.pop();
            final EventDescriptorWrapper nonOrphanDescriptor = nonOrphan.getDescriptor();

            if (eventWindow.isAncient(nonOrphan)) {
                // Although it doesn't cause harm to pass along ancient events, it is unnecessary to do so.
                intakeEventCounter.eventExitedIntakePipeline(event.getSenderId());
                continue;
            }

            unorphanedEvents.add(nonOrphan);
            eventsWithParents.put(nonOrphanDescriptor, nonOrphan);
            assignNGen(nonOrphan, eventsWithParents);
            if (Tracer.ENABLED) {
                Tracer.event(
                        TraceIds.eventTraceId(
                                nonOrphan.getCreatorId().id(),
                                nonOrphan.getBirthRound(),
                                nonOrphan.getTimeCreated().getEpochSecond(),
                                nonOrphan.getTimeCreated().getNano()),
                        0L,
                        Point.EVENT_ORPHAN_RELEASED);
            }
            nonOrphan.setSequenceNumber(eventSequenceNumber.getAndIncrement());

            // since this event is no longer an orphan, we need to recheck all of its children to see if any might
            // not be orphans anymore
            final List<OrphanedEvent> children = missingParentMap.remove(nonOrphanDescriptor);
            if (children == null) {
                continue;
            }

            for (final OrphanedEvent child : children) {
                child.missingParents().remove(nonOrphanDescriptor);
                if (child.missingParents().isEmpty()) {
                    nonOrphanStack.push(child.orphan());
                }
            }
        }

        return unorphanedEvents;
    }

    /**
     * Gets the number of orphans currently in the buffer. Exposed for testing.
     *
     * @return the number of orphans currently in the buffer
     */
    @NonNull
    Integer getCurrentOrphanCount() {
        return currentOrphanCount;
    }

    /**
     * Clears the orphan buffer.
     */
    public void clear() {
        eventsWithParents.clear();

        // clearing this map here is safe, under the assumption that the intake event counter will be reset
        // before gossip starts back up
        missingParentMap.clear();
        currentOrphanCount = 0;
    }
}
