// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr;

import com.hedera.node.app.Hedera;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.consensus.fakes.noop.NoOpMetrics;

/**
 * Admits a test's CLPR sync stream the way an embedded node's gRPC server admits a peer's stream.
 *
 * <p>The server admits each inbound stream through {@link ClprInboundSyncLimits} and opens its session with the
 * stream's permit, which budgets the session's bundle builds and verification. Tests that open a session directly
 * skip the server, so they admit the stream through limits of their own, built from the node's configuration.
 */
final class ClprTestPermits {
    private ClprTestPermits() {}

    /**
     * Admits one stream as a loopback peer, which only the node-wide limits apply to.
     *
     * @param hedera the embedded node whose configuration sets the limits
     * @return the stream's permit
     */
    static @NonNull ClprInboundSyncLimits.Permit admit(@NonNull final Hedera hedera) {
        final var limits = new ClprInboundSyncLimits(hedera.configProvider(), new NoOpMetrics());
        if (limits.tryAdmit(null) instanceof ClprInboundSyncLimits.Admitted admitted) {
            return admitted.permit();
        }
        throw new IllegalStateException("CLPR inbound sync limits refused a test stream");
    }
}
