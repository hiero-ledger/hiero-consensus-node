// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.embedded.fakes;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.app.tss.TssBlockHashSigner;
import com.hedera.node.config.ConfigProvider;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.concurrent.CompletableFuture;

/**
 * A {@link BlockHashSigner} that can start ignoring requests for ledger signatures when requested.
 */
public class LapsingBlockHashSigner implements BlockHashSigner {
    private final BlockHashSigner delegate;

    private boolean ignoreRequests = false;

    public LapsingBlockHashSigner(
            @NonNull final HintsService hintsService,
            @NonNull final HistoryService historyService,
            @NonNull final ConfigProvider configProvider) {
        requireNonNull(hintsService);
        requireNonNull(historyService);
        requireNonNull(configProvider);
        this.delegate = new TssBlockHashSigner(hintsService, historyService, configProvider);
    }

    public LapsingBlockHashSigner(@NonNull final BlockHashSigner delegate) {
        this.delegate = requireNonNull(delegate);
    }

    /**
     * When called, will start ignoring any requests for ledger signatures.
     */
    public void startIgnoringRequests() {
        ignoreRequests = true;
    }

    /**
     * When called, will stop ignoring any requests for ledger signatures.
     */
    public void stopIgnoringRequests() {
        ignoreRequests = false;
    }

    @Override
    public boolean isReady() {
        return delegate.isReady();
    }

    @Override
    public void onBlockStarted(final long blockNumber) {
        delegate.onBlockStarted(blockNumber);
    }

    @Override
    public void releaseHeldSignatures(@NonNull final HoldRelease reason) {
        delegate.releaseHeldSignatures(reason);
    }

    @Override
    public void publishKeyWitness(@NonNull final Bytes verificationKey, @NonNull final HintsKeyWitness witness) {
        // A completed signing attempt remains publishable even after new signing requests are paused.
        delegate.publishKeyWitness(verificationKey, witness);
    }

    @Override
    public Attempt sign(@NonNull final Bytes blockHash, @NonNull final Request request) {
        return ignoreRequests ? new Attempt(null, null, new CompletableFuture<>()) : delegate.sign(blockHash, request);
    }
}
