// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.cache;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.lang.ref.SoftReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToIntBiFunction;

/**
 * A small, dependency-free, thread-safe in-memory cache built only on {@link ConcurrentHashMap}.
 *
 * <p>Supports the subset of features this code base needs: an optional size or weight bound (approximate LRU
 * eviction), optional expire-after-access and/or expire-after-write, and optional soft values. It is meant only for
 * caching <b>pure</b> computations, where eviction timing can affect performance but never results.
 *
 * <p>Semantics worth knowing:
 * <ul>
 *   <li>{@link #get(Object, Function)} computes a missing value at most once per key at a time (callers for the same
 *       key wait), exactly like {@link ConcurrentHashMap#compute}. Loaders must be short and must not access the
 *       cache recursively.</li>
 *   <li>A loader returning {@code null} or throwing leaves nothing cached; exceptions propagate unchanged.</li>
 *   <li>Bounds are enforced lazily and approximately: when exceeded, the least recently used entries are evicted in
 *       a batch down to 90% of the bound by whichever caller wins a {@code tryLock}. The cache
 *       may briefly exceed its bound by the number of concurrent inserts.</li>
 *   <li>Expired entries are never returned; they are swept periodically (every half TTL) by an accessing thread. No
 *       background threads are used.</li>
 * </ul>
 *
 * @param <K> the key type
 * @param <V> the value type
 */
public final class LocalCache<K, V> {
    private static final long ACCESS_TIME_GRANULARITY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long DEFAULT_SOFT_SWEEP_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final ConcurrentHashMap<K, Node<V>> map = new ConcurrentHashMap<>();
    private final AtomicLong totalWeight = new AtomicLong();
    private final ReentrantLock maintenanceLock = new ReentrantLock();

    private final long maximumWeight;
    private final @Nullable ToIntBiFunction<? super K, ? super V> weigher;
    private final long expireAfterAccessNanos;
    private final long expireAfterWriteNanos;
    private final boolean softValues;
    private final boolean tracksAccess;
    private final boolean sweeps;
    private final long sweepIntervalNanos;
    private final LongSupplier ticker;
    private final @Nullable Function<? super K, ? extends V> loader;

    private volatile long nextSweepAt;

    private LocalCache(@NonNull final Builder<K, V> b, @Nullable final Function<? super K, ? extends V> loader) {
        this.maximumWeight = b.maximumWeight;
        this.weigher = b.weigher;
        this.expireAfterAccessNanos = b.expireAfterAccessNanos;
        this.expireAfterWriteNanos = b.expireAfterWriteNanos;
        this.softValues = b.softValues;
        this.ticker = b.ticker;
        this.loader = loader;
        this.tracksAccess = expireAfterAccessNanos > 0 || maximumWeight != Long.MAX_VALUE;
        long sweep = Long.MAX_VALUE;
        if (expireAfterAccessNanos > 0) {
            sweep = Math.min(sweep, expireAfterAccessNanos / 2);
        }
        if (expireAfterWriteNanos > 0) {
            sweep = Math.min(sweep, expireAfterWriteNanos / 2);
        }
        if (softValues) {
            sweep = Math.min(sweep, DEFAULT_SOFT_SWEEP_NANOS);
        }
        this.sweeps = sweep != Long.MAX_VALUE;
        this.sweepIntervalNanos = Math.max(1, sweep);
        this.nextSweepAt = ticker.getAsLong() + sweepIntervalNanos;
    }

    /**
     * Returns a new builder.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @return the builder
     */
    public static <K, V> Builder<K, V> newBuilder() {
        return new Builder<>();
    }

    /**
     * Returns the value for the key, computing it with the loader given at build time if absent or expired.
     *
     * @param key the key
     * @return the value, or {@code null} if the loader returned {@code null}
     */
    public @Nullable V get(@NonNull final K key) {
        if (loader == null) {
            throw new IllegalStateException("No loader configured; use get(key, loader)");
        }
        return get(key, loader);
    }

