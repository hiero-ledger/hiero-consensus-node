// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_INDEX_NUMS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_SEQUENCE_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.INDEXED_CHANNELS_STATE_ID;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelSequence;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.primitives.ProtoLong;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.entityid.ReadableEntityCounters;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.ReadableKVState;
import com.swirlds.state.spi.ReadableSingletonState;
import com.swirlds.state.spi.ReadableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Provides read-only methods for interacting with CLPR channels in state.
 */
public class ReadableChannelStoreImpl implements ReadableChannelStore {

    /** The underlying data storage class that holds channel data. */
    private final ReadableKVState<ProtoBytes, ClprChannel> channelState;

    /** The states holding the channel sequence and the index maps, which are only looked up when they are used. */
    private final ReadableStates states;

    /** The entity counters, which hold the number of channels. */
    private final ReadableEntityCounters entityCounters;

    /**
     * Create a new {@link ReadableChannelStoreImpl} instance.
     *
     * @param states the state to use
     * @param entityCounters the entity counters
     */
    public ReadableChannelStoreImpl(
            @NonNull final ReadableStates states, @NonNull final ReadableEntityCounters entityCounters) {
        requireNonNull(states);
        this.channelState = states.get(CHANNELS_STATE_ID);
        this.states = states;
        this.entityCounters = requireNonNull(entityCounters);
    }

    @Override
    @Nullable
    public ClprChannel getChannel(@NonNull final Bytes channelId) {
        requireNonNull(channelId);
        return channelState.get(new ProtoBytes(channelId));
    }

    @Override
    public long sizeOfState() {
        return entityCounters.getCounterFor(EntityType.CLPR_CHANNEL);
    }

    @Override
    @NonNull
    public List<Bytes> syncableChannelIds() {
        // One lookup per index number ever issued; those of Channels that stopped being syncable are gaps
        final long lastIndexNum = lastIndexNum();
        final var channelIds = new ArrayList<Bytes>();
        final ReadableKVState<ProtoLong, ProtoBytes> indexedChannels = indexedChannelsState();
        for (long indexNum = 1; indexNum <= lastIndexNum; indexNum++) {
            final var channelId = indexedChannels.get(new ProtoLong(indexNum));
            if (channelId != null) {
                channelIds.add(channelId.value());
            }
        }
        return channelIds;
    }

    @Override
    public long lastIndexNum() {
        final var sequence = channelSequenceState().get();
        return sequence == null ? 0L : sequence.lastIndexNum();
    }

    protected <T extends ReadableSingletonState<ClprChannelSequence>> T channelSequenceState() {
        return (T) states.<ClprChannelSequence>getSingleton(CHANNEL_SEQUENCE_STATE_ID);
    }

    protected <T extends ReadableKVState<ProtoLong, ProtoBytes>> T indexedChannelsState() {
        return (T) states.<ProtoLong, ProtoBytes>get(INDEXED_CHANNELS_STATE_ID);
    }

    protected <T extends ReadableKVState<ProtoBytes, ProtoLong>> T channelIndexNumsState() {
        return (T) states.<ProtoBytes, ProtoLong>get(CHANNEL_INDEX_NUMS_STATE_ID);
    }

    protected <T extends ReadableKVState<ProtoBytes, ClprChannel>> T channelState() {
        return (T) channelState;
    }
}
