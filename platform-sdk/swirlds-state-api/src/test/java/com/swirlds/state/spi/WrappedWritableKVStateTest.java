// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.spi;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import com.swirlds.state.test.fixtures.StateTestBase;
import java.util.HashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * This test verifies the behavior of {@link WrappedWritableKVState}.
 */
class WrappedWritableKVStateTest extends StateTestBase {

    private WritableKVStateBase<ProtoBytes, ProtoBytes> delegate;
    private WrappedWritableKVState<ProtoBytes, ProtoBytes> state;

    @BeforeEach
    public void setUp() {
        final var map = new HashMap<ProtoBytes, ProtoBytes>();
        map.put(A_KEY, APPLE);
        map.put(B_KEY, BANANA);
        this.delegate = new MapWritableKVState<>(FRUIT_STATE_ID, FRUIT_STATE_LABEL, map);
        this.state = Mockito.spy(new WrappedWritableKVState<>(delegate));
    }

    @Test
    @DisplayName("If we commit on the wrapped state, the commit goes to the delegate, but not the" + " backing store")
    void commitGoesToDelegateNotBackingStore() {
        state.put(B_KEY, BLACKBERRY);
        state.put(E_KEY, ELDERBERRY);

        // These values should be in the wrapped state, but not in the delegate
        assertThat(state.get(B_KEY)).isEqualTo(BLACKBERRY); // Has the new value
        assertThat(state.get(E_KEY)).isEqualTo(ELDERBERRY); // Has the new value
        assertThat(delegate.get(B_KEY)).isEqualTo(BANANA); // Has the old value
        assertThat(delegate.get(E_KEY)).isNull(); // Has no value yet

        // After committing, the values MUST be flushed to the delegate
        state.commit();
        assertThat(state.get(B_KEY)).isEqualTo(BLACKBERRY); // Has the new value
        assertThat(state.get(E_KEY)).isEqualTo(ELDERBERRY); // Has the new value
        assertThat(delegate.get(B_KEY)).isEqualTo(BLACKBERRY); // Has the new value
        assertThat(delegate.get(E_KEY)).isEqualTo(ELDERBERRY); // Has the new value
    }

    @Test
    @DisplayName("A wrapped state records no reads itself; its read keys are the delegate's")
    void readsAreRecordedOnlyByTheDelegate() {
        assertThat(state.get(A_KEY)).isEqualTo(APPLE);
        assertThat(state.get(UNKNOWN_KEY)).isNull();

        assertThat(delegate.readKeys()).containsExactlyInAnyOrder(A_KEY, UNKNOWN_KEY);
        assertThat(state.readKeys()).containsExactlyInAnyOrder(A_KEY, UNKNOWN_KEY);
    }

    @Test
    @DisplayName("Reads through a wrapped state see its own modifications and the delegate's values")
    void readsSeeModificationsAndDelegateValues() {
        state.put(A_KEY, BLACKBERRY);
        state.remove(B_KEY);

        assertThat(state.get(A_KEY)).isEqualTo(BLACKBERRY);
        assertThat(state.get(B_KEY)).isNull();
        assertThat(state.getOriginalValue(A_KEY)).isEqualTo(APPLE);

        state.reset();
        assertThat(state.get(A_KEY)).isEqualTo(APPLE);
        assertThat(state.get(B_KEY)).isEqualTo(BANANA);
    }
}