    /**
     * Returns the value for the key, computing it with the given loader if absent or expired.
     *
     * @param key the key
     * @param mappingFunction the loader
     * @return the value, or {@code null} if the loader returned {@code null}
     */
    public @Nullable V get(@NonNull final K key, @NonNull final Function<? super K, ? extends V> mappingFunction) {
        requireNonNull(key);
        requireNonNull(mappingFunction);
        final long now = ticker.getAsLong();
        final Node<V> existing = map.get(key);
        if (existing != null) {
            final V value = liveValue(existing, now);
            if (value != null) {
                touch(existing, now);
                maybeMaintain(now);
                return value;
            }
        }
        final Object[] result = new Object[1];
        map.compute(key, (k, old) -> {
            if (old != null) {
                final V value = liveValue(old, now);
                if (value != null) {
                    touch(old, now);
                    result[0] = value;
                    return old;
                }
            }
            // If this throws, ConcurrentHashMap leaves the mapping (and therefore our weight accounting) unchanged
            final V loaded = mappingFunction.apply(k);
            if (old != null) {
                totalWeight.addAndGet(-old.weight);
            }
            if (loaded == null) {
                return null;
            }
            final Node<V> created = newNode(k, loaded, now);
            totalWeight.addAndGet(created.weight);
            result[0] = loaded;
            return created;
        });
        maybeMaintain(now);
        @SuppressWarnings("unchecked")
        final V value = (V) result[0];
        return value;
    }

    /**
     * Returns the live value for the key, or {@code null} if absent or expired. Does not load.
     *
     * @param key the key
     * @return the value or {@code null}
     */
    public @Nullable V getIfPresent(@NonNull final K key) {
        requireNonNull(key);
        final long now = ticker.getAsLong();
        final Node<V> node = map.get(key);
        if (node == null) {
            return null;
        }
        final V value = liveValue(node, now);
        if (value != null) {
            touch(node, now);
        }
        maybeMaintain(now);
        return value;
    }

    /**
     * Returns the number of mappings, possibly including expired entries not yet swept.
     *
     * @return the approximate number of entries
     */
    public long estimatedSize() {
        return map.size();
    }

    /** Removes all entries. */
    public void invalidateAll() {
        map.forEach((k, node) -> {
            if (map.remove(k, node)) {
                totalWeight.addAndGet(-node.weight);
            }
        });
    }

    /** Runs pending maintenance (expiry sweep and bound enforcement) now. Mostly useful for tests. */
    public void cleanUp() {
        maintenanceLock.lock();
        try {
            final long now = ticker.getAsLong();
            sweepExpired(now);
            evictIfOverBound();
        } finally {
            maintenanceLock.unlock();
        }
    }

    private @Nullable V liveValue(@NonNull final Node<V> node, final long now) {
        if (expireAfterWriteNanos > 0 && now - node.writeTime >= expireAfterWriteNanos) {
            return null;
        }
        if (expireAfterAccessNanos > 0 && now - node.accessTime >= expireAfterAccessNanos) {
            return null;
        }
        return node.value();
    }

    private void touch(@NonNull final Node<V> node, final long now) {
        // Avoid a volatile write (and cache-line ping-pong between threads) on every hit of a hot entry
        if (tracksAccess && now - node.accessTime >= ACCESS_TIME_GRANULARITY_NANOS) {
            node.accessTime = now;
        }
    }

    private Node<V> newNode(@NonNull final K key, @NonNull final V value, final long now) {
        final int weight = weigher == null ? 1 : weigher.applyAsInt(key, value);
        if (weight < 0) {
            throw new IllegalArgumentException("Negative weight " + weight);
        }
        return softValues ? new SoftNode<>(value, weight, now) : new StrongNode<>(value, weight, now);
    }

    private void maybeMaintain(final long now) {
        final boolean sweepDue = sweeps && now - nextSweepAt >= 0;
        final boolean overBound = totalWeight.get() > maximumWeight;
        if ((sweepDue || overBound) && maintenanceLock.tryLock()) {
            try {
                if (sweepDue) {
                    sweepExpired(now);
                }
                evictIfOverBound();
            } finally {
                maintenanceLock.unlock();
            }
        }
    }

    private void sweepExpired(final long now) {
        if (!sweeps) {
            return;
        }
        map.forEach((k, node) -> {
            if (liveValue(node, now) == null && map.remove(k, node)) {
                totalWeight.addAndGet(-node.weight);
            }
        });
        nextSweepAt = now + sweepIntervalNanos;
    }

    private void evictIfOverBound() {
        if (totalWeight.get() <= maximumWeight) {
            return;
        }
        final long target = maximumWeight - maximumWeight / 10;
        // Snapshot access times first; sorting on live volatile fields could violate the comparator contract
        final List<Candidate<K, V>> candidates = new ArrayList<>(map.size());
        map.forEach((k, node) -> candidates.add(new Candidate<>(k, node, node.accessTime)));
        candidates.sort(Comparator.comparingLong(Candidate::accessTime));
        for (final var candidate : candidates) {
            if (totalWeight.get() <= target) {
                break;
            }
            if (map.remove(candidate.key(), candidate.node())) {
                totalWeight.addAndGet(-candidate.node().weight);
            }
        }
    }

