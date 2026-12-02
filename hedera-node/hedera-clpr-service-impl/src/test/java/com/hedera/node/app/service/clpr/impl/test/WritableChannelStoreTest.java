// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.impl.WritableChannelStore;
import com.hedera.node.app.service.entityid.WritableEntityCounters;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WritableChannelStoreTest {
    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);

    @Mock
    private WritableStates writableStates;

    @Mock
    private WritableEntityCounters entityCounters;

    private WritableChannelStore subject;

    @BeforeEach
    void setUp() {
        given(writableStates.<ProtoBytes, ClprChannel>get(CHANNELS_STATE_ID))
                .willReturn(
                        MapWritableKVState.<ProtoBytes, ClprChannel>builder(CHANNELS_STATE_ID, "ClprService:CHANNELS")
                                .build());
        subject = new WritableChannelStore(writableStates, entityCounters);
    }

    @Test
    @DisplayName("putAndIncrementCount persists a new channel and counts it")
    void putAndIncrementCountCountsTheChannel() {
        subject.putAndIncrementCount(channel(ClprChannelStatus.ACTIVE));

        assertThat(subject.getChannel(CHANNEL_ID)).isEqualTo(channel(ClprChannelStatus.ACTIVE));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CHANNEL);
    }

    @Test
    @DisplayName("put overwrites a channel without counting it")
    void putDoesNotCount() {
        subject.putAndIncrementCount(channel(ClprChannelStatus.ACTIVE));

        subject.put(channel(ClprChannelStatus.CLOSING));

        assertThat(subject.getChannel(CHANNEL_ID)).isEqualTo(channel(ClprChannelStatus.CLOSING));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CHANNEL);
    }

    @Test
    @DisplayName("removing a channel uncounts it only if it exists")
    void removedChannelIsUncountedOnlyIfItExists() {
        subject.remove(CHANNEL_ID);
        verifyNoInteractions(entityCounters);

        subject.putAndIncrementCount(channel(ClprChannelStatus.PENDING));
        subject.remove(CHANNEL_ID);

        verify(entityCounters).decrementEntityTypeCounter(EntityType.CLPR_CHANNEL);
        assertThat(subject.getChannel(CHANNEL_ID)).isNull();
    }

    private static ClprChannel channel(final ClprChannelStatus status) {
        return ClprChannel.newBuilder().channelId(CHANNEL_ID).status(status).build();
    }
}
