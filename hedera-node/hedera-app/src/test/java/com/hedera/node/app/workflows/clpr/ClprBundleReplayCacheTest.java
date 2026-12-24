// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.workflows.clpr.ClprBundleReplayCache.MAX_TRACKED_BUNDLE_HASHES;
import static com.hedera.node.app.workflows.clpr.ClprBundleReplayCache.REPLAY_MEMORY_DURATION;
import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ClprBundleReplayCacheTest {
    /** A monotonic clock reading; only differences between readings mean anything. */
    private static final long NOW = 1_000_000_000L;

    private static final long MEMORY = REPLAY_MEMORY_DURATION.toNanos();
    private static final Bytes DIGEST = digest(0);

    private final ClprBundleReplayCache subject = new ClprBundleReplayCache();

    @Test
    void theFirstCallerClaimsTheVerificationAndLaterCallersReuseIt() {
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();

        // While the claim is open, the answer to reuse is true: the exchange is not failed for bytes being verified.
        final var whileVerifying = subject.getOrClaimVerification(DIGEST, NOW + 1_000_000_000L);
        assertThat(whileVerifying).isNotNull();
        assertThat(whileVerifying.outcome()).isTrue();
        assertThat(whileVerifying.until()).isEqualTo(NOW + MEMORY);
    }

    @Test
    void aRememberedAnswerIsReusedUntilItExpires() {
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();
        subject.remember(DIGEST, false, NOW);

        final var beforeExpiry = subject.getOrClaimVerification(DIGEST, NOW + MEMORY - 1);
        assertThat(beforeExpiry).isNotNull();
        assertThat(beforeExpiry.outcome()).isFalse();

        // At expiry, the next caller claims the bytes again.
        assertThat(subject.getOrClaimVerification(DIGEST, NOW + MEMORY)).isNull();
    }

    @Test
    void anAnswerIsRememberedFromTheGivenTime() {
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();
        final long since = NOW + 5_000_000_000L;
        subject.remember(DIGEST, true, since);

        final var remembered = subject.getOrClaimVerification(DIGEST, NOW + MEMORY);
        assertThat(remembered).isNotNull();
        assertThat(remembered.until()).isEqualTo(since + MEMORY);
    }

    @Test
    void aForgottenDigestIsClaimedAgain() {
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();
        subject.forget(DIGEST);

        assertThat(subject.size()).isZero();
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();
    }

    @Test
    void aClaimThatIsNeverEndedExpiresLikeAnAnswer() {
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();

        assertThat(subject.getOrClaimVerification(DIGEST, NOW + MEMORY)).isNull();
        assertThat(subject.size()).isOne();
    }

    @Test
    void anAnswerIsReusedAcrossTheClocksOverflowUntilItExpires() {
        // A monotonic clock may start anywhere, so its readings can pass Long.MAX_VALUE and wrap around.
        final long nearOverflow = Long.MAX_VALUE - MEMORY / 2;
        assertThat(subject.getOrClaimVerification(DIGEST, nearOverflow)).isNull();
        subject.remember(DIGEST, false, nearOverflow);

        // The answer's expiry has wrapped around, while the clock has not yet
        final var beforeWrap = subject.getOrClaimVerification(DIGEST, nearOverflow + 1);
        assertThat(beforeWrap).isNotNull();
        assertThat(beforeWrap.outcome()).isFalse();
        final var afterWrap = subject.getOrClaimVerification(DIGEST, nearOverflow + MEMORY - 1);
        assertThat(afterWrap).isNotNull();
        assertThat(afterWrap.outcome()).isFalse();
        assertThat(subject.getOrClaimVerification(DIGEST, nearOverflow + MEMORY))
                .isNull();
    }

    @Test
    void digestsAreTrackedApart() {
        final var other = digest(1);
        assertThat(subject.getOrClaimVerification(DIGEST, NOW)).isNull();
        subject.remember(DIGEST, false, NOW);

        assertThat(subject.getOrClaimVerification(other, NOW)).isNull();
        subject.forget(other);

        final var kept = subject.getOrClaimVerification(DIGEST, NOW);
        assertThat(kept).isNotNull();
        assertThat(kept.outcome()).isFalse();
    }

    @Test
    void dropsTheLeastRecentlyUsedDigestBeyondTheLimit() {
        for (int i = 0; i < MAX_TRACKED_BUNDLE_HASHES; i++) {
            assertThat(subject.getOrClaimVerification(digest(i), NOW)).isNull();
        }
        // A lookup makes the first digest the most recently used, so the second is dropped instead.
        assertThat(subject.getOrClaimVerification(digest(0), NOW)).isNotNull();

        assertThat(subject.getOrClaimVerification(digest(MAX_TRACKED_BUNDLE_HASHES), NOW))
                .isNull();

        assertThat(subject.size()).isEqualTo(MAX_TRACKED_BUNDLE_HASHES);
        assertThat(subject.getOrClaimVerification(digest(0), NOW)).isNotNull();
        assertThat(subject.getOrClaimVerification(digest(1), NOW)).isNull();
    }

    @Test
    void onlyOneOfManyConcurrentCallersWithTheSameBytesClaimsTheVerification() throws Exception {
        final int callers = 8;
        final var start = new CountDownLatch(1);
        final var executor = Executors.newFixedThreadPool(callers);
        try {
            final var results = new ArrayList<Future<ClprBundleReplayCache.Recent>>();
            for (int i = 0; i < callers; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return subject.getOrClaimVerification(DIGEST, NOW);
                }));
            }
            start.countDown();
            int claims = 0;
            for (final var result : results) {
                if (result.get(10, TimeUnit.SECONDS) == null) {
                    claims++;
                }
            }
            assertThat(claims).isOne();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void theDigestIsTheSha256OfTheChannelIdThenThePayload() throws Exception {
        final var channelId = Bytes.wrap(new byte[] {1, 2});
        final var bundle = Bytes.wrap(new byte[] {3, 4, 5});
        final var expected = MessageDigest.getInstance("SHA-256").digest(new byte[] {1, 2, 3, 4, 5});

        assertThat(ClprBundleReplayCache.digestOf(payload(channelId, bundle))).isEqualTo(Bytes.wrap(expected));
    }

    @Test
    void theSamePayloadOnAnotherChannelHasAnotherDigest() {
        final var bundle = Bytes.wrap(new byte[] {3, 4, 5});

        assertThat(ClprBundleReplayCache.digestOf(payload(Bytes.wrap(new byte[] {1}), bundle)))
                .isNotEqualTo(ClprBundleReplayCache.digestOf(payload(Bytes.wrap(new byte[] {2}), bundle)));
    }

    private static ClprSyncPayload payload(final Bytes channelId, final Bytes bundle) {
        return ClprSyncPayload.newBuilder()
                .channelId(channelId)
                .bundlePayload(bundle)
                .build();
    }

    private static Bytes digest(final int n) {
        final var bytes = new byte[32];
        bytes[28] = (byte) (n >>> 24);
        bytes[29] = (byte) (n >>> 16);
        bytes[30] = (byte) (n >>> 8);
        bytes[31] = (byte) n;
        return Bytes.wrap(bytes);
    }
}
