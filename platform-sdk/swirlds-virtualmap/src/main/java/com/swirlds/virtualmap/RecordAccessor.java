// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap;

import static com.swirlds.virtualmap.MerklePathUtils.INVALID_PATH;
import static com.swirlds.virtualmap.MerklePathUtils.ROOT_PATH;

import com.hedera.pbj.runtime.hashing.WritableMessageDigest;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.datasource.VirtualDataSource;
import com.swirlds.virtualmap.datasource.VirtualHashChunk;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.cache.VirtualNodeCache;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import org.hiero.base.concurrent.ThreadLocalStorage;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;

/**
 * Utility class that provides access to virtual records. Recently updated virtual records
 * are in virtual node cache, others are on disk (in the data source). This class provides
 * a layer on top of the cache and the data source. Every request is first sent to the
 * cache. If the cache doesn't contain the requested record, it is looked up in the data
 * source.
 */
@SuppressWarnings("rawtypes")
public final class RecordAccessor {

    private final VirtualMap.Metadata metadata;
    private final int hashChunkHeight;
    private final VirtualNodeCache cache;
    private final VirtualDataSource dataSource;

    /**
     * Create a new {@link RecordAccessor}.
     *
     * @param metadata
     * 		The metadata. Cannot be null.
     * @param hashChunkHeight
     *      Hash chunk height
     * @param cache
     * 		The cache. Cannot be null.
     * @param dataSource
     * 		The data source. Can be null.
     */
    public RecordAccessor(
            @NonNull final VirtualMap.Metadata metadata,
            final int hashChunkHeight,
            @NonNull final VirtualNodeCache cache,
            @NonNull final VirtualDataSource dataSource) {
        this.metadata = Objects.requireNonNull(metadata);
        this.hashChunkHeight = hashChunkHeight;
        this.cache = Objects.requireNonNull(cache);
        this.dataSource = dataSource;
    }

    public VirtualMap.Metadata getMetadata() {
        return metadata;
    }

    public int getHashChunkHeight() {
        return this.hashChunkHeight;
    }

    /**
     * Determines if a given path refers to a leaf
     *
     * @param path the virtual path
     * @return {@code true} if the path is within the leaf range
     */
    public boolean isLeaf(final long path) {
        return metadata.isLeaf(path);
    }

    public Hash rootHash() {
        final long size = metadata.getSize();
        if (size == 0) {
            return null;
        }
        VirtualHashChunk rootChunk = cache.lookupHashChunkById(0);
        if (rootChunk == null) {
            try {
                rootChunk = dataSource.loadHashChunk(0);
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to read root hash chunk from data source", e);
            }
        }
        final DigestType digestType = Cryptography.DEFAULT_DIGEST_TYPE;
        final WritableMessageDigest messageDigest =
                ThreadLocalStorage.getWritableMessageDigest(digestType.algorithmName());
        assert rootChunk != null;
        return rootChunk.chunkRootHash(
                metadata.getFirstLeafPath(), metadata.getLastLeafPath(), messageDigest, digestType);
    }

    /**
     * Gets the {@link Hash} at a given path. If there is no record at the path, null is returned.
     *
     * @param path
     * 		Virtual node path
     * @return
     * 		Null if the virtual record doesn't exist. Either the path is bad, or the record has been deleted,
     * 		or the record has never been created.
     * @throws UncheckedIOException
     * 		If we fail to access the data store, then a catastrophic error occurred and
     * 		an UncheckedIOException is thrown.
     */
    @Nullable
    public Hash findHash(final long path) {
        assert path >= 0;
        if ((path < 0) || (path > metadata.getLastLeafPath())) {
            return null;
        }
        if (path == ROOT_PATH) {
            return rootHash();
        }
        final long chunkId = VirtualHashChunk.pathToChunkId(path, hashChunkHeight);
        final VirtualHashChunk cachedChunk = cache.lookupHashChunkById(chunkId);
        if (cachedChunk != null) {
            return calcHash(cachedChunk, true, path);
        }
        final VirtualHashChunk loadedChunk = loadHashChunk(chunkId);
        return (loadedChunk != null) ? calcHash(loadedChunk, false, path) : null;
    }

