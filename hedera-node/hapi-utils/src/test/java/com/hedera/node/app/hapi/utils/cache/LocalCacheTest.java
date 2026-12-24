// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class LocalCacheTest {
    private final AtomicLong now = new AtomicLong(1_000_000_000L);

    @Test
    void loadsOnceAndReturnsCachedValue() {
        final var loads = new AtomicInteger();
        final LocalCache<String, Integer> cache = LocalCache.<String, Integer>newBuilder()
                .build(k -> {
                    loads.incrementAndGet();
                    return k.length();
                });
        assertThat(cache.get("abc")).isEqualTo(3);
        assertThat(cache.get("abc")).isEqualTo(3);
        assertThat(loads).hasValue(1);
        assertThat(cache.getIfPresent("zz")).isNull();
    }

    @Test
    void nullAndThrowingLoadersCacheNothing() {
        final var loads = new AtomicInteger();
        final LocalCache<String, Integer> cache = LocalCache.<String, Integer>newBuilder()
                .build(k -> {
                    loads.incrementAndGet();
                    return null;
                });
        assertThat(cache.get("a")).isNull();
        assertThat(cache.get("a")).isNull();
        assertThat(loads).hasValue(2);
        assertThat(cache.estimatedSize()).isZero();

        final var boom = new IllegalStateException("boom");
        assertThatThrownBy(() -> cache.get("b", k -> {
                    throw boom;
                }))
                .isSameAs(boom);
        assertThat(cache.estimatedSize()).isZero();
    }

    @Test
    void expiresAfterAccess() {
        final LocalCache<String, String> cache = LocalCache.<String, String>newBuilder()
                .expireAfterAccess(Duration.ofSeconds(10))
                .ticker(now::get)
                .build(Function.identity());
        cache.get("a");
        advance(Duration.ofSeconds(8));
        assertThat(cache.getIfPresent("a")).isEqualTo("a"); // refreshes access time
        advance(Duration.ofSeconds(8));
        assertThat(cache.getIfPresent("a")).isEqualTo("a");
        advance(Duration.ofSeconds(10));
        assertThat(cache.getIfPresent("a")).isNull();
        cache.cleanUp();
        assertThat(cache.estimatedSize()).isZero();
    }

    @Test
    void expiresAfterWriteRegardlessOfAccess() {
        final var loads = new AtomicInteger();
        final LocalCache<String, String> cache = LocalCache.<String, String>newBuilder()
                .expireAfterWrite(Duration.ofSeconds(10))
                .ticker(now::get)
                .build(k -> {
                    loads.incrementAndGet();
                    return k;
                });
        cache.get("a");
        advance(Duration.ofSeconds(6));
        cache.get("a");
        advance(Duration.ofSeconds(6));
        cache.get("a");
        assertThat(loads).hasValue(2);
    }

    @Test
    void sweepsExpiredEntriesWithoutExplicitCleanUp() {
        final LocalCache<Integer, Integer> cache = LocalCache.<Integer, Integer>newBuilder()
                .expireAfterWrite(Duration.ofSeconds(10))
                .ticker(now::get)
                .build(Function.identity());
        for (int i = 0; i < 100; i++) {
            cache.get(i);
        }
        advance(Duration.ofSeconds(11));
        cache.get(-1); // triggers the amortized sweep
        assertThat(cache.estimatedSize()).isEqualTo(1);
    }

    @Test
    void evictsLeastRecentlyUsedBeyondMaximumSize() {
        final LocalCache<Integer, Integer> cache = LocalCache.<Integer, Integer>newBuilder()
                .maximumSize(10)
                .ticker(now::get)
                .build(Function.identity());
        for (int i = 0; i < 10; i++) {
            cache.get(i);
            advance(Duration.ofMillis(5));
        }
        cache.getIfPresent(0); // make 0 the most recently used
        advance(Duration.ofMillis(5));
        cache.get(10); // over the bound -> evict down to 9
        assertThat(cache.estimatedSize()).isEqualTo(9);
        assertThat(cache.getIfPresent(0)).isEqualTo(0);
        assertThat(cache.getIfPresent(10)).isEqualTo(10);
        assertThat(cache.getIfPresent(1)).isNull();
        assertThat(cache.getIfPresent(2)).isNull();
    }

    @Test
    void respectsMaximumWeight() {
        final LocalCache<String, String> cache = LocalCache.<String, String>newBuilder()
                .maximumWeight(100, (k, v) -> v.length())
                .ticker(now::get)
                .build(k -> "x".repeat(Integer.parseInt(k)));
        cache.get("60");
        advance(Duration.ofMillis(5));
        cache.get("30");
        advance(Duration.ofMillis(5));
        cache.get("20"); // total 110 > 100 -> evict oldest ("60") to get <= 90
        assertThat(cache.getIfPresent("60")).isNull();
        assertThat(cache.estimatedSize()).isEqualTo(2);
        cache.get("200"); // a single entry heavier than the bound is admitted, then evicted
        assertThat(cache.estimatedSize()).isLessThanOrEqualTo(2);
    }

    @Test
    void softValuesAreReturnedWhileReachable() {
        final LocalCache<String, Object> cache = LocalCache.<String, Object>newBuilder()
                .softValues()
                .expireAfterAccess(Duration.ofMinutes(1))
                .build(k -> new Object());
        final var first = cache.get("a");
        assertThat(cache.get("a")).isSameAs(first);
    }

    @Test
    void concurrentCallersForSameKeyLoadOnce() throws Exception {
        final var loads = new AtomicInteger();
        final var release = new CountDownLatch(1);
        final LocalCache<String, Integer> cache = LocalCache.<String, Integer>newBuilder()
                .expireAfterAccess(Duration.ofMinutes(1))
                .build(k -> {
                    loads.incrementAndGet();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return 42;
                });
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            final var futures = new java.util.ArrayList<Future<Integer>>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> cache.get("k")));
            }
            Thread.sleep(100);
            release.countDown();
            for (final var f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo(42);
            }
        }
        assertThat(loads).hasValue(1);
    }

    @Test
    void boundedUnderConcurrentLoad() throws Exception {
        final LocalCache<Integer, Integer> cache =
                LocalCache.<Integer, Integer>newBuilder().maximumSize(1_000).build(Function.identity());
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int t = 0; t < 8; t++) {
                final int seed = t;
                pool.submit(() -> {
                    for (int i = 0; i < 200_000; i++) {
                        cache.get((i * 31 + seed) % 50_000);
                    }
                });
            }
        }
        cache.cleanUp();
        assertThat(cache.estimatedSize()).isLessThanOrEqualTo(1_000);
    }

    private void advance(final Duration d) {
        now.addAndGet(d.toNanos());
    }
}
