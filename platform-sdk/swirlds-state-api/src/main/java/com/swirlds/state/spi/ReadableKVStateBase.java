// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.spi;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A base class for implementations of {@link ReadableKVState} and {@link WritableKVState}.
 *
 * @param <K> The key type
 * @param <V> The value type
 */
public abstract class ReadableKVStateBase<K, V> implements ReadableKVState<K, V> {

    /**
     * A cache of all values read from this {@link ReadableKVState}. If the same value is read
     * twice, rather than going to the underlying merkle data structures to read the data a second
     * time, we simply return it from the cache. We also keep track of all keys read, which is
     * critical for dealing with validating what we read during pre-handle with what may have
     * changed before we got to handle transaction. If the value is "null", this means it was NOT
     * FOUND when we looked it up.
     */
    private final ConcurrentMap<K, V> readCache;

    private final Set<K> unmodifiableReadKeys;

    private static final Object NOT_FOUND_SENTINEL = new Object();

    /** The state ID */
    protected final int stateId;

    /**
     * Create a new StateBase.
     *
     * @param stateId The state ID
     * @param label The state label
     */
    protected ReadableKVStateBase(final int stateId, final String label) {
        this(stateId, label, new ConcurrentHashMap<>());
    }

    /**
     * Create a new StateBase from the provided map.
     *
     * @param stateId The state ID
     * @param label The state label
     * @param readCache A map that is used to init the cache.
     */
    // This constructor is used by some consumers of the API that are outside of this repository.
    @SuppressWarnings("unused")
    protected ReadableKVStateBase(final int stateId, final String label, @NonNull ConcurrentMap<K, V> readCache) {
        this.stateId = stateId;
        this.readCache = Objects.requireNonNull(readCache);
        this.unmodifiableReadKeys = Collections.unmodifiableSet(readCache.keySet());
    }

    /**
     * Create a new StateBase that does <b>not</b> record the values it reads, so {@link #readKeys()} is always
     * empty and every {@link #get(Object)} goes to {@link #readFromDataSource(Object)}. Only for a state whose data
     * source already records reads, and which nothing asks for its read keys: it saves a map insertion (and the hash
     * of the key) on every first read, and a map clear on every reset.
     *
     * @param stateId The state ID
     * @param label The state label
     * @param skipReadCache must be {@code true}; this constructor exists only to opt out of tracking
     */
    protected ReadableKVStateBase(final int stateId, final String label, final boolean skipReadCache) {
        if (!skipReadCache) {
            throw new IllegalArgumentException("Use another constructor to use read cache");
        }
        this.stateId = stateId;
        this.readCache = null;
        this.unmodifiableReadKeys = Collections.emptySet();
    }

    /** {@inheritDoc} */
    @Override
    public final int getStateId() {
        return stateId;
    }

    /** {@inheritDoc} */
    @Override
    @Nullable
    public V get(@NonNull K key) {
        // We need to cache the item because somebody may perform business logic basic on this
        // contains call, even if they never need the value itself!

        Objects.requireNonNull(key);

        // Only skip the cache when explicitly asked for in the constructor
        if (readCache == null) {
            return readFromDataSource(key);
        }
        final var cached = readCache.get(key);
        if (cached != null) {
            return (cached == NOT_FOUND_SENTINEL) ? null : cached;
        }
        final var value = readFromDataSource(key);
        markRead(key, value);
        return value;
    }

    /**
     * Gets the set of keys that a client read from the {@link ReadableKVState}.
     *
     * @return The possibly empty set of keys.
     */
    @NonNull
    public Set<K> readKeys() {
        return unmodifiableReadKeys;
    }

    /** Clears all cached data, including the set of all read keys. */
    /*@OverrideMustCallSuper*/
    public void reset() {
        // ConcurrentHashMap.clear() walks the entire table when empty
        if (readCache != null && !readCache.isEmpty()) {
            readCache.clear();
        }
    }

    /**
     * Reads the keys from the underlying data source (which may be a merkle data structure, a
     * fast-copyable data structure, or something else).
     *
     * @param key key to read from state
     * @return The value read from the underlying data source. May be null.
     */
    protected abstract V readFromDataSource(@NonNull K key);

    /**
     * Records the given key and associated value were read.
     *
     * @param key The key
     * @param value The value
     */
    protected final void markRead(@NonNull K key, @Nullable V value) {
        if (readCache == null) {
            return;
        }
        if (value == null) {
            readCache.put(key, (V) NOT_FOUND_SENTINEL);
        } else {
            readCache.put(key, value);
        }
    }

    /**
     * Gets whether this key has been read at some point by this {@link ReadableKVStateBase}.
     *
     * @param key The key.
     * @return Whether it has been read
     */
    protected final boolean hasBeenRead(@NonNull K key) {
        return readCache != null && readCache.containsKey(key);
    }
}