    /**
     * Gets the hashes at the given paths. The result is the same as calling {@link #findHash(long)} for every path,
     * but a hash chunk is looked up only once for consecutive paths in it. A hash chunk contains hashes of many
     * nearby nodes, so the paths of a reconnect request, which usually come in runs of nearby paths, mostly share
     * a few chunks.
     *
     * @param paths
     * 		Virtual node paths
     * @return
     * 		The hashes in the order of the paths, null for a path {@link #findHash(long)} returns null for
     * @throws UncheckedIOException
     * 		If we fail to access the data store, then a catastrophic error occurred and
     * 		an UncheckedIOException is thrown.
     */
    @NonNull
    public Hash[] findHashes(@NonNull final long... paths) {
        final Hash[] hashes = new Hash[paths.length];
        long chunkId = INVALID_PATH;
        VirtualHashChunk chunk = null;
        boolean cached = false;
        for (int i = 0; i < paths.length; i++) {
            final long path = paths[i];
            assert path >= 0;
            if ((path < 0) || (path > metadata.getLastLeafPath())) {
                continue;
            }
            if (path == ROOT_PATH) {
                hashes[i] = rootHash();
                continue;
            }
            final long pathChunkId = VirtualHashChunk.pathToChunkId(path, hashChunkHeight);
            if (pathChunkId != chunkId) {
                chunkId = pathChunkId;
                chunk = cache.lookupHashChunkById(chunkId);
                cached = (chunk != null);
                if (!cached) {
                    chunk = loadHashChunk(chunkId);
                }
            }
            if (chunk != null) {
                hashes[i] = calcHash(chunk, cached, path);
            }
        }
        return hashes;
    }

    @Nullable
    private VirtualHashChunk loadHashChunk(final long chunkId) {
        try {
            return dataSource.loadHashChunk(chunkId);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to read node hash from data source by path", e);
        }
    }

    /**
     * Calculates the hash at the given path from a hash chunk. A chunk from the cache is read with this map's leaf
     * path range, a chunk loaded from the data source with the data source's leaf path range.
     */
    private Hash calcHash(@NonNull final VirtualHashChunk chunk, final boolean cached, final long path) {
        final DigestType digestType = Cryptography.DEFAULT_DIGEST_TYPE;
        final WritableMessageDigest messageDigest =
                ThreadLocalStorage.getWritableMessageDigest(digestType.algorithmName());
        return cached
                ? chunk.calcHash(
                        path, metadata.getFirstLeafPath(), metadata.getLastLeafPath(), messageDigest, digestType)
                : chunk.calcHash(
                        path, dataSource.getFirstLeafPath(), dataSource.getLastLeafPath(), messageDigest, digestType);
    }

    /**
     * Locates and returns a leaf node based on the given key. If the leaf
     * node already exists in memory, then the same instance is returned each time.
     * If the node is not in memory, then a new instance is returned. To save
     * it in memory, set <code>cache</code> to true. If the key cannot be found in
     * the data source, then null is returned.
     *
     * @param key The key. Must not be null.
     * @return The leaf, or null if there is not one.
     * @throws UncheckedIOException
     * 		If we fail to access the data store, then a catastrophic error occurred and
     * 		an UncheckedIOException is thrown.
     */
    @Nullable
    public VirtualLeafBytes findLeafRecord(final @NonNull Bytes key) {
        VirtualLeafBytes rec = cache.lookupLeafByKey(key);
        if (rec == null) {
            try {
                rec = dataSource.loadLeafRecord(key);
                if (rec != null) {
                    assert rec.keyBytes().equals(key)
                            : "The key we found from the DB does not match the one we were looking for! key=" + key;
                }
            } catch (final IOException ex) {
                throw new UncheckedIOException("Failed to read a leaf record from the data source by key", ex);
            }
        }

        return rec == VirtualNodeCache.DELETED_LEAF_RECORD ? null : rec;
    }

    /**
     * Locates and returns a leaf node based on the path. If the leaf
     * node already exists in memory, then the same instance is returned each time.
     * If the node is not in memory, then a new instance is returned. To save
     * it in memory, set <code>cache</code> to true. If the leaf cannot be found in
     * the data source, then null is returned.
     *
     * @param path
     * 		The path
     * @return The leaf, or null if there is not one.
     * @throws UncheckedIOException
     * 		If we fail to access the data store, then a catastrophic error occurred and
     * 		an UncheckedIOException is thrown.
     */
    @Nullable
    public VirtualLeafBytes findLeafRecord(final long path) {
        assert path != INVALID_PATH;
        assert path != ROOT_PATH;

        if (!metadata.isLeaf(path)) {
            return null;
        }

        VirtualLeafBytes rec = cache.lookupLeafByPath(path);
        if (rec == null) {
            try {
                rec = dataSource.loadLeafRecord(path);
                if (rec != null) {
                    assert rec.path() == path
                            : "The path we found from the DB does not match the one we were looking for! path=" + path;
                }
            } catch (final IOException ex) {
                throw new UncheckedIOException("Failed to read a leaf record from the data source by path", ex);
            }
        }

        return rec == VirtualNodeCache.DELETED_LEAF_RECORD ? null : rec;
    }

    /**
     * Finds the path of the given key.
     * @param key The key. Must not be null.
     * @return The path or INVALID_PATH if the key is not found.
     */
    public long findPath(final @NonNull Bytes key) {
        final VirtualLeafBytes rec = cache.lookupLeafByKey(key);
        if (rec != null) {
            return rec.path();
        }
        try {
            return dataSource.findKey(key);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed to find key in the data source", ex);
        }
    }

    /**
     * Closes this record accessor and releases all its resources.
     *
     * @throws IOException If an I/O error occurs
     */
    public void close() throws IOException {
        dataSource.close();
    }
}
