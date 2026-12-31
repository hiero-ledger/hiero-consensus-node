// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CONNECTORS_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.impl.WritableConnectorStore;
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
class WritableConnectorStoreTest {
    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);
    private static final Bytes CONNECTOR_ID = Bytes.wrap(new byte[] {1, 2, 3});
    private static final ClprConnectorKey KEY = new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ID);

    @Mock
    private WritableStates writableStates;

    @Mock
    private WritableEntityCounters entityCounters;

    private WritableConnectorStore subject;

    @BeforeEach
    void setUp() {
        given(writableStates.<ClprConnectorKey, ClprConnector>get(CONNECTORS_STATE_ID))
                .willReturn(MapWritableKVState.<ClprConnectorKey, ClprConnector>builder(
                                CONNECTORS_STATE_ID, "ClprService:CONNECTORS")
                        .build());
        subject = new WritableConnectorStore(writableStates, entityCounters);
    }

    @Test
    @DisplayName("putAndIncrementCount persists a new connector and counts it")
    void putAndIncrementCountCountsTheConnector() {
        subject.putAndIncrementCount(connector(1L));

        assertThat(subject.getConnector(KEY)).isEqualTo(connector(1L));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CONNECTOR);
    }

    @Test
    @DisplayName("put overwrites a connector without counting it")
    void putDoesNotCount() {
        subject.putAndIncrementCount(connector(1L));

        subject.put(connector(2L));

        assertThat(subject.getConnector(KEY)).isEqualTo(connector(2L));
        verify(entityCounters).incrementEntityTypeCount(EntityType.CLPR_CONNECTOR);
    }

    @Test
    @DisplayName("removing a connector uncounts it only if it exists")
    void removedConnectorIsUncountedOnlyIfItExists() {
        subject.remove(KEY);
        verifyNoInteractions(entityCounters);

        subject.putAndIncrementCount(connector(1L));
        subject.remove(KEY);

        verify(entityCounters).decrementEntityTypeCounter(EntityType.CLPR_CONNECTOR);
        assertThat(subject.getConnector(KEY)).isNull();
    }

    private static ClprConnector connector(final long lockedStake) {
        return ClprConnector.newBuilder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ID)
                .lockedStake(lockedStake)
                .build();
    }
}
