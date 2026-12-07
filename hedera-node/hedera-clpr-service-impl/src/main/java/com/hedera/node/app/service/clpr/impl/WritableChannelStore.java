// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelSequence;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.primitives.ProtoLong;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.entityid.WritableEntityCounters;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.WritableKVState;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Provides write methods for modifying CLPR channels in state. Keeps the channel index (see
 * {@link #syncableChannelIds()}) in step with the channels: a channel that is neither {@code PENDING} nor
 * {@code CLOSED} is issued the next index number; the indexed channels map that number to its id, and the channel
 * index numbers map its id back to the number. Both entries are removed when the channel becomes either or is
 * removed. A write that does not change whether a channel is syncable keeps its index number and leaves the index untouched.
 */
public class WritableChannelStore extends ReadableChannelStoreImpl {

    /** The entity counters, which hold the number of channels. */
    private final WritableEntityCounters entityCounters;

    /**
     * Create a new {@link WritableChannelStore} instance.
     *
     * @param states the state to use
     * @param entityCounters the entity counters
     */
    public WritableChannelStore(
            @NonNull final WritableStates states, @NonNull final WritableEntityCounters entityCounters) {
        super(states, entityCounters);
        this.entityCounters = entityCounters;
    }

    @Override
    protected WritableKVState<ProtoBytes, ClprChannel> channelState() {
        return super.channelState();
    }

    @Override
    protected WritableSingletonState<ClprChannelSequence> channelSequenceState() {
        return super.channelSequenceState();
    }

    @Override
    protected WritableKVState<ProtoLong, ProtoBytes> indexedChannelsState() {
        return super.indexedChannelsState();
    }

    @Override
    protected WritableKVState<ProtoBytes, ProtoLong> channelIndexNumsState() {
        return super.channelIndexNumsState();
    }

    /**
     * Persists a {@link ClprChannel} into state. If a channel with the same
     * channel_id already exists, it will be overwritten.
     *
     * @param channel the channel to persist
     */
    public void put(@NonNull final ClprChannel channel) {
        requireNonNull(channel);
        requireNonNull(channel.channelId());
        final var key = new ProtoBytes(channel.channelId());
        final var indexNum = channelIndexNumsState().get(key);
        if (isSyncable(channel.status())) {
            // Also indexes a syncable channel that predates the index, on its first write
            if (indexNum == null) {
                addIndexEntries(key);
            }
        } else if (indexNum != null) {
            removeIndexEntries(key, indexNum);
        }
        channelState().put(key, channel);
    }

    /**
     * Persists a new {@link ClprChannel} into state and increments the entity count for
     * {@link EntityType#CLPR_CHANNEL}.
     *
     * @param channel the new channel to persist
     */
    public void putAndIncrementCount(@NonNull final ClprChannel channel) {
        put(channel);
        entityCounters.incrementEntityTypeCount(EntityType.CLPR_CHANNEL);
    }

    /**
     * Removes a channel from state, decrementing the channel count if it exists.
     *
     * @param channelId the channel identifier to remove
     */
    public void remove(@NonNull final Bytes channelId) {
        requireNonNull(channelId);
        final var key = new ProtoBytes(channelId);
        final var indexNum = channelIndexNumsState().get(key);
        if (indexNum != null) {
            removeIndexEntries(key, indexNum);
        }
        if (channelState().get(key) != null) {
            entityCounters.decrementEntityTypeCounter(EntityType.CLPR_CHANNEL);
            channelState().remove(key);
        }
    }

    /**
     * Issues the next index number to the given channel id, and maps each to the other.
     *
     * @param channelId the channel id
     */
    private void addIndexEntries(@NonNull final ProtoBytes channelId) {
        final var indexNum = new ProtoLong(lastIndexNum() + 1);
        channelSequenceState()
                .put(ClprChannelSequence.newBuilder()
                        .lastIndexNum(indexNum.value())
                        .build());
        indexedChannelsState().put(indexNum, channelId);
        channelIndexNumsState().put(channelId, indexNum);
    }

    /**
     * Removes the index entries of the given channel id and its index number.
     *
     * @param channelId the channel id
     * @param indexNum the channel's index number
     */
    private void removeIndexEntries(@NonNull final ProtoBytes channelId, @NonNull final ProtoLong indexNum) {
        indexedChannelsState().remove(indexNum);
        channelIndexNumsState().remove(channelId);
    }

    private static boolean isSyncable(@NonNull final ClprChannelStatus status) {
        return status != ClprChannelStatus.PENDING && status != ClprChannelStatus.CLOSED;
    }
}
