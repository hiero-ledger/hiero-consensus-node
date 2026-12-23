// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder.NOT_AVAILABLE_YET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.VirtualMapLearner;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.reconnect.NodeRange;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class LearnerTreeExchangerTest {

    private static final long FIRST_LEAF_PATH = 7;
    private static final long LAST_LEAF_PATH = 14;

    // The callback the exchanger passes to the learner, to be called when dirty leaves are stored to disk
    private final AtomicReference<LongConsumer> onLeavesStored = new AtomicReference<>();

    private VirtualMapLearner learner;
    private NodeTraversalOrder traversalOrder;

    @BeforeEach
    void setUp() {
        learner = mock(VirtualMapLearner.class);
        when(learner.getOriginalMetadata()).thenReturn(new VirtualMap.Metadata());
        doAnswer(invocation -> {
                    onLeavesStored.set(invocation.getArgument(2));
                    return null;
                })
                .when(learner)
                .init(anyLong(), anyLong(), any());

        // No internal nodes to request, leaves are requested one by one in path order
        traversalOrder = mock(NodeTraversalOrder.class);
        when(traversalOrder.getNextInternalRangeToSend()).thenReturn(null);
        final AtomicLong nextLeafPath = new AtomicLong(FIRST_LEAF_PATH);
        when(traversalOrder.getNextLeafRangeToSend()).thenAnswer(_ -> {
            final long path = nextLeafPath.getAndIncrement();
            return (path <= LAST_LEAF_PATH) ? new NodeRange(path) : null;
        });
    }

    private LearnerTreeExchanger createExchanger(final int leafBacklogThrottleThreshold) {
        return createExchanger(leafBacklogThrottleThreshold, 1);
    }

    private LearnerTreeExchanger createExchanger(final int leafBacklogThrottleThreshold, final int leafRangeBatchSize) {
        final LearnerTreeExchanger exchanger = new LearnerTreeExchanger(
                learner,
                traversalOrder,
                mock(LearnerSyncMetrics.class),
                leafBacklogThrottleThreshold,
                leafRangeBatchSize);
        exchanger.init(PullVirtualTreeResponse.single(0, false, FIRST_LEAF_PATH, LAST_LEAF_PATH, null));
        return exchanger;
    }

    // Takes the next ranges to send: none if no range is available yet, or null if nothing is left to send
    private static List<NodeRange> take(final LearnerTreeExchanger exchanger) {
        final List<NodeRange> ranges = new ArrayList<>();
        return exchanger.takeRangesToSend(ranges) ? ranges : null;
    }

    // Polls the exchanger till it returns ranges, since the applier frees up the backlog on its own thread
    private static List<NodeRange> awaitNextRanges(final LearnerTreeExchanger exchanger) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final List<NodeRange> ranges = take(exchanger);
            if (!ranges.isEmpty()) {
                return ranges;
            }
            Thread.onSpinWait();
        }
        return fail("No range to send after the in-flight leaves were applied");
    }

    @Test
    @DisplayName("A throttle threshold that isn't positive is rejected")
    void nonPositiveThresholdRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(learner, traversalOrder, mock(LearnerSyncMetrics.class), 0, 1));
    }

    @Test
    @DisplayName("Leaves stop being requested while the requested ones aren't applied, and resume once they are")
    void leavesNotAppliedCountTowardsBacklog() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(List.of(new NodeRange(7)), take(exchanger));
        assertEquals(List.of(new NodeRange(8)), take(exchanger));
        assertEquals(List.of(), take(exchanger));
        // The traversal order isn't asked for a leaf while the backlog is at the threshold, so no leaf is skipped
        verify(traversalOrder, times(2)).getNextLeafRangeToSend();

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, true, -1, -1, null));
            assertEquals(List.of(new NodeRange(9)), awaitNextRanges(exchanger));
            assertEquals(List.of(), take(exchanger));
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("Dirty leaves count towards the backlog after they are applied, till they are stored")
    void dirtyLeavesCountTowardsBacklogTillStored() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(List.of(new NodeRange(7)), take(exchanger));
        assertEquals(List.of(new NodeRange(8)), take(exchanger));

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            final VirtualLeafBytes<?> leaf = new VirtualLeafBytes<>(7, Bytes.wrap(new byte[] {7}), Bytes.EMPTY);
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, false, -1, -1, leaf));
            verify(learner, timeout(10_000)).dirtyLeafReceived(leaf);
            // Applied, but not stored yet
            assertEquals(List.of(), take(exchanger));

            onLeavesStored.get().accept(1);
            assertEquals(List.of(new NodeRange(9)), take(exchanger));
            assertEquals(List.of(), take(exchanger));
            verify(traversalOrder, times(3)).getNextLeafRangeToSend();
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("All leaves of a range are applied from one response, and count towards the backlog")
    void leafRangeAppliedFromOneResponse() throws InterruptedException {
        // Leaves 7 to 10, then leaves 11 to 14
        final NodeRange first = new NodeRange(7, 4);
        final NodeRange second = new NodeRange(11, 4);
        when(traversalOrder.getNextLeafRangeToSend()).thenReturn(first, second, null);
        // A range may take the backlog over the threshold
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(List.of(first), take(exchanger));
        assertEquals(List.of(), take(exchanger));

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            // Leaves 7 and 9 are clean, 8 and 10 are dirty
            final VirtualLeafBytes<?> leaf8 = new VirtualLeafBytes<>(8, Bytes.wrap(new byte[] {8}), Bytes.EMPTY);
            final VirtualLeafBytes<?> leaf10 = new VirtualLeafBytes<>(10, Bytes.wrap(new byte[] {10}), null);
            exchanger.responseReceived(new PullVirtualTreeResponse(first, 0b1010, 0, 0, List.of(leaf8, leaf10)));
            verify(learner).storeDirtyLeaf(leaf8);
            verify(learner).storeDirtyLeaf(leaf10);
            final InOrder applied = inOrder(learner);
            applied.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf8);
            applied.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf10);
            // The clean leaves left the backlog, the dirty ones are applied but not stored yet
            assertEquals(List.of(), take(exchanger));

            onLeavesStored.get().accept(2);
            assertEquals(List.of(second), take(exchanger));
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("A leaf range batch size that isn't positive is rejected")
    void nonPositiveBatchSizeRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(learner, traversalOrder, mock(LearnerSyncMetrics.class), 100, 0));
    }

    @Test
    @DisplayName("Up to the batch size of leaf ranges are taken at once, till the last one")
    void leafRangesTakenInBatches() {
        final LearnerTreeExchanger exchanger = createExchanger(100, 3);
        assertEquals(List.of(new NodeRange(7), new NodeRange(8), new NodeRange(9)), take(exchanger));
        assertEquals(List.of(new NodeRange(10), new NodeRange(11), new NodeRange(12)), take(exchanger));
        // The last batch is shorter, and nothing is left after it
        assertEquals(List.of(new NodeRange(13), new NodeRange(14)), take(exchanger));
        assertNull(take(exchanger));
        verify(traversalOrder, times(9)).getNextLeafRangeToSend();
    }

    @Test
    @DisplayName("A leaf range batch stops at the backlog threshold")
    void leafRangeBatchStopsAtThreshold() {
        final LearnerTreeExchanger exchanger = createExchanger(3, 16);
        assertEquals(List.of(new NodeRange(7), new NodeRange(8), new NodeRange(9)), take(exchanger));
        assertEquals(List.of(), take(exchanger));
        // The traversal order isn't asked for a leaf while the backlog is at the threshold, so no leaf is skipped
        verify(traversalOrder, times(3)).getNextLeafRangeToSend();
    }

    @Test
    @DisplayName("A leaf range batch stops when the next leaves aren't known yet")
    void leafRangeBatchStopsWhenNotAvailable() {
        when(traversalOrder.getNextLeafRangeToSend())
                .thenReturn(new NodeRange(7), NOT_AVAILABLE_YET, new NodeRange(8), new NodeRange(9), null);
        final LearnerTreeExchanger exchanger = createExchanger(100, 16);
        assertEquals(List.of(new NodeRange(7)), take(exchanger));
        assertEquals(List.of(new NodeRange(8), new NodeRange(9)), take(exchanger));
        assertNull(take(exchanger));
    }

    @Test
    @DisplayName("Internal ranges are taken one at a time, before leaf ranges")
    void internalRangesTakenBeforeLeaves() {
        when(traversalOrder.getNextInternalRangeToSend()).thenReturn(new NodeRange(1, 2), new NodeRange(3, 4), null);
        final LearnerTreeExchanger exchanger = createExchanger(100, 2);
        assertEquals(List.of(new NodeRange(1, 2)), take(exchanger));
        assertEquals(List.of(new NodeRange(3, 4)), take(exchanger));
        assertEquals(List.of(new NodeRange(7), new NodeRange(8)), take(exchanger));
        verify(traversalOrder, times(2)).getNextLeafRangeToSend();
    }
}
