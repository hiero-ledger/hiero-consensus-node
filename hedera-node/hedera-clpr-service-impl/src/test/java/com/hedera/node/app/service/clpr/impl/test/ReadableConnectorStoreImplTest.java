// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.clpr.impl.ReadableConnectorStoreImpl;
import com.hedera.node.app.service.entityid.ReadableEntityCounters;
import com.swirlds.state.spi.ReadableStates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReadableConnectorStoreImplTest {
    @Mock
    private ReadableStates readableStates;

    @Mock
    private ReadableEntityCounters entityCounters;

    @Test
    @DisplayName("the size of state is the connector count")
    void sizeOfStateIsTheConnectorCount() {
        given(entityCounters.getCounterFor(EntityType.CLPR_CONNECTOR)).willReturn(5L);

        assertThat(new ReadableConnectorStoreImpl(readableStates, entityCounters).sizeOfState())
                .isEqualTo(5L);
    }
}
