// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * A workflow for processing CLPR endpoint-to-endpoint sync requests.
 * <p>
 * Unlike {@link com.hedera.node.app.workflows.ingest.IngestWorkflow} (which submits transactions
 * for consensus) or {@link com.hedera.node.app.workflows.query.QueryWorkflow} (which reads state
 * to answer queries), this workflow handles peer-to-peer sync calls from other ledgers' CLPR
 * endpoints. It reads from the latest immutable state to construct proof-backed response payloads
 * and asynchronously submits received bundles as transactions.
 */
public interface ClprSyncWorkflow {

    /**
     * Opens a server-side session for one inbound streaming {@code sync} call that {@link ClprInboundSyncLimits}
     * admitted. A stream is a multi-message exchange with state that lives across messages, so the transport gets a
     * fresh session object per stream to drive rather than a method to call. The session charges its costly work,
     * verifying the peer's bundles locally and building this side's bundles, to {@code permit}.
     *
     * @param correlationId an id identifying the owning call, used on logs to tie lines of the same stream together
     * @param permit the stream's admission, which its work is charged to
     * @return a new session, scoped to a single stream
     */
    @NonNull
    ClprStreamingSyncSession openStreamingSync(
            @NonNull String correlationId, @NonNull ClprInboundSyncLimits.Permit permit);
}
