// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.hapi.utils.CommonUtils.sha256DigestOrThrow;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The bundles {@link ClprBundleSubmitter} verified recently or is verifying now, by digest, with the answer each got,
 * so the same bytes are not verified again for {@link #REPLAY_MEMORY_DURATION}. The submitter decides which answers
 * may be reused; this class only keeps them.
 *
 * <p>At most {@link #MAX_TRACKED_BUNDLE_HASHES} digests are kept, and the least recently used is dropped first. A
 * dropped digest only means its bytes are verified again.
 *
 * <p>Times are readings of a monotonic clock in nanoseconds, such as {@link System#nanoTime()}, and are compared only by
 * their difference, so a step of the wall clock neither stretches nor ends the memory.
 *
 * <p>Thread-safe. One lock guards the map, and verification runs outside it. Looking up a digest and claiming its
 * verification must be one step, so that two callers with the same bytes do not both verify them. The map is ordered
 * by access, so even a lookup changes it, and that order is what picks the digest to drop; a concurrent map keeps no
 * such order and drops nothing on its own.
 */
final class ClprBundleReplayCache {
    /** How long a verified bundle's answer is reused for the same bytes. */
    static final Duration REPLAY_MEMORY_DURATION = Duration.ofMinutes(1);

    private static final long REPLAY_MEMORY_NANOS = REPLAY_MEMORY_DURATION.toNanos();

    /** Most digests kept; the least recently used is dropped first. */
    static final int MAX_TRACKED_BUNDLE_HASHES = 1024;

    /** Guarded by itself. Access order (the third argument), so the eldest entry is the least recently used. */
    private final LinkedHashMap<Bytes, Recent> recent = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<Bytes, Recent> eldest) {
            return size() > MAX_TRACKED_BUNDLE_HASHES;
        }
    };

    /**
     * Returns the answer to reuse for {@code digest}, or claims its verification for the caller.
     *
     * <p>If the same bytes got an answer that has not expired, or another caller is verifying them now, returns that
     * entry; its outcome is {@code true} while the verification is still running. Otherwise records that the caller is
     * verifying them, so that a concurrent caller with the same bytes reuses this verification instead of starting
     * another, and returns {@code null}. That is why this changes the cache before any answer exists. A caller that
     * gets {@code null} must verify the bytes, then call {@link #remember} or {@link #forget}.
     *
     * @param digest the bundle's {@link #digestOf digest}
     * @param now the monotonic clock's current reading, in nanoseconds
     * @return the entry whose outcome to reuse, or {@code null} if the caller claimed the verification
     */
    @Nullable
    Recent getOrClaimVerification(@NonNull final Bytes digest, final long now) {
        requireNonNull(digest);
        synchronized (recent) {
            final var existing = recent.get(digest);
            if (existing != null && existing.until() - now > 0) {
                return existing;
            }
            recent.put(digest, new Recent(now + REPLAY_MEMORY_NANOS, true));
            return null;
        }
    }

    /**
     * Ends a claim by keeping {@code outcome} as the answer for {@code digest} until {@link #REPLAY_MEMORY_DURATION}
     * after {@code since}.
     *
     * @param digest the bundle's digest
     * @param outcome the answer the same bytes get again
     * @param since the monotonic clock's reading, in nanoseconds, when the answer's memory starts
     */
    void remember(@NonNull final Bytes digest, final boolean outcome, final long since) {
        requireNonNull(digest);
        synchronized (recent) {
            recent.put(digest, new Recent(since + REPLAY_MEMORY_NANOS, outcome));
        }
    }

    /**
     * Ends a claim without keeping an answer, so the next copy of the same bytes is verified again.
     *
     * @param digest the bundle's digest
     */
    void forget(@NonNull final Bytes digest) {
        requireNonNull(digest);
        synchronized (recent) {
            recent.remove(digest);
        }
    }

    /** How many digests are kept, including claims still being verified. */
    @VisibleForTesting
    int size() {
        synchronized (recent) {
            return recent.size();
        }
    }

    /**
     * SHA-256 of the channel id and then the bundle payload, which together say exactly what would be verified. Both
     * are fed to the digest directly, without copying them into one array.
     *
     * @param payload the received sync payload
     * @return the digest that identifies the payload in this cache
     */
    @NonNull
    static Bytes digestOf(@NonNull final ClprSyncPayload payload) {
        final var digest = sha256DigestOrThrow();
        payload.channelId().writeTo(digest);
        payload.bundlePayload().writeTo(digest);
        return Bytes.wrap(digest.digest());
    }

    /**
     * A digest being verified or verified recently.
     *
     * @param until the monotonic clock's reading, in nanoseconds, at which the entry expires, after which the same
     *     bytes are verified again
     * @param outcome the answer to reuse; {@code true} while the verification is still running
     */
    record Recent(long until, boolean outcome) {}
}
