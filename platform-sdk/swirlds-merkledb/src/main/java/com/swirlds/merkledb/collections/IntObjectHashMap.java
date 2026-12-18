// SPDX-License-Identifier: Apache-2.0
package com.swirlds.merkledb.collections;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A minimal hash map from primitive {@code int} keys to non-null object values. Keys are not boxed.
 * <p>
 * The map uses open addressing with linear probing over two parallel arrays, one for keys and one for values. The table
 * size is always a power of two, and the table doubles when it gets more than half full, so probe sequences stay short.
 * <ul>
 *     <li>The probe reads only the keys array, which is dense: key {@code 0} marks a free slot, and the entry for key
 *     {@code 0} itself is kept in fields of its own.</li>
 *     <li>A key's probe starts at a slot chosen by Fibonacci hashing: the key is multiplied by a constant derived from
 *     the golden ratio, and the top bits of the product select the slot. The multiplication mixes every bit of the key
 *     into the top bits, so keys that differ only in some of their bits, for example only in their high bits, are
 *     still spread over the table.</li>
 * </ul>
 * The map holds at most {@value #MAX_ENTRIES} entries with non-zero keys, plus the entry for key {@code 0}.
 * The map supports only the operations needed by its users: lookups, insertion of a value computed on absence, and
 * iteration. Removal is not supported, which lets the map do without tombstones.
 * <p>
 * This class is not thread safe.
 *
 * @param <V> the type of the values
 */
public final class IntObjectHashMap<V> {

    /** The default number of entries the map holds before it has to grow. */
    private static final int DEFAULT_INITIAL_CAPACITY = 8;

    /** The largest table size, a power of two that still fits into an {@code int} array length. */
    private static final int MAX_TABLE_SIZE = 1 << 30;

    /**
     * The largest number of entries with non-zero keys the map holds, as the table is kept at most half full. The entry
     * for key {@code 0} is kept outside the table and comes on top.
     */
    public static final int MAX_ENTRIES = MAX_TABLE_SIZE >>> 1;

    /** The key that marks a free slot in {@link #keys}. */
    private static final int FREE = 0;

    /** 2^32 divided by the golden ratio, the multiplier of Fibonacci hashing. */
    private static final int FIBONACCI_MULTIPLIER = 0x9E3779B9;

    /**
     * A consumer of one entry of the map.
     *
     * @param <V> the type of the values
     */
    @FunctionalInterface
    public interface EntryConsumer<V> {

        /**
         * Accepts one entry of the map.
         *
         * @param key   the key of the entry
         * @param value the value of the entry, never {@code null}
         */
        void accept(int key, @NonNull V value);
    }

    /** The keys of the entries in the table. {@link #FREE} marks a free slot. */
    private int[] keys;

    /** The values of the entries in the table, in the same slots as their keys. */
    private Object[] values;

    /** The number of entries in the table, which excludes the entry for key {@code 0}. */
    private int occupied;

    /** The value for key {@code 0}, which cannot be kept in the table, or {@code null} if the map has none. */
    private V zeroKeyValue;

    /**
     * How far the product of a key and {@link #FIBONACCI_MULTIPLIER} is shifted right to get the key's home slot:
     * {@code 32 - log2(keys.length)}, so the top {@code log2(keys.length)} bits of the product remain.
     */
    private int shift;

    /**
     * Creates an empty map with the default initial capacity.
     */
    public IntObjectHashMap() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    /**
     * Creates an empty map that holds the given number of entries before it has to grow.
     *
     * @param initialCapacity the number of entries the map holds before it has to grow. Must not be negative and must
     *                        not be greater than {@link #MAX_ENTRIES}.
     * @throws IllegalArgumentException if {@code initialCapacity} is negative or greater than {@link #MAX_ENTRIES}
     */
    public IntObjectHashMap(final int initialCapacity) {
        if (initialCapacity < 0 || initialCapacity > MAX_ENTRIES) {
            throw new IllegalArgumentException(
                    "initialCapacity must be between 0 and " + MAX_ENTRIES + ": " + initialCapacity);
        }
        // the table is kept at most half full; 2 * MAX_ENTRIES still fits into an int
        final int wanted = Math.max(2 * initialCapacity, 2);
        allocateTable(Integer.highestOneBit(wanted - 1) << 1);
    }

    /**
     * Returns the number of entries in the map.
     *
     * @return the number of entries
     */
    public int size() {
        return zeroKeyValue == null ? occupied : occupied + 1;
    }

    /**
     * Returns whether the map has no entries.
     *
     * @return {@code true} if the map is empty
     */
    public boolean isEmpty() {
        return size() == 0;
    }

    /**
     * Returns the value for the given key.
     *
     * @param key the key
     * @return the value, or {@code null} if the map has no entry for the key
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public V get(final int key) {
        if (key == FREE) {
            return zeroKeyValue;
        }
        final int mask = keys.length - 1;
        for (int slot = homeSlot(key); ; slot = (slot + 1) & mask) {
            final int slotKey = keys[slot];
            if (slotKey == key) {
                return (V) values[slot];
            }
            if (slotKey == FREE) {
                return null;
            }
        }
    }

    /**
     * Returns the value for the given key. If the map has no entry for the key, gets a value from the supplier, adds
     * it to the map and returns it.
     *
     * @param key      the key
     * @param supplier the supplier of the value to add. Must not be {@code null} and must not supply {@code null}.
     * @return the value for the key, never {@code null}
     * @throws IllegalStateException if the map has no entry for the key and already holds {@link #MAX_ENTRIES} entries
     *                               with non-zero keys. The map is not changed and the supplier is not called.
     */
    @NonNull
    @SuppressWarnings("unchecked")
    public V getIfAbsentPut(final int key, @NonNull final Supplier<? extends V> supplier) {
        if (key == FREE) {
            if (zeroKeyValue == null) {
                zeroKeyValue = supplied(supplier);
            }
            return zeroKeyValue;
        }
        final int mask = keys.length - 1;
        int slot = homeSlot(key);
        while (true) {
            final int slotKey = keys[slot];
            if (slotKey == key) {
                return (V) values[slot];
            }
            if (slotKey == FREE) {
                break;
            }
            slot = (slot + 1) & mask;
        }
        if (occupied >= (keys.length >>> 1)) {
            // the new entry would make the table more than half full. Grow first, so that if the table cannot grow,
            // the exception leaves the map unchanged and the supplier uncalled
            grow();
            slot = freeSlot(key);
        }
        final V newValue = supplied(supplier);
        keys[slot] = key;
        values[slot] = newValue;
        occupied++;
        return newValue;
    }

    /**
     * Calls the given consumer for every entry of the map, in no particular order. The map must not be modified while
     * it is iterated.
     *
     * @param consumer the consumer to call. Must not be {@code null}.
     */
    @SuppressWarnings("unchecked")
    public void forEach(@NonNull final EntryConsumer<? super V> consumer) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        if (zeroKeyValue != null) {
            consumer.accept(FREE, zeroKeyValue);
        }
        final int[] k = keys;
        final Object[] v = values;
        for (int slot = 0; slot < k.length; slot++) {
            final int key = k[slot];
            if (key != FREE) {
                consumer.accept(key, (V) v[slot]);
            }
        }
    }

    /**
     * Gets a value from the supplier and checks that it is not {@code null}.
     */
    @NonNull
    private static <V> V supplied(@NonNull final Supplier<? extends V> supplier) {
        return Objects.requireNonNull(supplier.get(), "supplier must not supply null");
    }

    /**
     * Returns the slot where the probe for the given key starts. Uses Fibonacci hashing: the product of the key and
     * {@link #FIBONACCI_MULTIPLIER} depends on every bit of the key in its top bits, and the top
     * {@code log2(keys.length)} bits of the product are the slot.
     */
    private int homeSlot(final int key) {
        return (key * FIBONACCI_MULTIPLIER) >>> shift;
    }

    /**
     * Returns the first free slot in the probe sequence of the given key, which must not be in the table.
     */
    private int freeSlot(final int key) {
        final int mask = keys.length - 1;
        int slot = homeSlot(key);
        while (keys[slot] != FREE) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    /**
     * Replaces the table with a new, empty one of the given size.
     *
     * @param tableSize the size of the new table, a power of two of at least 2 and at most {@link #MAX_TABLE_SIZE}
     */
    private void allocateTable(final int tableSize) {
        keys = new int[tableSize];
        values = new Object[tableSize];
        shift = Integer.numberOfLeadingZeros(tableSize - 1);
    }

    /**
     * Doubles the size of the table and moves all entries into the new table.
     *
     * @throws IllegalStateException if the table is already at its largest size. The map is not changed.
     */
    private void grow() {
        if (keys.length >= MAX_TABLE_SIZE) {
            throw new IllegalStateException(
                    "IntObjectHashMap cannot hold more than " + MAX_ENTRIES + " entries with non-zero keys");
        }
        final int[] oldKeys = keys;
        final Object[] oldValues = values;
        allocateTable(oldKeys.length << 1);
        for (int i = 0; i < oldKeys.length; i++) {
            final int key = oldKeys[i];
            if (key != FREE) {
                final int slot = freeSlot(key);
                keys[slot] = key;
                values[slot] = oldValues[i];
            }
        }
    }
}
