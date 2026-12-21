// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.test.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hedera.pbj.runtime.hashing.WritableMessageDigest;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.ConfigurationBuilder;
import com.swirlds.virtualmap.MerkleHasher;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.config.VirtualMapConfig;
import com.swirlds.virtualmap.datasource.VirtualDataSource;
import com.swirlds.virtualmap.datasource.VirtualDataSourceBuilder;
import com.swirlds.virtualmap.datasource.VirtualHashChunk;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.test.fixtures.datasource.InMemoryBuilder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.CryptographyException;
import org.hiero.base.crypto.Hash;

/**
 * Methods for testing {@link VirtualMap}.
 */
public final class VirtualMapTestUtils {

    private VirtualMapTestUtils() {}

    public static final Configuration DEFAULT_CONFIGURATION =
            ConfigurationBuilder.create().autoDiscoverExtensions().build();

    public static final VirtualMapConfig DEFAULT_VIRTUAL_MAP_CONFIG =
            DEFAULT_CONFIGURATION.getConfigData(VirtualMapConfig.class);

    private static final MessageDigest MESSAGE_DIGEST = Cryptography.DEFAULT_DIGEST_TYPE.buildDigest();

    private static final WritableMessageDigest DIGEST_WRITER = new WritableMessageDigest(MESSAGE_DIGEST);

    public static VirtualMap createMap() {
        return createMap(DEFAULT_CONFIGURATION);
    }

    public static VirtualMap createMap(final Configuration config) {
        final VirtualDataSourceBuilder builder = new InMemoryBuilder();
        return new VirtualMap(builder, config);
    }

    public static Hash hash(final long t) {
        try {
            final MessageDigest md = MessageDigest.getInstance(Cryptography.DEFAULT_DIGEST_TYPE.algorithmName());
            final ByteBuffer buf = ByteBuffer.allocate(Long.BYTES);
            buf.putLong(t);
            md.update(buf);
            return new Hash(md.digest(), Cryptography.DEFAULT_DIGEST_TYPE);
        } catch (final NoSuchAlgorithmException e) {
            throw new CryptographyException(e);
        }
    }

    public static Hash hash(final VirtualLeafBytes<?> leaf) {
        return MerkleHasher.leafNodeHash(leaf, DIGEST_WRITER, Cryptography.DEFAULT_DIGEST_TYPE);
    }

    public static Hash loadHash(final VirtualDataSource dataSource, final long path, final int hashChunkHeight)
            throws IOException {
        if (path > dataSource.getLastLeafPath()) {
            return null;
        }
        final long hashChunkId = VirtualHashChunk.pathToChunkId(path, hashChunkHeight);
        final VirtualHashChunk hashChunk = dataSource.loadHashChunk(hashChunkId);
        if (hashChunk == null) {
            return null;
        }

        return hashChunk.calcHash(
                path,
                dataSource.getFirstLeafPath(),
                dataSource.getLastLeafPath(),
                DIGEST_WRITER,
                Cryptography.DEFAULT_DIGEST_TYPE);
    }

    /**
     * Builds a {@link Stream} of {@link VirtualHashChunk}s from individual {@code (path, hash)} items.
     * Items are grouped into chunks by their path, and the resulting chunks are emitted ordered by
     * chunk path.
     */
    public static final class HashChunkStreamBuilder {

        private final int hashChunkHeight;
        private final Map<Long, VirtualHashChunk> chunks = new HashMap<>();

        public HashChunkStreamBuilder(final int hashChunkHeight) {
            this.hashChunkHeight = hashChunkHeight;
        }

        public HashChunkStreamBuilder add(final long path, final Hash hash) {
            final long chunkId = VirtualHashChunk.pathToChunkId(path, hashChunkHeight);
            final long chunkPath = VirtualHashChunk.chunkIdToChunkPath(chunkId, hashChunkHeight);
            chunks.computeIfAbsent(chunkId, _ -> new VirtualHashChunk(chunkPath, hashChunkHeight))
                    .setHashAtPath(path, hash);
            return this;
        }

        public Stream<VirtualHashChunk> build() {
            return chunks.values().stream().sorted(Comparator.comparingLong(VirtualHashChunk::path));
        }
    }

    /**
     * Validate that two virtual maps contain the same data (size, range, internal node hashes, leaves).
     */
    public static void assertVmsAreEqual(final VirtualMap expectedMap, final VirtualMap actualMap) {
        assertEquals(expectedMap.size(), actualMap.size(), "size should match");

        if (expectedMap.isEmpty() && actualMap.isEmpty()) {
            return;
        }

        // make sure that the hashes are calculated
        expectedMap.getHash();
        actualMap.getHash();

        assertEquals(expectedMap.getHash(), actualMap.getHash(), "hash should match");

        final VirtualMap.Metadata expectedMetadata = expectedMap.getMetadata();
        final VirtualMap.Metadata actualMetadata = actualMap.getMetadata();

        assertEquals(expectedMetadata, actualMetadata, "metadata should match");

        for (long i = expectedMetadata.getFirstLeafPath(); i <= expectedMetadata.getLastLeafPath(); i++) {
            assertEquals(
                    expectedMap.getRecords().findLeafRecord(i),
                    actualMap.getRecords().findLeafRecord(i),
                    "leaf records should match");
        }

        for (long i = 1; i <= expectedMetadata.getLastLeafPath(); i++) {
            assertEquals(
                    expectedMap.getRecords().findHash(i), actualMap.getRecords().findHash(i), "hashes should match");
        }
    }
}
