// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_SEQUENCE_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.INDEXED_CHANNELS_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelSequence;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.primitives.ProtoLong;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.impl.ReadableChannelStoreImpl;
import com.hedera.node.app.service.entityid.ReadableEntityCounters;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.ReadableStates;
import com.swirlds.state.test.fixtures.FunctionReadableSingletonState;
import com.swirlds.state.test.fixtures.MapReadableKVState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReadableChannelStoreImplTest {
    private static final Bytes CHANNEL_ID_1 = Bytes.wrap(new byte[32]);
    private static final Bytes CHANNEL_ID_2 = Bytes.wrap(
            new byte[] {2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2
            });

    @Mock
    private ReadableStates readableStates;

    @Mock
    private ReadableEntityCounters entityCounters;

    @Test
    @DisplayName("an unset sequence reads as no index number issued and no syncable channel")
    void unsetSequenceIsEmpty() {
        givenSequence(null);

        final var subject = new ReadableChannelStoreImpl(readableStates, entityCounters);

        assertThat(subject.lastIndexNum()).isZero();
        assertThat(subject.syncableChannelIds()).isEmpty();
    }

    @Test
    @DisplayName("reads every indexed channel up to the last index number, skipping gaps")
    void readsIndexedChannels() {
        given(readableStates.<ProtoBytes, ClprChannel>get(CHANNELS_STATE_ID))
                .willReturn(
                        MapReadableKVState.<ProtoBytes, ClprChannel>builder(CHANNELS_STATE_ID, "ClprService:CHANNELS")
                                .build());
        givenSequence(ClprChannelSequence.newBuilder().lastIndexNum(3L).build());
        given(readableStates.<ProtoLong, ProtoBytes>get(INDEXED_CHANNELS_STATE_ID))
                .willReturn(MapReadableKVState.<ProtoLong, ProtoBytes>builder(
                                INDEXED_CHANNELS_STATE_ID, "ClprService:INDEXED_CHANNELS")
                        .value(new ProtoLong(1L), new ProtoBytes(CHANNEL_ID_2))
                        .value(new ProtoLong(3L), new ProtoBytes(CHANNEL_ID_1))
                        .build());

        final var subject = new ReadableChannelStoreImpl(readableStates, entityCounters);

        assertThat(subject.lastIndexNum()).isEqualTo(3L);
        assertThat(subject.syncableChannelIds()).containsExactly(CHANNEL_ID_2, CHANNEL_ID_1);
    }

    @Test
    @DisplayName("the size of state is the channel count")
    void sizeOfStateIsTheChannelCount() {
        given(entityCounters.getCounterFor(EntityType.CLPR_CHANNEL)).willReturn(7L);

        assertThat(new ReadableChannelStoreImpl(readableStates, entityCounters).sizeOfState())
                .isEqualTo(7L);
    }

    private void givenSequence(final ClprChannelSequence sequence) {
        given(readableStates.<ClprChannelSequence>getSingleton(CHANNEL_SEQUENCE_STATE_ID))
                .willReturn(new FunctionReadableSingletonState<>(
                        CHANNEL_SEQUENCE_STATE_ID, "ClprService:CHANNEL_SEQUENCE", () -> sequence));
    }
}
