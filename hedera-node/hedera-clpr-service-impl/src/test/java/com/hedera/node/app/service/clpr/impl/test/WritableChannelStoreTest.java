// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_INDEX_NUMS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_SEQUENCE_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.INDEXED_CHANNELS_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelSequence;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.primitives.ProtoLong;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.impl.WritableChannelStore;
import com.hedera.node.app.service.entityid.WritableEntityCounters;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.FunctionWritableSingletonState;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WritableChannelStoreTest {
    private static final Bytes CHANNEL_ID_1 = Bytes.wrap(new byte[32]);
    private static final Bytes CHANNEL_ID_2 = Bytes.wrap(
            new byte[] {2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2
            });

    @Mock
    private WritableStates writableStates;

    @Mock
    private WritableEntityCounters entityCounters;

    private final AtomicReference<ClprChannelSequence> sequence = new AtomicReference<>();

    private FunctionWritableSingletonState<ClprChannelSequence> sequenceState;

    private MapWritableKVState<ProtoBytes, ClprChannel> channels;

    private MapWritableKVState<ProtoLong, ProtoBytes> indexedChannels;

    private MapWritableKVState<ProtoBytes, ProtoLong> indexNums;

    private WritableChannelStore subject;

    @BeforeEach
    void setUp() {
        channels = MapWritableKVState.<ProtoBytes, ClprChannel>builder(CHANNELS_STATE_ID, "ClprService:CHANNELS")
                .build();
        lenient()
                .when(writableStates.<ProtoBytes, ClprChannel>get(CHANNELS_STATE_ID))
                .thenReturn(channels);
        sequenceState = new FunctionWritableSingletonState<>(
                CHANNEL_SEQUENCE_STATE_ID, "ClprService:CHANNEL_SEQUENCE", sequence::get, sequence::set);
        lenient()
                .when(writableStates.<ClprChannelSequence>getSingleton(CHANNEL_SEQUENCE_STATE_ID))
                .thenReturn(sequenceState);
        indexedChannels = MapWritableKVState.<ProtoLong, ProtoBytes>builder(
                        INDEXED_CHANNELS_STATE_ID, "ClprService:INDEXED_CHANNELS")
                .build();
        lenient()
                .when(writableStates.<ProtoLong, ProtoBytes>get(INDEXED_CHANNELS_STATE_ID))
                .thenReturn(indexedChannels);
        indexNums = MapWritableKVState.<ProtoBytes, ProtoLong>builder(
                        CHANNEL_INDEX_NUMS_STATE_ID, "ClprService:CHANNEL_INDEX_NUMS")
                .build();
        lenient()
                .when(writableStates.<ProtoBytes, ProtoLong>get(CHANNEL_INDEX_NUMS_STATE_ID))
                .thenReturn(indexNums);
        subject = new WritableChannelStore(writableStates, entityCounters);
    }

    @Test
    @DisplayName("an unset index reads as empty")
    void unsetIndexIsEmpty() {
        assertThat(subject.syncableChannelIds()).isEmpty();
    }

    @Test
    @DisplayName("a PENDING channel is not indexed")
    void pendingChannelIsNotIndexed() {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.PENDING));

        assertThat(subject.syncableChannelIds()).isEmpty();
        assertThat(sequenceState.isModified()).isFalse();
        assertThat(indexNumOf(CHANNEL_ID_1)).isZero();
    }

    @Test
    @DisplayName("channels are issued increasing index numbers when they become syncable, in that order")
    void channelsAreIndexedInActivationOrder() {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.PENDING));
        subject.put(channel(CHANNEL_ID_2, ClprChannelStatus.ACTIVE));
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_2, CHANNEL_ID_1);
        assertThat(indexNumOf(CHANNEL_ID_2)).isEqualTo(1L);
        assertThat(indexNumOf(CHANNEL_ID_1)).isEqualTo(2L);
        sequenceState.commit();
        assertThat(sequence.get().lastIndexNum()).isEqualTo(2L);
    }

    @ParameterizedTest
    @EnumSource(
            value = ClprChannelStatus.class,
            names = {"ACTIVE", "PAUSED", "CLOSING", "DRAINED"})
    @DisplayName("rewriting a syncable channel keeps its index number and leaves the index untouched")
    void syncableRewriteKeepsIndexNum(final ClprChannelStatus status) {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));
        sequenceState.commit();
        indexedChannels.commit();
        indexNums.commit();

        subject.put(channel(CHANNEL_ID_1, status));

        assertThat(indexNumOf(CHANNEL_ID_1)).isEqualTo(1L);
        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_1);
        assertThat(sequenceState.isModified()).isFalse();
        assertThat(indexedChannels.modifiedKeys()).isEmpty();
        assertThat(indexNums.modifiedKeys()).isEmpty();
    }

    @Test
    @DisplayName("a CLOSED channel leaves the index, and index numbers are not reused")
    void closedChannelLeavesIndex() {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));
        subject.put(channel(CHANNEL_ID_2, ClprChannelStatus.ACTIVE));

        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.CLOSED));

        assertThat(indexedChannels.get(new ProtoLong(1L))).isNull();
        assertThat(indexNumOf(CHANNEL_ID_1)).isZero();
        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_2);

        // A channel id cannot actually be reused, but the store must not reuse index numbers either way
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        assertThat(indexNumOf(CHANNEL_ID_1)).isEqualTo(3L);
        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_2, CHANNEL_ID_1);
    }

    @Test
    @DisplayName("a removed channel leaves the index")
    void removedChannelLeavesIndex() {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        subject.remove(CHANNEL_ID_1);

        assertThat(subject.syncableChannelIds()).isEmpty();
        assertThat(indexNumOf(CHANNEL_ID_1)).isZero();
        assertThat(subject.getChannel(CHANNEL_ID_1)).isNull();
    }

    @Test
    @DisplayName("removing a channel that is not indexed leaves the index untouched")
    void removedUnindexedChannelLeavesIndexUntouched() {
        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.PENDING));

        subject.remove(CHANNEL_ID_1);

        assertThat(subject.getChannel(CHANNEL_ID_1)).isNull();
        assertThat(sequenceState.isModified()).isFalse();
        assertThat(indexedChannels.modifiedKeys()).isEmpty();
        assertThat(indexNums.modifiedKeys()).isEmpty();
    }

    @Test
    @DisplayName("a syncable channel that predates the index is indexed on its next write")
    void preexistingSyncableChannelIsIndexedOnNextWrite() {
        // As written before the index existed: syncable, with no index entries
        channels.put(new ProtoBytes(CHANNEL_ID_1), channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        assertThat(indexNumOf(CHANNEL_ID_1)).isEqualTo(1L);
        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_1);
    }

    @Test
    @DisplayName("putAndIncrementCount persists a new channel and counts it")
    void putAndIncrementCountCountsTheChannel() {
        subject.putAndIncrementCount(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        assertThat(subject.getChannel(CHANNEL_ID_1)).isEqualTo(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CHANNEL);
    }

    @Test
    @DisplayName("put overwrites a channel without counting it")
    void putDoesNotCount() {
        subject.putAndIncrementCount(channel(CHANNEL_ID_1, ClprChannelStatus.ACTIVE));

        subject.put(channel(CHANNEL_ID_1, ClprChannelStatus.CLOSING));

        assertThat(subject.getChannel(CHANNEL_ID_1)).isEqualTo(channel(CHANNEL_ID_1, ClprChannelStatus.CLOSING));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CHANNEL);
    }

    @Test
    @DisplayName("removing a channel uncounts it only if it exists")
    void removedChannelIsUncountedOnlyIfItExists() {
        subject.remove(CHANNEL_ID_1);
        verifyNoInteractions(entityCounters);

        subject.putAndIncrementCount(channel(CHANNEL_ID_1, ClprChannelStatus.PENDING));
        subject.remove(CHANNEL_ID_1);

        verify(entityCounters).decrementEntityTypeCounter(EntityType.CLPR_CHANNEL);
        assertThat(subject.getChannel(CHANNEL_ID_1)).isNull();
    }

    private long indexNumOf(final Bytes channelId) {
        final var indexNum = indexNums.get(new ProtoBytes(channelId));
        return indexNum == null ? 0L : indexNum.value();
    }

    private static ClprChannel channel(final Bytes channelId, final ClprChannelStatus status) {
        return ClprChannel.newBuilder().channelId(channelId).status(status).build();
    }
}