    private record Candidate<K, V>(K key, Node<V> node, long accessTime) {}

    private abstract static sealed class Node<V> permits StrongNode, SoftNode {
        final int weight;
        final long writeTime;
        volatile long accessTime;

        Node(final int weight, final long now) {
            this.weight = weight;
            this.writeTime = now;
            this.accessTime = now;
        }

        abstract @Nullable V value();
    }

    private static final class StrongNode<V> extends Node<V> {
        private final V value;

        StrongNode(final V value, final int weight, final long now) {
            super(weight, now);
            this.value = value;
        }

        @Override
        V value() {
            return value;
        }
    }

    private static final class SoftNode<V> extends Node<V> {
        private final SoftReference<V> ref;

        SoftNode(final V value, final int weight, final long now) {
            super(weight, now);
            this.ref = new SoftReference<>(value);
        }

        @Override
        @Nullable
        V value() {
            return ref.get();
        }
    }

    /**
     * Builder for {@link LocalCache}.
     *
     * @param <K> the key type
     * @param <V> the value type
     */
    public static final class Builder<K, V> {
        private long maximumWeight = Long.MAX_VALUE;
        private @Nullable ToIntBiFunction<? super K, ? super V> weigher;
        private long expireAfterAccessNanos;
        private long expireAfterWriteNanos;
        private boolean softValues;
        private LongSupplier ticker = System::nanoTime;

        private Builder() {}

        /**
         * Bounds the number of entries.
         *
         * @param maximumSize the maximum number of entries
         * @return this builder
         */
        public Builder<K, V> maximumSize(final long maximumSize) {
            if (weigher != null) {
                throw new IllegalStateException("maximumWeight already set");
            }
            return bound(maximumSize);
        }

        /**
         * Bounds the total weight of entries.
         *
         * @param maximumWeight the maximum total weight
         * @param weigher computes the (non-negative) weight of an entry once, when it is stored
         * @return this builder
         */
        public Builder<K, V> maximumWeight(
                final long maximumWeight, @NonNull final ToIntBiFunction<? super K, ? super V> weigher) {
            this.weigher = requireNonNull(weigher);
            return bound(maximumWeight);
        }

        /**
         * Expires entries this long after their last read or write.
         *
         * @param duration the time to live after access
         * @return this builder
         */
        public Builder<K, V> expireAfterAccess(@NonNull final Duration duration) {
            this.expireAfterAccessNanos = positiveNanos(duration);
            return this;
        }

        /**
         * Expires entries this long after they were stored.
         *
         * @param duration the time to live after write
         * @return this builder
         */
        public Builder<K, V> expireAfterWrite(@NonNull final Duration duration) {
            this.expireAfterWriteNanos = positiveNanos(duration);
            return this;
        }

        /**
         * Holds values through {@link SoftReference}s, so the garbage collector may reclaim them under memory
         * pressure.
         *
         * @return this builder
         */
        public Builder<K, V> softValues() {
            this.softValues = true;
            return this;
        }

        /**
         * Overrides the nanosecond time source (for tests).
         *
         * @param ticker the time source
         * @return this builder
         */
        public Builder<K, V> ticker(@NonNull final LongSupplier ticker) {
            this.ticker = requireNonNull(ticker);
            return this;
        }

        /**
         * Builds a cache whose values are supplied per call via {@link LocalCache#get(Object, Function)}.
         *
         * @return the cache
         */
        public LocalCache<K, V> build() {
            return new LocalCache<>(this, null);
        }

        /**
         * Builds a cache that loads missing values with the given loader via {@link LocalCache#get(Object)}.
         *
         * @param loader the loader
         * @return the cache
         */
        public LocalCache<K, V> build(@NonNull final Function<? super K, ? extends V> loader) {
            return new LocalCache<>(this, requireNonNull(loader));
        }

        private Builder<K, V> bound(final long bound) {
            if (bound < 0) {
                throw new IllegalArgumentException("Bound must be non-negative: " + bound);
            }
            this.maximumWeight = bound;
            return this;
        }

        private static long positiveNanos(@NonNull final Duration duration) {
            if (duration.isNegative() || duration.isZero()) {
                throw new IllegalArgumentException("Duration must be positive: " + duration);
            }
            return duration.toNanos();
        }
    }
}
