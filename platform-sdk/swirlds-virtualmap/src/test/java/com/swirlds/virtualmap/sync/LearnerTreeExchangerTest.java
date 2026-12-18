// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.virtualmap.MerklePathUtils.INVALID_PATH;
import static com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder.PATH_NOT_AVAILABLE_YET;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeRequest;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;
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

        // No internal nodes to request, leaves are requested in path order
        traversalOrder = mock(NodeTraversalOrder.class);
        when(traversalOrder.getNextInternalPathToSend()).thenReturn(INVALID_PATH);
        when(traversalOrder.getNextInternalPathsToSend(any(), anyInt(), anyInt()))
                .thenCallRealMethod();
        final AtomicLong nextLeafPath = new AtomicLong(FIRST_LEAF_PATH);
        when(traversalOrder.getNextLeafPathToSend()).thenAnswer(_ -> {
            final long path = nextLeafPath.getAndIncrement();
            return (path <= LAST_LEAF_PATH) ? path : INVALID_PATH;
        });
    }

    private LearnerTreeExchanger createExchanger(final int leafBacklogThrottleThreshold) {
        return createExchanger(leafBacklogThrottleThreshold, 1);
    }

    private LearnerTreeExchanger createExchanger(final int leafBacklogThrottleThreshold, final int maxPathsPerRequest) {
        final LearnerTreeExchanger exchanger = new LearnerTreeExchanger(
                learner,
                traversalOrder,
                mock(LearnerSyncMetrics.class),
                leafBacklogThrottleThreshold,
                maxPathsPerRequest);
        exchanger.init(PullVirtualTreeResponse.single(0, false, FIRST_LEAF_PATH, LAST_LEAF_PATH, null));
        return exchanger;
    }

    private static VirtualLeafBytes<?> leaf(final long path) {
        return new VirtualLeafBytes<>(path, Bytes.wrap(new byte[] {(byte) path}), Bytes.EMPTY);
    }

    // Polls the exchanger till it returns paths, since the applier frees up the backlog on its own thread
    private static long[] awaitNextPaths(final LearnerTreeExchanger exchanger) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final long[] paths = exchanger.getNextPathsToSend();
            if ((paths == null) || (paths.length > 0)) {
                return paths;
            }
            Thread.onSpinWait();
        }
        return fail("No path to send after the in-flight leaves were applied");
    }

    @Test
    @DisplayName("Node hashes come from the learner's original state, with null hashes beyond its last leaf")
    void nodeHashes() {
        final Hash hash3 = new Hash(new byte[DigestType.SHA_384.digestLength()], DigestType.SHA_384);
        final byte[] bytes7 = new byte[DigestType.SHA_384.digestLength()];
        bytes7[0] = 7;
        final Hash hash7 = new Hash(bytes7, DigestType.SHA_384);
        when(learner.getOriginalMetadata()).thenReturn(new VirtualMap.Metadata(5, 10));
        // The learner has no hash beyond its last leaf path 10
        when(learner.findHashes(any(long[].class))).thenReturn(new Hash[] {hash7, null, hash3});
        final LearnerTreeExchanger exchanger = createExchanger(10);

        assertEquals(List.of(hash7, Cryptography.NULL_HASH, hash3), exchanger.getNodeHashes(new long[] {7, 11, 3}));
        verify(learner).findHashes(new long[] {7, 11, 3});

        // A missing hash within the original tree is an error
        when(learner.findHashes(any(long[].class))).thenReturn(new Hash[] {hash7, null});
        assertThrows(MerkleSynchronizationException.class, () -> exchanger.getNodeHashes(new long[] {7, 8}));
    }

    @Test
    @DisplayName("A throttle threshold that isn't positive is rejected")
    void nonPositiveThresholdRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(learner, traversalOrder, mock(LearnerSyncMetrics.class), 0, 1));
    }

    @Test
    @DisplayName("A number of paths per request out of range is rejected")
    void wrongMaxPathsPerRequestRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(learner, traversalOrder, mock(LearnerSyncMetrics.class), 1, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new LearnerTreeExchanger(
                        learner,
                        traversalOrder,
                        mock(LearnerSyncMetrics.class),
                        1,
                        PullVirtualTreeRequest.MAX_PATHS + 1));
    }

    @Test
    @DisplayName("Leaves stop being requested while the requested ones aren't applied, and resume once they are")
    void leavesNotAppliedCountTowardsBacklog() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertArrayEquals(new long[] {7}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[] {8}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[0], exchanger.getNextPathsToSend());
        // The traversal order isn't asked for a leaf while the backlog is at the threshold, so no leaf is skipped
        verify(traversalOrder, times(2)).getNextLeafPathToSend();

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, true, -1, -1, null));
            assertArrayEquals(new long[] {9}, awaitNextPaths(exchanger));
            assertArrayEquals(new long[0], exchanger.getNextPathsToSend());
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("Dirty leaves count towards the backlog after they are applied, till they are stored")
    void dirtyLeavesCountTowardsBacklogTillStored() throws InterruptedException {
        final LearnerTreeExchanger exchanger = createExchanger(2);
        assertArrayEquals(new long[] {7}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[] {8}, exchanger.getNextPathsToSend());

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            final VirtualLeafBytes<?> leaf = leaf(7);
            exchanger.responseReceived(PullVirtualTreeResponse.single(7, false, -1, -1, leaf));
            verify(learner, timeout(10_000)).dirtyLeafReceived(leaf);
            // Applied, but not stored yet
            assertArrayEquals(new long[0], exchanger.getNextPathsToSend());

            onLeavesStored.get().accept(1);
            assertArrayEquals(new long[] {9}, exchanger.getNextPathsToSend());
            assertArrayEquals(new long[0], exchanger.getNextPathsToSend());
            verify(traversalOrder, times(3)).getNextLeafPathToSend();
        } finally {
            applier.interrupt();
            applier.join();
        }
    }

    @Test
    @DisplayName("Internal nodes are requested together, up to the limit, till none is available")
    void internalNodesBatched() {
        final AtomicLong nextInternalPath = new AtomicLong(1);
        when(traversalOrder.getNextInternalPathToSend()).thenAnswer(_ -> {
            final long path = nextInternalPath.getAndIncrement();
            // Path 4 isn't available at first, internal nodes run out after 6
            if (path == 4) {
                return PATH_NOT_AVAILABLE_YET;
            }
            return (path < FIRST_LEAF_PATH) ? path : INVALID_PATH;
        });
        final LearnerTreeExchanger exchanger = createExchanger(100, 2);
        assertArrayEquals(new long[] {1, 2}, exchanger.getNextPathsToSend());
        // Path 4 isn't available yet, so 3 is sent alone
        assertArrayEquals(new long[] {3}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[] {5, 6}, exchanger.getNextPathsToSend());
        // Internal nodes and leaves aren't requested together
        assertArrayEquals(new long[] {7, 8}, exchanger.getNextPathsToSend());
    }

    @Test
    @DisplayName("Leaves are requested together, each counts towards the backlog, and the last request is short")
    void leavesBatched() throws InterruptedException {
        // Requests of 3 leaves: the first two fit below the threshold of 4
        final LearnerTreeExchanger exchanger = createExchanger(4, 3);
        assertArrayEquals(new long[] {7, 8, 9}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[] {10, 11, 12}, exchanger.getNextPathsToSend());
        assertArrayEquals(new long[0], exchanger.getNextPathsToSend());

        final Thread applier = new Thread(() -> exchanger.applierLoop(new CountDownLatch(0)));
        applier.start();
        try {
            // Received out of order, and applied in order. 8 and 11 are dirty
            final VirtualLeafBytes<?> leaf8 = leaf(8);
            final VirtualLeafBytes<?> leaf11 = leaf(11);
            exchanger.responseReceived(
                    new PullVirtualTreeResponse(new long[] {10, 11, 12}, 0b010, 0, 0, List.of(leaf11)));
            exchanger.responseReceived(new PullVirtualTreeResponse(new long[] {7, 8, 9}, 0b010, 0, 0, List.of(leaf8)));
            final InOrder inOrder = inOrder(learner);
            inOrder.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf8);
            inOrder.verify(learner, timeout(10_000)).dirtyLeafReceived(leaf11);
            verify(learner).storeDirtyLeaf(leaf8);
            verify(learner).storeDirtyLeaf(leaf11);
            // Two dirty leaves are applied, but not stored yet
            assertArrayEquals(new long[] {13, 14}, awaitNextPaths(exchanger));
            assertNull(exchanger.getNextPathsToSend());
        } finally {
            applier.interrupt();
            applier.join();
        }
    }
}
