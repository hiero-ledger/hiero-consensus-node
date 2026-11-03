// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle.vm;

import static com.swirlds.state.merkle.StateUtils.getStateKeyForKv;
import static com.swirlds.state.merkle.StateUtils.getStateValueForKv;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.merkle.StateValue;
import com.swirlds.state.merkle.StateValue.StateValueCodec;
import com.swirlds.state.spi.WritableKVState;
import com.swirlds.state.spi.WritableKVStateBase;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * An implementation of {@link WritableKVState} backed by a {@link VirtualMap}, resulting in a state
 * that is stored on disk.
 *
 * @param <K> The type of key for the state
 * @param <V> The type of value for the state
 */
public final class VirtualMapWritableKVState<K, V> extends WritableKVStateBase<K, V> {

    /** The backing merkle data structure */
    @NonNull
    private final VirtualMap virtualMap;

    @NonNull
    private final Codec<K> keyCodec;

    @NonNull
    private final Codec<StateValue<V>> stateValueCodec;

    /**
     * The most keys whose encoded bytes are remembered between a read and the write that usually follows it.
     */
    private static final int MAX_REMEMBERED_KEYS = 16;

    /**
     * Keys that were encoded for a read since the last {@link #reset()}, with their encoded state keys. Handlers
     * typically read a key (a balance, say) and then write it back using the very same key object, so remembering
     * the bytes by <em>identity</em> saves encoding the key a second time at commit, and, unlike a hash map keyed
     * by the key, costs no hashing. Only used by the handle thread, like the rest of this class; allocated on first
     * use; and dropped on every reset, so it holds at most {@link #MAX_REMEMBERED_KEYS} keys until the next commit.
     */
    private Object[] rememberedKeys;

    private Bytes[] rememberedStateKeys;
    private int remembered;

    /**
     * Create a new instance
     *
     * @param label       the service label
     * @param stateId     the state ID
     * @param keyCodec    the codec for the key
     * @param virtualMap  the backing merkle data structure to use
     */
    public VirtualMapWritableKVState(
            final int stateId,
            @NonNull final String label,
            @NonNull final Codec<K> keyCodec,
            @NonNull final Codec<V> valueCodec,
            @NonNull final VirtualMap virtualMap) {
        super(stateId, requireNonNull(label));
        this.keyCodec = requireNonNull(keyCodec);
        this.stateValueCodec = new StateValueCodec<>(stateId, requireNonNull(valueCodec));
        this.virtualMap = requireNonNull(virtualMap);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected V readFromDataSource(@NonNull K key) {
        final Bytes stateKey = getStateKeyForKv(stateId, key, keyCodec);
        remember(key, stateKey);
        final StateValue<V> stateValue = virtualMap.get(stateKey, stateValueCodec);
        return stateValue != null ? stateValue.value() : null;
    }

    /** {@inheritDoc} */
    @Override
    protected void putIntoDataSource(@NonNull K key, @NonNull V value) {
        assert keyCodec.toBytes(key) != null;

        final Bytes keyBytes = stateKeyFor(key);
        final StateValue<V> stateValue = getStateValueForKv(stateId, value);

        virtualMap.put(keyBytes, stateValue, stateValueCodec);
    }

    /** {@inheritDoc} */
    @Override
    protected void removeFromDataSource(@NonNull K key) {
        final Bytes stateKey = stateKeyFor(key);
        final StateValue<V> stateValue = virtualMap.remove(stateKey, stateValueCodec);
        final var removedValue = stateValue != null ? stateValue.value() : null;
    }

    /**
     * Remembers the encoded state key of a key that was just read, to be found again by identity.
     *
     * <p>Finding it by identity is only right if the key is not changed after it was read. That is already
     * required of every key: they are used as keys of hash maps in this state's own caches, which a change to
     * the key would corrupt, and the generated key types are immutable.
     */
    private void remember(@NonNull final K key, @NonNull final Bytes stateKey) {
        if (remembered == MAX_REMEMBERED_KEYS) {
            return;
        }
        if (rememberedKeys == null) {
            rememberedKeys = new Object[MAX_REMEMBERED_KEYS];
            rememberedStateKeys = new Bytes[MAX_REMEMBERED_KEYS];
        }
        rememberedKeys[remembered] = key;
        rememberedStateKeys[remembered] = stateKey;
        remembered++;
    }

    /**
     * Returns the state key for a key that is about to be written or removed: the bytes remembered from when this
     * very key object was read, if any, and otherwise a fresh encoding.
     */
    @NonNull
    private Bytes stateKeyFor(@NonNull final K key) {
        for (int i = 0; i < remembered; i++) {
            if (rememberedKeys[i] == key) {
                return rememberedStateKeys[i];
            }
        }
        return getStateKeyForKv(stateId, key, keyCodec);
    }

    /** {@inheritDoc} */
    @Override
    protected void onReset() {
        for (int i = 0; i < remembered; i++) {
            rememberedKeys[i] = null;
            rememberedStateKeys[i] = null;
        }
        remembered = 0;
    }

    /** {@inheritDoc} */
    @Override
    public long sizeOfDataSource() {
        return virtualMap.size();
    }
}
