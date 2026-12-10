// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle.vm;

import com.hedera.pbj.runtime.Codec;
import com.swirlds.state.binary.QueueState;
import com.swirlds.state.spi.ReadableQueueState;
import com.swirlds.state.spi.ReadableQueueStateBase;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Iterator;

/**
 * An implementation of {@link ReadableQueueState} backed by a {@link VirtualMap}, resulting in a state
 * that is stored on disk.
 *
 * @param <V> The type of elements in the queue.
 */
public class VirtualMapReadableQueueState<V> extends ReadableQueueStateBase<V> {

    @NonNull
    private final VirtualMapQueueHelper<V> virtualMapQueueHelper;

    /**
     * Create a new instance
     *
     * @param stateId     the state ID
     * @param label       the service label
     * @param virtualMap  the backing merkle data structure to use
     */
    public VirtualMapReadableQueueState(
            final int stateId,
            @NonNull final String label,
            @NonNull final Codec<V> valueCodec,
            @NonNull final VirtualMap virtualMap) {
        super(stateId, label);
        this.virtualMapQueueHelper = new VirtualMapQueueHelper<>(stateId, valueCodec, virtualMap);
    }

    @Nullable
    @Override
    protected V peekOnDataSource() {
        final QueueState state = virtualMapQueueHelper.getState();
        if ((state == null) || VirtualMapQueueHelper.isEmpty(state)) {
            // The state is not initialized or empty
            return null;
        }
        return virtualMapQueueHelper.getFromStore(state.head());
    }

    /** Iterate over all elements */
    @NonNull
    @Override
    protected Iterator<V> iterateOnDataSource() {
        final QueueState state = virtualMapQueueHelper.getState();
        if (state == null) {
            // The state is unknown or not initialized (no elements ever added to the queue), but
            // it isn't clear how to distinguish between these two cases? Safer to return an
            // empty iterator
            return virtualMapQueueHelper.iterateOnDataSource(0, 0);
        } else {
            // The iterator may be empty, if head == tail
            return virtualMapQueueHelper.iterateOnDataSource(state.head(), state.tail());
        }
    }
}
