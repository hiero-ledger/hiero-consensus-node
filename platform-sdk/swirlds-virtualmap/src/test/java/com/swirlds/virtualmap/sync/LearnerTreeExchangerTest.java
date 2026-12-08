// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.virtualmap.internal.reconnect.NodeGroup.NOT_AVAILABLE_YET;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.swirlds.virtualmap.internal.reconnect.NodeGroup;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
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
        when(traversalOrder.getNextInternalGroupToSend()).thenReturn(null);
        final AtomicLong nextLeafPath = new AtomicLong(FIRST_LEAF_PATH);
        when(traversalOrder.getNextLeafGroupToSend()).thenAnswer(_ -> {
            final long path = nextLeafPath.getAndIncrement();
            return (path <= LAST_LEAF_PATH) ? NodeGroup.single(path) : null;
        });
    }

    private LearnerTreeExchanger createExchanger(final int leafBacklogThrottleThreshold) {
        final LearnerTreeExchanger exchanger = new LearnerTreeExchanger(
                learner, traversalOrder, mock(LearnerSyncMetrics.class), leafBacklogThrottleThreshold);
        exchanger.init(PullVirtualTreeResponse.single(0, false, FIRST_LEAF_PATH, LAST_LEAF_PATH, null));
        return exchanger;
    }

    // Polls the exchanger till it returns a group, since the applier frees up the backlog on its own thread
    private static NodeGroup awaitNextGroup(final LearnerTreeExchanger exchanger) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final NodeGroup group = exchanger.getNextGroupToSend();
            if (group != NOT_AVAILABLE_YET) {
                return group;
            }
            Thread.onSpinWait();
        }
        return fail("No group to send after the in-flight leaves were applied");
    }

    @Test
    @DisplayName("A throttle threshold that isn't positive is rejected")
    void nonPositiveThresholdRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(learner, traversalOrder, mock(LearnerSyncMetrics.class), 0));
    }

    @Test
    @DisplayName("Leaves stop being requested while the requested ones aren't applied, and resume once they are")
    void leavesNotAppliedCountTowardsBacklog() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(NodeGroup.single(7), exchanger.getNextGroupToSend());
        assertEquals(NodeGroup.single(8), exchanger.getNextGroupToSend());
        assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());
        // The traversal order isn't asked for a leaf while the backlog is at the threshold, so no leaf is skipped
        verify(traversalOrder, times(2)).getNextLeafGroupToSend();

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, true, -1, -1, null));
            assertEquals(NodeGroup.single(9), awaitNextGroup(exchanger));
            assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("Dirty leaves count towards the backlog after they are applied, till they are stored")
    void dirtyLeavesCountTowardsBacklogTillStored() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(NodeGroup.single(7), exchanger.getNextGroupToSend());
        assertEquals(NodeGroup.single(8), exchanger.getNextGroupToSend());

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            final VirtualLeafBytes<?> leaf = new VirtualLeafBytes<>(7, Bytes.wrap(new byte[] {7}), Bytes.EMPTY);
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, false, -1, -1, leaf));
            verify(learner, timeout(10_000)).dirtyLeafReceived(leaf);
            // Applied, but not stored yet
            assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());

            onLeavesStored.get().accept(1);
            assertEquals(NodeGroup.single(9), exchanger.getNextGroupToSend());
            assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());
            verify(traversalOrder, times(3)).getNextLeafGroupToSend();
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("All leaves of a group are applied from one response, and count towards the backlog")
    void leafGroupAppliedFromOneResponse() throws InterruptedException {
        // Leaves 7 to 10, the grand children of path 1 two ranks below, then leaves 11 to 14
        final NodeGroup first = new NodeGroup(1, 2, 0b1111);
        final NodeGroup second = new NodeGroup(2, 2, 0b1111);
        when(traversalOrder.getNextLeafGroupToSend()).thenReturn(first, second, null);
        // A group may take the backlog over the threshold
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertEquals(first, exchanger.getNextGroupToSend());
        assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            // Leaves 7 and 9 are clean, 8 and 10 are dirty
            final VirtualLeafBytes<?> leaf8 = new VirtualLeafBytes<>(8, Bytes.wrap(new byte[] {8}), Bytes.EMPTY);
            final VirtualLeafBytes<?> leaf10 = new VirtualLeafBytes<>(10, Bytes.wrap(new byte[] {10}), null);
            exchanger.responseReceived(new PullVirtualTreeResponse(first, 0b0101, 0, 0, List.of(leaf8, leaf10)));
            verify(learner).storeDirtyLeaf(leaf8);
            verify(learner).storeDirtyLeaf(leaf10);
            final InOrder applied = inOrder(learner);
            applied.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf8);
            applied.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf10);
            // The clean leaves left the backlog, the dirty ones are applied but not stored yet
            assertEquals(NOT_AVAILABLE_YET, exchanger.getNextGroupToSend());

            onLeavesStored.get().accept(2);
            assertEquals(second, exchanger.getNextGroupToSend());
        } finally {
            applier.interrupt();
            applier.join();
        }
    }
}
