// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils;
import com.swirlds.state.merkle.StateKeyUtils;
import com.swirlds.state.merkle.StateValue.StateValueCodec;
import com.swirlds.state.test.fixtures.merkle.MerkleTestBase;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A key that is read and then written back as the same object should only be encoded once: the encoded bytes are
 * remembered between the read and the write, by identity, until the next commit.
 */
class VirtualMapWritableKVStateKeyReuseTest extends MerkleTestBase {

    private static ProtoBytes bytesOf(final String s) {
        return new ProtoBytes(Bytes.wrap(s));
    }

    private Codec<ProtoBytes> keyCodec;
    private VirtualMapWritableKVState<ProtoBytes, ProtoBytes> state;

    /**
     * The keys that were encoded into state keys, one entry per {@code StateKeyUtils.kvKey} call. Counted at
     * {@code write}, which {@code kvKey} calls exactly once, and only when {@code kvKey} is on the stack, so other
     * uses of the codec (such as an assertion in the state that serializes the key) are not counted.
     */
    private final List<ProtoBytes> encodedKeys = new ArrayList<>();

    private static boolean insideKvKey() {
        return StackWalker.getInstance()
                .walk(frames -> frames.anyMatch(f -> f.getClassName().endsWith("StateKeyUtils")
                        && f.getMethodName().equals("kvKey")));
    }

    private long timesEncoded(final ProtoBytes key) {
        return encodedKeys.stream().filter(k -> k == key).count();
    }

    @BeforeEach
    void setUp() throws Exception {
        setupFruitVirtualMap();
        keyCodec = spy(ProtoBytes.PROTOBUF);
        doAnswer(invocation -> {
                    if (insideKvKey()) {
                        encodedKeys.add(invocation.getArgument(0));
                    }
                    return invocation.callRealMethod();
                })
                .when(keyCodec)
                .write(any(ProtoBytes.class), any());
        state = new VirtualMapWritableKVState<>(
                FRUIT_STATE_ID, FRUIT_STATE_LABEL, keyCodec, ProtoBytes.PROTOBUF, fruitVirtualMap);
    }

    @AfterEach
    void tearDown() {
        fruitVirtualMap.release();
        MerkleDbTestUtils.assertAllDatabasesClosed();
    }

    /** What is in the virtual map for the given key, read the long way, independent of the state under test. */
    private ProtoBytes storedValue(final ProtoBytes key) {
        final var stateKey = StateKeyUtils.kvKey(FRUIT_STATE_ID, key, ProtoBytes.PROTOBUF);
        final var stored = fruitVirtualMap.get(stateKey, new StateValueCodec<>(FRUIT_STATE_ID, ProtoBytes.PROTOBUF));
        return stored == null ? null : stored.value();
    }

    @Test
    @DisplayName("Reading and then writing the same key object encodes the key once")
    void sameKeyObjectIsEncodedOnce() {
        final var key = bytesOf("apple");
        assertThat(state.get(key)).isNull();

        state.put(key, bytesOf("red"));
        state.commit();

        assertThat(timesEncoded(key)).isEqualTo(1);
        assertThat(storedValue(key)).isEqualTo(bytesOf("red"));
    }

    @Test
    @DisplayName("An equal but different key object is encoded again, and the result is still right")
    void equalKeyObjectFallsBackToEncoding() {
        final var readKey = bytesOf("banana");
        final var writeKey = bytesOf("banana");
        assertThat(readKey).isNotSameAs(writeKey).isEqualTo(writeKey);
        assertThat(state.get(readKey)).isNull();

        state.put(writeKey, bytesOf("yellow"));
        state.commit();

        // Each object was encoded once: the read one when it was read, the other as a fallback when it was written
        assertThat(timesEncoded(readKey)).isEqualTo(1);
        assertThat(timesEncoded(writeKey)).isEqualTo(1);
        assertThat(storedValue(readKey)).isEqualTo(bytesOf("yellow"));
    }

    @Test
    @DisplayName("Removing a key that was read as the same object also reuses the bytes")
    void removeReusesBytes() {
        final var key = bytesOf("cherry");
        state.put(key, bytesOf("dark"));
        state.commit();
        assertThat(storedValue(key)).isEqualTo(bytesOf("dark"));

        final var again = bytesOf("cherry");
        assertThat(state.get(again)).isEqualTo(bytesOf("dark"));
        state.remove(again);
        state.commit();

        assertThat(timesEncoded(again)).isEqualTo(1);
        assertThat(storedValue(again)).isNull();
    }

    @Test
    @DisplayName("Remembered bytes are dropped by commit, so a later transaction never sees stale ones")
    void rememberedBytesAreDroppedOnCommit() {
        final var key = bytesOf("date");
        assertThat(state.get(key)).isNull();
        state.commit(); // ends the "transaction" in which the key was read

        // The same object written in a new "transaction" has to be encoded afresh
        state.put(key, bytesOf("sweet"));
        state.commit();

        assertThat(timesEncoded(key)).isEqualTo(2);
        assertThat(storedValue(key)).isEqualTo(bytesOf("sweet"));
    }

    @Test
    @DisplayName("Remembering is capped, and keys beyond the cap are still handled correctly")
    void keysBeyondTheCapStillWork() {
        final var keys = new ProtoBytes[100];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = bytesOf("k" + i);
            assertThat(state.get(keys[i])).isNull();
        }
        for (int i = 0; i < keys.length; i++) {
            state.put(keys[i], bytesOf("v" + i));
        }
        state.commit();

        for (int i = 0; i < keys.length; i++) {
            assertThat(storedValue(keys[i])).isEqualTo(bytesOf("v" + i));
        }
        // Whatever was remembered was encoded once, the rest twice, and never more
        for (final var key : keys) {
            assertThat(timesEncoded(key)).isBetween(1L, 2L);
        }
        assertThat(encodedKeys.size()).isBetween(keys.length + 1, 2 * keys.length - 1);
    }
}
