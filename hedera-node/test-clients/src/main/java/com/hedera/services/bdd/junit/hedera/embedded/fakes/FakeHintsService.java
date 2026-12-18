// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.embedded.fakes;

import com.hedera.hapi.node.state.hints.CRSState;
import com.hedera.hapi.node.state.hints.HintsConstruction;
import com.hedera.hapi.node.state.history.HistoryProofConstruction;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.KeyProvenanceSigner;
import com.hedera.node.app.hints.ReadableHintsStore;
import com.hedera.node.app.hints.WritableHintsStore;
import com.hedera.node.app.hints.handlers.HintsHandlers;
import com.hedera.node.app.hints.impl.BlockHashSigning;
import com.hedera.node.app.hints.impl.HintsLibraryImpl;
import com.hedera.node.app.hints.impl.HintsServiceImpl;
import com.hedera.node.app.hints.impl.OnHintsFinished;
import com.hedera.node.app.hints.impl.RsaContext;
import com.hedera.node.app.service.roster.impl.ActiveRosters;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.tss.TssSubmissions;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.internal.network.Network;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.lifecycle.SchemaRegistry;
import com.swirlds.state.spi.WritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import org.hiero.consensus.fakes.noop.NoOpMetrics;

public class FakeHintsService implements HintsService {
    private final HintsService delegate;
    private final Queue<Runnable> pendingHintsSubmissions = new ArrayDeque<>();

    public FakeHintsService(
            @NonNull final AppContext appContext,
            @NonNull final Configuration bootstrapConfig,
            @NonNull final RsaContext rsaContext,
            @NonNull final ConcurrentMap<Bytes, BlockHashSigning> rsaSignings,
            @NonNull final Supplier<Network> genesisNetworkSupplier) {
        delegate = new HintsServiceImpl(
                new NoOpMetrics(),
                pendingHintsSubmissions::offer,
                appContext,
                new HintsLibraryImpl(),
                bootstrapConfig.getConfigData(BlockStreamConfig.class).blockPeriod(),
                rsaContext,
                rsaSignings,
                genesisNetworkSupplier);
    }

    @Override
    public @Nullable KeyProvenanceSigner keyProvenanceFor(@NonNull final ReadableHintsStore hintsStore) {
        return delegate.keyProvenanceFor(hintsStore);
    }

    @Override
    public @NonNull Bytes activeVerificationKeyOrThrow() {
        return delegate.activeVerificationKeyOrThrow();
    }

    @Override
    public void onFinishedConstruction(@Nullable final OnHintsFinished cb) {
        delegate.onFinishedConstruction(cb);
    }

    @Override
    public boolean isReady() {
        return delegate.isReady();
    }

    @Override
    public @NonNull SigningResult sign(@NonNull final Bytes blockHash) {
        return delegate.sign(blockHash);
    }

    @Override
    public void onBlockStarted(final long blockNumber) {
        delegate.onBlockStarted(blockNumber);
    }

    @Override
    public @NonNull TssSubmissions submissions() {
        return delegate.submissions();
    }

    @Override
    public HintsHandlers handlers() {
        return delegate.handlers();
    }

    @Override
    public void cancelSignings() {
        delegate.cancelSignings();
    }

    @Override
    public void releaseHeldSignatures(@NonNull final BlockHashSigner.HoldRelease reason) {
        delegate.releaseHeldSignatures(reason);
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    @Override
    public boolean handoff(
            @NonNull final WritableHintsStore hintsStore,
            @NonNull final Roster previousRoster,
            @NonNull final Roster adoptedRoster,
            @NonNull final Bytes adoptedRosterHash,
            @NonNull final HistoryProofConstruction historyConstruction) {
        return delegate.handoff(hintsStore, previousRoster, adoptedRoster, adoptedRosterHash, historyConstruction);
    }

    @Override
    public void reconcile(
            @NonNull final ActiveRosters activeRosters,
            @NonNull final WritableHintsStore hintsStore,
            @NonNull final Instant now,
            @NonNull final TssConfig tssConfig,
            final boolean currentPlatformStatus) {
        delegate.reconcile(activeRosters, hintsStore, now, tssConfig, currentPlatformStatus);
    }

    @Override
    public void reconcile(
            @NonNull final ActiveRosters activeRosters,
            @NonNull final WritableHintsStore hintsStore,
            @NonNull final Instant now,
            @NonNull final Instant crsWorkTime,
            @NonNull final TssConfig tssConfig,
            final boolean isActive) {
        delegate.reconcile(activeRosters, hintsStore, now, crsWorkTime, tssConfig, isActive);
    }

    @Override
    public void reconcile(
            @NonNull final ActiveRosters activeRosters,
            @NonNull final WritableHintsStore hintsStore,
            @NonNull final Instant now,
            @NonNull final Instant crsWorkTime,
            @NonNull final TssConfig tssConfig,
            final boolean isActive,
            @Nullable final HistoryProofConstruction activeHistoryConstruction) {
        delegate.reconcile(activeRosters, hintsStore, now, crsWorkTime, tssConfig, isActive, activeHistoryConstruction);
    }

    @Override
    public void activateSigning(
            @NonNull final ReadableHintsStore hintsStore,
            @NonNull final TssConfig tssConfig,
            @Nullable final HistoryProofConstruction activeHistoryConstruction) {
        delegate.activateSigning(hintsStore, tssConfig, activeHistoryConstruction);
    }

    @Override
    public boolean doGenesisSetup(
            @NonNull final WritableStates writableStates,
            @NonNull final Configuration configuration,
            final int networkSize) {
        return delegate.doGenesisSetup(writableStates, configuration, networkSize);
    }

    @Override
    public void registerSchemas(@NonNull final SchemaRegistry registry) {
        delegate.registerSchemas(registry);
    }

    @Override
    public @Nullable HintsConstruction activeConstruction() {
        return delegate.activeConstruction();
    }

    @Override
    public boolean requiresHistoryWeights() {
        return delegate.requiresHistoryWeights();
    }

    @Override
    public void setActiveConstruction(
            @NonNull final HintsConstruction construction,
            @NonNull final CRSState crsState,
            @NonNull final HistoryProofConstruction historyConstruction) {
        delegate.setActiveConstruction(construction, crsState, historyConstruction);
    }
}
