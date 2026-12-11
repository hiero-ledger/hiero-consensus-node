// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.spi;

import static org.assertj.core.api.Assertions.assertThat;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/** A {@link ReadableKVStateBase} given a plain, non-concurrent read cache must behave exactly as with a concurrent one. */
class ReadableKVStateBasePlainCacheTest {

    /** Reads from a map, counting the reads, and lets the test choose the type of read cache. */
    private static final class CountingState extends ReadableKVStateBase<String, String> {
        final Map<String, String> backing = new HashMap<>();
        int reads;

        CountingState(final Map<String, String> readCache) {
            super(7, "counting", readCache);
        }

        @Override
        protected String readFromDataSource(@NonNull final String key) {
            reads++;
            return backing.get(key);
        }

        @Override
        public long size() {
            return backing.size();
        }
    }

    private static void exerciseCache(final CountingState state) {
        state.backing.put("a", "1");

        // A value is read from the data source once, and then comes from the cache
        assertThat(state.get("a")).isEqualTo("1");
        assertThat(state.get("a")).isEqualTo("1");
        assertThat(state.reads).isEqualTo(1);

        // So does a value that was not found, which is remembered as not found
        assertThat(state.get("missing")).isNull();
        assertThat(state.get("missing")).isNull();
        assertThat(state.reads).isEqualTo(2);

        // Every key read is reported, found or not, through a read-only view that follows the cache
        final var readKeys = state.readKeys();
        assertThat(readKeys).containsExactlyInAnyOrder("a", "missing");

        // Resetting forgets everything
        state.reset();
        assertThat(readKeys).isEmpty();
        state.backing.put("a", "2");
        assertThat(state.get("a")).isEqualTo("2");
        assertThat(state.reads).isEqualTo(3);
    }

    @Test
    void behavesWithAPlainMapAsReadCache() {
        exerciseCache(new CountingState(new HashMap<>()));
    }

    @Test
    void behavesWithAConcurrentMapAsReadCache() {
        exerciseCache(new CountingState(new ConcurrentHashMap<>()));
    }

    @Test
    void readKeysViewIsReadOnly() {
        final var state = new CountingState(new HashMap<>());
        state.get("x");
        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class, () -> state.readKeys().add("y"));
    }
}
