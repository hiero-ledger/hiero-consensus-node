// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints.impl;

import static com.hedera.hapi.node.state.hints.CRSStage.COMPLETED;
import static com.hedera.hapi.util.HapiUtils.asTimestamp;
import static com.hedera.node.app.hints.HintsService.partySizeForRosterNodeCount;
import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.hints.CRSState;
import com.hedera.hapi.node.state.hints.HintsConstruction;
import com.hedera.hapi.node.state.hints.HintsKeySet;
import com.hedera.hapi.node.state.hints.HintsPartyId;
import com.hedera.hapi.node.state.hints.HintsScheme;
import com.hedera.hapi.node.state.hints.NodePartyId;
import com.hedera.hapi.node.state.hints.PreprocessedKeys;
import com.hedera.hapi.node.state.history.HistoryProofConstruction;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.WritableHintsStore;
import com.hedera.node.app.hints.handlers.HintsHandlers;
import com.hedera.node.app.hints.schemas.V059HintsSchema;
import com.hedera.node.app.hints.schemas.V060HintsSchema;
import com.hedera.node.app.hints.schemas.V073HintsSchema;
import com.hedera.node.app.hints.schemas.V079HintsSchema;
import com.hedera.node.app.service.roster.impl.ActiveRosters;
import com.hedera.node.app.service.roster.impl.RosterTransitionWeights;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.node.internal.network.Network;
import com.hedera.node.internal.network.NodeTssMetadata;
import com.hedera.node.internal.network.TssMetadata;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.lifecycle.Schema;
import com.swirlds.state.lifecycle.SchemaRegistry;
import com.swirlds.state.spi.WritableKVState;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HintsServiceImplTest {
    private static final Instant CONSENSUS_NOW = Instant.ofEpochSecond(1_234_567L, 890);

    @Mock
    private TssConfig tssConfig;

    @Mock
    private ActiveRosters activeRosters;

    @Mock
    private SchemaRegistry schemaRegistry;

    @Mock
    private WritableHintsStore hintsStore;

    @Mock
    private NodeInfo nodeInfo;

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private HintsServiceComponent component;

    @Mock
    private HintsContext context;

    @Mock
    private HintsControllers controllers;

    @Mock
    private HintsController controller;

    @Mock
    private HintsLibrary library;

    @Mock
    private HintsSubmissions submissions;

    @Mock
    private HintsKeyAccessor keyAccessor;

    @Mock
    private HintsHandlers handlers;

    @Mock
    private HintsContext.Signing signing;

    @Mock
    private OnHintsFinished callback;

    @Mock
    private WritableStates writableStates;

    @Mock
    private WritableSingletonState<HintsConstruction> activeConstructionState;

    @Mock
    private WritableSingletonState<HintsConstruction> nextConstructionState;

    @Mock
    private WritableSingletonState<CRSState> crsState;

    @Mock
    private WritableSingletonState<CRSState> nextCrsState;

    @Mock
    private RosterTransitionWeights transitionWeights;

    @Mock
    private WritableKVState<HintsPartyId, HintsKeySet> hintsKeys;

    @Mock
    private Configuration configuration;

    private HintsServiceImpl subject;

    @BeforeEach
    void setUp() {
        subject = new HintsServiceImpl(component, library);
        lenient().when(component.signingContext()).thenReturn(context);
        lenient().when(context.requiresHistory()).thenReturn(true);
        lenient().when(tssConfig.historyEnabled()).thenReturn(true);
        lenient().when(hintsStore.getCrsState()).thenReturn(CRSState.DEFAULT);
        lenient().when(activeRosters.targetRoster()).thenReturn(Roster.DEFAULT);
        lenient()
                .when(writableStates.<CRSState>getSingleton(V079HintsSchema.NEXT_CRS_STATE_ID))
                .thenReturn(nextCrsState);
    }

    @Test
    void metadataAsExpected() {
        assertEquals(HintsService.NAME, subject.getServiceName());
        assertEquals(HintsService.MIGRATION_ORDER, subject.migrationOrder());
    }

    @Test
    void stopsControllersAndClearsSigningGenerationsWhenAsked() {
        final var signings = new ConcurrentHashMap<SigningAttemptId, HintsContext.Signing>();
        signings.put(new SigningAttemptId(Bytes.wrap("block-hash"), 123L), signing);
        given(component.controllers()).willReturn(controllers);
        given(component.signingContext()).willReturn(context);
        given(component.signings()).willReturn(signings);

        subject.stop();

        verify(controllers).stop();
        verify(signing).cancel();
        assertTrue(signings.isEmpty());
        verify(context).clear();
    }

    @Test
    void cancelSigningsCancelsAndRemovesAllInProgressSignings() {
        final var signings = new ConcurrentHashMap<SigningAttemptId, HintsContext.Signing>();
        signings.put(new SigningAttemptId(Bytes.wrap("block-hash"), 123L), signing);
        given(component.signings()).willReturn(signings);

        subject.cancelSignings();

        verify(signing).cancel();
        assertTrue(signings.isEmpty());
        verify(component, never()).signingContext();
    }

    @Test
    void releasesHeldSignaturesThroughTheSigningContext() {
        given(component.signingContext()).willReturn(context);

        subject.releaseHeldSignatures(BlockHashSigner.HoldRelease.PROOF_BACKLOG);

        verify(context).releaseHeldSignatures(BlockHashSigner.HoldRelease.PROOF_BACKLOG);
    }

    @Test
    void handoffIsNoop() {
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.HANDOFF);
        given(component.controllers()).willReturn(controllers);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        verify(controllers).stop();
        verify(hintsStore).abandonNextConstruction();
    }

    @Test
    void delegatesActiveConstruction() {
        given(context.activeConstruction()).willReturn(HintsConstruction.DEFAULT);
        given(component.signingContext()).willReturn(context);

        assertSame(HintsConstruction.DEFAULT, subject.activeConstruction());
    }

    @Test
    void noProvenanceSignerBeforePersistedActiveSchemeCompletes() {
        given(hintsStore.getActiveConstruction()).willReturn(HintsConstruction.DEFAULT);

        assertNull(subject.keyProvenanceFor(hintsStore));

        verifyNoInteractions(component, context, library, keyAccessor);
    }

    @Test
    void provenanceSignerCapturesPersistedActiveSchemeWithoutConsultingSigningContext() {
        final var vk = Bytes.wrap(new byte[HintsLibraryImpl.VK_LENGTH]);
        final var active = HintsConstruction.newBuilder()
                .constructionId(7)
                .crsId(3)
                .numParties(4)
                .hintsScheme(HintsScheme.newBuilder()
                        .preprocessedKeys(new PreprocessedKeys(Bytes.wrap("aggregation key"), vk))
                        .nodePartyIds(new NodePartyId(10, 1, 1)))
                .build();
        final var crs = CRSState.newBuilder()
                .ceremonyId(3)
                .numParties(4)
                .stage(COMPLETED)
                .crs(Bytes.wrap(new byte[304 + 4 * 288]))
                .build();
        given(hintsStore.getActiveConstruction()).willReturn(active);
        given(hintsStore.getCrsStateFor(active)).willReturn(crs);
        given(component.keyAccessor()).willReturn(keyAccessor);

        final var signer = subject.keyProvenanceFor(hintsStore);

        assertEquals(7, signer.constructionId());
        assertEquals(vk, signer.verificationKey());
        verify(component, never()).signingContext();
        verifyNoInteractions(context, library, keyAccessor);
    }

    @Test
    void forwardsFinishedConstructionCallbackWhenRegistered() {
        final var construction = HintsConstruction.DEFAULT;
        subject.onFinishedConstruction(callback);

        subject.accept(hintsStore, construction, context);

        verify(callback).accept(hintsStore, construction, context);
    }

    @Test
    void ignoresFinishedConstructionWhenNoCallbackRegistered() {
        subject.accept(hintsStore, HintsConstruction.DEFAULT, context);

        verifyNoInteractions(callback);
    }

    @Test
    void delegatesReadinessAndVerificationKeys() {
        given(component.signingContext()).willReturn(context);
        given(context.isReady()).willReturn(true);
        given(context.verificationKeyOrThrow()).willReturn(Bytes.EMPTY);

        assertTrue(subject.isReady());
        assertThat(subject.verificationKey()).isSameAs(Bytes.EMPTY);
        assertThat(subject.activeVerificationKeyOrThrow()).isSameAs(Bytes.EMPTY);
    }

    @Test
    void signThrowsIfContextNotReady() {
        given(component.signingContext()).willReturn(context);
        given(context.isReady()).willReturn(false);

        assertThrows(IllegalStateException.class, () -> subject.sign(Bytes.EMPTY));

        verify(component, never()).submissions();
    }

    @Test
    void signCreatesSigningSubmitsPartialSignatureAndRemovesFromMapOnCompletion() {
        final var blockHash = Bytes.wrap("block-hash".getBytes());
        final var attemptId = new SigningAttemptId(blockHash, 123L);
        final var signings = new ConcurrentHashMap<SigningAttemptId, HintsContext.Signing>();
        given(component.signingContext()).willReturn(context);
        given(context.isReady()).willReturn(true);
        given(component.signings()).willReturn(signings);
        given(component.submissions()).willReturn(submissions);
        final var submissionFuture = CompletableFuture.<Void>completedFuture(null);
        given(context.constructionIdOrThrow()).willReturn(123L);
        given(signing.constructionId()).willReturn(123L);
        given(submissions.submitPartialSignature(eq(123L), eq(blockHash), any(Runnable.class)))
                .willReturn(submissionFuture);
        given(context.newSigningForActiveConstruction(eq(blockHash), any())).willReturn(signing);

        final var returned = subject.sign(blockHash);

        assertSame(signing, returned.signing());
        assertSame(submissionFuture, returned.submissionFuture());
        assertSame(signing, signings.get(attemptId));
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<Consumer<HintsContext.Signing>> onCompletion = ArgumentCaptor.forClass(Consumer.class);
        verify(context).newSigningForActiveConstruction(eq(blockHash), onCompletion.capture());
        final var onSubmitted = ArgumentCaptor.forClass(Runnable.class);
        verify(submissions).submitPartialSignature(eq(123L), eq(blockHash), onSubmitted.capture());
        verify(signing, never()).markLocalSubmission();
        onSubmitted.getValue().run();
        verify(signing).markLocalSubmission();

        verify(signing).markLocalBlock();
        onCompletion.getValue().accept(signing);

        assertFalse(signings.containsKey(attemptId));
    }

    @Test
    void signReusesExistingSigningForSameBlockHash() {
        final var blockHash = Bytes.wrap("same-hash".getBytes());
        final var signings = new ConcurrentHashMap<SigningAttemptId, HintsContext.Signing>();
        signings.put(new SigningAttemptId(blockHash, 123L), signing);
        given(component.signingContext()).willReturn(context);
        given(context.isReady()).willReturn(true);
        given(component.signings()).willReturn(signings);
        given(component.submissions()).willReturn(submissions);
        final var submissionFuture = CompletableFuture.<Void>completedFuture(null);
        given(context.constructionIdOrThrow()).willReturn(123L);
        given(signing.constructionId()).willReturn(123L);
        given(submissions.submitPartialSignature(eq(123L), eq(blockHash), any(Runnable.class)))
                .willReturn(submissionFuture);

        final var returned = subject.sign(blockHash);

        assertSame(signing, returned.signing());
        assertSame(submissionFuture, returned.submissionFuture());
        verify(context, never()).newSigningForActiveConstruction(any(), any());
        verify(submissions).submitPartialSignature(eq(123L), eq(blockHash), any(Runnable.class));
    }

    @Test
    void signDoesNotReuseExistingSigningOpenedUnderAnotherConstruction() {
        final var blockHash = Bytes.wrap("same-hash".getBytes());
        final var signings = new ConcurrentHashMap<SigningAttemptId, HintsContext.Signing>();
        final var peerOpenedSigning = mock(HintsContext.Signing.class);
        signings.put(new SigningAttemptId(blockHash, 122L), peerOpenedSigning);
        given(component.signingContext()).willReturn(context);
        given(context.isReady()).willReturn(true);
        given(component.signings()).willReturn(signings);
        given(component.submissions()).willReturn(submissions);
        final var submissionFuture = CompletableFuture.<Void>completedFuture(null);
        given(context.constructionIdOrThrow()).willReturn(123L);
        given(signing.constructionId()).willReturn(123L);
        given(submissions.submitPartialSignature(eq(123L), eq(blockHash), any(Runnable.class)))
                .willReturn(submissionFuture);
        given(context.newSigningForActiveConstruction(eq(blockHash), any())).willReturn(signing);

        final var returned = subject.sign(blockHash);

        assertSame(signing, returned.signing());
        assertSame(signing, signings.get(new SigningAttemptId(blockHash, 123L)));
        assertSame(peerOpenedSigning, signings.get(new SigningAttemptId(blockHash, 122L)));
        verifyNoInteractions(peerOpenedSigning);
        verify(submissions).submitPartialSignature(eq(123L), eq(blockHash), any(Runnable.class));
        verify(submissions, never()).submitPartialSignature(eq(122L), any(), any());
    }

    @Test
    void doesNothingAtBootstrapIfTheConstructionIsComplete() {
        given(component.controllers()).willReturn(controllers);
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.BOOTSTRAP);
        final var construction =
                HintsConstruction.newBuilder().hintsScheme(HintsScheme.DEFAULT).build();
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(construction);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        verify(controllers).stop();
    }

    @Test
    void usesControllerIfTheConstructionIsIncompleteDuringTransition() {
        given(activeRosters.targetRoster()).willReturn(Roster.DEFAULT);
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.TRANSITION);
        final var construction = HintsConstruction.newBuilder()
                .crsId(1)
                .numParties(8)
                .gracePeriodEndTime(asTimestamp(CONSENSUS_NOW.plusSeconds(1)))
                .build();
        given(hintsStore.getCrsStateFor(construction))
                .willReturn(CRSState.newBuilder().stage(COMPLETED).build());
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(construction);
        given(component.controllers()).willReturn(controllers);
        given(hintsStore.getActiveConstruction()).willReturn(HintsConstruction.DEFAULT);
        given(controllers.getOrCreateFor(activeRosters, construction, hintsStore, HintsConstruction.DEFAULT, null))
                .willReturn(controller);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        verify(controller).advanceConstruction(CONSENSUS_NOW, hintsStore, true);
    }

    private static HintsConstruction signingConstruction() {
        return HintsConstruction.newBuilder()
                .targetRosterHash(Bytes.wrap("signing generation"))
                .constructionId(123L)
                .crsId(1)
                .numParties(8)
                .hintsScheme(new HintsScheme(
                        new PreprocessedKeys(Bytes.wrap("aggregation"), Bytes.wrap("verification")),
                        List.of(new NodePartyId(0, 1, 1))))
                .build();
    }

    @Test
    void rejectsMismatchedHistoryBeforePromotingTheHintsStore() {
        final var candidate = signingConstruction();
        final var history = HintsGenerationTestUtils.historyFor(candidate)
                .copyBuilder()
                .targetRosterHash(Bytes.wrap("a different generation"))
                .build();
        given(hintsStore.getNextConstruction()).willReturn(candidate);

        assertThrows(
                IllegalArgumentException.class,
                () -> subject.handoff(hintsStore, Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY, history));

        verify(hintsStore, never()).handoff(any(), any(), any());
        verify(context, never()).setConstruction(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,true"})
    void compatibilityServiceOverloadsActivateAndHandOffWithoutHistory(
            final boolean historyEnabled, final boolean forceMockSignatures) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("tss.historyEnabled", historyEnabled)
                .withValue("tss.forceMockSignatures", forceMockSignatures)
                .getOrCreateConfig();
        given(context.requiresHistory())
                .willReturn(HintsGenerationWeights.requiresHistory(config.getConfigData(TssConfig.class)));
        final var construction = signingConstruction();
        final var weights = HintsGenerationWeights.forScheme(construction);
        assertFalse(subject.requiresHistoryWeights());

        subject.setActiveConstruction(construction, CRSState.DEFAULT);
        given(hintsStore.getActiveConstruction()).willReturn(construction);
        given(hintsStore.getCrsStateFor(construction)).willReturn(CRSState.DEFAULT);
        given(hintsStore.handoff(Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY)).willReturn(true);

        assertTrue(subject.handoff(hintsStore, Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY));

        verify(context, times(2)).setConstruction(construction, CRSState.DEFAULT, weights);
    }

    @Test
    void compatibilityHandoffWithNoCandidateRetainsLegacyNoOp() {
        given(context.requiresHistory()).willReturn(false);

        assertFalse(subject.handoff(hintsStore, Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY));

        verify(hintsStore, never()).getNextConstruction();
        verify(context, never()).setConstruction(any(), any(), any());
    }

    @Test
    void strictServiceOverloadsRejectMissingHistoryBeforeActivationOrMutation() {
        final var construction = signingConstruction();
        assertTrue(subject.requiresHistoryWeights());
        assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> subject.setActiveConstruction(construction, CRSState.DEFAULT));
        given(hintsStore.getNextConstruction()).willReturn(construction);
        assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> subject.handoff(hintsStore, Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY));
        verify(hintsStore, never()).handoff(any(), any(), any());
        verify(context, never()).setConstruction(any(), any(), any());
    }

    @Test
    void equalReparsedRecordsInstallSigningGenerationOnlyOnce() throws Exception {
        final var construction = signingConstruction();
        final var history = HintsGenerationTestUtils.historyFor(construction);
        final var crs = CRSState.newBuilder()
                .ceremonyId(1L)
                .numParties(8)
                .stage(COMPLETED)
                .crs(Bytes.wrap("persisted CRS"))
                .build();
        final var firstConstruction =
                HintsConstruction.PROTOBUF.parse(HintsConstruction.PROTOBUF.toBytes(construction));
        final var secondConstruction =
                HintsConstruction.PROTOBUF.parse(HintsConstruction.PROTOBUF.toBytes(construction));
        final var firstCrs = CRSState.PROTOBUF.parse(CRSState.PROTOBUF.toBytes(crs));
        final var secondCrs = CRSState.PROTOBUF.parse(CRSState.PROTOBUF.toBytes(crs));
        final var firstHistory =
                HistoryProofConstruction.PROTOBUF.parse(HistoryProofConstruction.PROTOBUF.toBytes(history));
        final var secondHistory =
                HistoryProofConstruction.PROTOBUF.parse(HistoryProofConstruction.PROTOBUF.toBytes(history));
        assertNotSame(firstConstruction, secondConstruction);
        assertNotSame(firstCrs, secondCrs);
        assertNotSame(firstHistory, secondHistory);
        assertEquals(firstConstruction, secondConstruction);
        assertEquals(firstCrs, secondCrs);
        assertEquals(firstHistory, secondHistory);
        given(hintsStore.getActiveConstruction()).willReturn(firstConstruction, secondConstruction);
        given(hintsStore.getCrsStateFor(construction)).willReturn(firstCrs, secondCrs);
        given(context.isReady()).willReturn(true);
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.HANDOFF);
        given(component.controllers()).willReturn(controllers);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, CONSENSUS_NOW, tssConfig, true, firstHistory);
        subject.reconcile(
                activeRosters,
                hintsStore,
                CONSENSUS_NOW.plusSeconds(1),
                CONSENSUS_NOW.plusSeconds(1),
                tssConfig,
                true,
                secondHistory);

        verify(context).setConstruction(construction, crs, HintsGenerationWeights.from(construction, history));
        final var differentHistory = history.copyBuilder()
                .targetRosterHash(Bytes.wrap("different generation"))
                .build();
        final var reparsedDifferentHistory =
                HistoryProofConstruction.PROTOBUF.parse(HistoryProofConstruction.PROTOBUF.toBytes(differentHistory));
        assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> subject.reconcile(
                        activeRosters,
                        hintsStore,
                        CONSENSUS_NOW.plusSeconds(2),
                        CONSENSUS_NOW.plusSeconds(2),
                        tssConfig,
                        true,
                        reparsedDifferentHistory));
        verify(context).setConstruction(construction, crs, HintsGenerationWeights.from(construction, history));
    }

    @Test
    void signingInstallRejectionStopsPreprocessingAndPreservesTheInstalledSigningGeneration() {
        final var active = signingConstruction();
        final var history = HintsGenerationTestUtils.historyFor(active);
        final var crs = CRSState.newBuilder()
                .ceremonyId(1)
                .numParties(8)
                .stage(COMPLETED)
                .crs(Bytes.wrap("active CRS"))
                .build();
        given(component.controllers()).willReturn(controllers);
        given(hintsStore.getActiveConstruction()).willReturn(active);
        given(hintsStore.getCrsStateFor(active)).willReturn(crs);
        given(context.isReady()).willReturn(true);
        subject.setActiveConstruction(active, crs, history);
        final var invalid = history.copyBuilder()
                .targetRosterHash(Bytes.wrap("other generation"))
                .build();

        assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> subject.reconcile(
                        activeRosters, hintsStore, CONSENSUS_NOW, CONSENSUS_NOW, tssConfig, true, invalid));

        verify(controllers).stop();
        verify(controllers, never()).getOrCreateFor(any(), any(), any(), any(), any());
        verify(context, never()).clear();
        verify(context).setConstruction(active, crs, HintsGenerationWeights.from(active, history));
        assertTrue(subject.isReady());

        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.HANDOFF);
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, CONSENSUS_NOW, tssConfig, true, history);
        // Recovery reuses the still-installed signing material, retaining already-open signing attempts.
        verify(context).setConstruction(active, crs, HintsGenerationWeights.from(active, history));
        verify(context, never()).clear();
    }

    @Test
    void sourceResolutionRejectionStopsPreprocessingAndValidRecoveryCanAdvanceAgain() {
        final var active = signingConstruction();
        final var history = HintsGenerationTestUtils.historyFor(active);
        final var missingSnapshot = history.copyBuilder()
                .targetProof(history.targetProofOrThrow()
                        .copyBuilder()
                        .targetNodeWeights(List.of())
                        .build())
                .build();
        final var failure = assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> HintsGenerationWeights.from(active, missingSnapshot));
        final var next = HintsConstruction.newBuilder()
                .constructionId(124)
                .crsId(1)
                .numParties(8)
                .preprocessingStartTime(asTimestamp(CONSENSUS_NOW))
                .build();
        final var crs = CRSState.newBuilder()
                .ceremonyId(1)
                .numParties(8)
                .stage(COMPLETED)
                .crs(Bytes.wrap("active CRS"))
                .build();
        given(component.controllers()).willReturn(controllers);
        given(hintsStore.getActiveConstruction()).willReturn(active);
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.TRANSITION);
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(next);
        given(hintsStore.getCrsState()).willReturn(crs);
        given(hintsStore.getCrsStateFor(next)).willReturn(crs);
        given(controllers.getOrCreateFor(activeRosters, next, hintsStore, active, missingSnapshot))
                .willThrow(failure);

        assertSame(
                failure,
                assertThrows(
                        HintsGenerationWeights.InvalidGenerationException.class,
                        () -> subject.reconcile(
                                activeRosters,
                                hintsStore,
                                CONSENSUS_NOW,
                                CONSENSUS_NOW,
                                tssConfig,
                                true,
                                missingSnapshot)));

        verify(controllers).stop();
        verify(context, never()).clear();
        verify(context, never()).setConstruction(any(), any(), any());
        verify(controller, never()).advanceConstruction(any(), any(), anyBoolean());

        given(hintsStore.getCrsStateFor(active)).willReturn(crs);
        given(controllers.getOrCreateFor(activeRosters, next, hintsStore, active, history))
                .willReturn(controller);
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, CONSENSUS_NOW, tssConfig, true, history);

        verify(context).setConstruction(active, crs, HintsGenerationWeights.from(active, history));
        verify(controller).advanceConstruction(CONSENSUS_NOW, hintsStore, true);
        verify(context, never()).clear();
    }

    @Test
    void handoffDoesNothingWhenStoreReportsNoChange() {
        final var candidate = signingConstruction();
        given(hintsStore.getNextConstruction()).willReturn(candidate);
        given(hintsStore.handoff(Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY)).willReturn(false);

        assertFalse(subject.handoff(
                hintsStore,
                Roster.DEFAULT,
                Roster.DEFAULT,
                Bytes.EMPTY,
                HintsGenerationTestUtils.historyFor(candidate)));

        verify(hintsStore).handoff(Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY);
        verify(context, never()).setConstruction(any(), any(), any());
    }

    @Test
    void handoffUpdatesSigningContextWhenStoreChanges() {
        final var construction = signingConstruction();
        final var history = HintsGenerationTestUtils.historyFor(construction);
        given(hintsStore.getNextConstruction()).willReturn(construction);
        given(hintsStore.handoff(Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY)).willReturn(true);
        given(hintsStore.getActiveConstruction()).willReturn(construction);
        given(component.signingContext()).willReturn(context);

        assertTrue(subject.handoff(hintsStore, Roster.DEFAULT, Roster.DEFAULT, Bytes.EMPTY, history));

        verify(context).setConstruction(construction, null, HintsGenerationWeights.from(construction, history));
    }

    @Test
    void doesGenesisSetupWithHintsEnabled() {
        final var newCrs = Bytes.wrap(new byte[] {4, 5, 6});
        given(configuration.getConfigData(TssConfig.class)).willReturn(tssConfig);
        given(tssConfig.hintsEnabled()).willReturn(true);
        given(library.newCrs((short) partySizeForRosterNodeCount(7))).willReturn(newCrs);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.ACTIVE_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(activeConstructionState);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.NEXT_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(nextConstructionState);
        given(writableStates.<CRSState>getSingleton(V060HintsSchema.CRS_STATE_STATE_ID))
                .willReturn(crsState);

        assertTrue(subject.doGenesisSetup(writableStates, configuration, 7));

        verify(activeConstructionState).put(HintsConstruction.DEFAULT);
        verify(nextConstructionState).put(HintsConstruction.DEFAULT);
        verify(crsState)
                .put(CRSState.newBuilder()
                        .stage(com.hedera.hapi.node.state.hints.CRSStage.GATHERING_CONTRIBUTIONS)
                        .nextContributingNodeId(0L)
                        .crs(newCrs)
                        .initialCrs(newCrs)
                        .numParties(partySizeForRosterNodeCount(7))
                        .build());
    }

    @Test
    void doesGenesisSetupWithHintsDisabled() {
        given(configuration.getConfigData(TssConfig.class)).willReturn(tssConfig);
        given(tssConfig.hintsEnabled()).willReturn(false);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.ACTIVE_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(activeConstructionState);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.NEXT_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(nextConstructionState);
        given(writableStates.<CRSState>getSingleton(V060HintsSchema.CRS_STATE_STATE_ID))
                .willReturn(crsState);

        assertTrue(subject.doGenesisSetup(writableStates, configuration, 4));

        verify(activeConstructionState).put(HintsConstruction.DEFAULT);
        verify(nextConstructionState).put(HintsConstruction.DEFAULT);
        verify(crsState).put(CRSState.DEFAULT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEV", "TEST", "PROD"})
    void respectsProfileWhenInitializingGenesisFromStartupNetworkTssMetadata(final String profile) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("hedera.profiles.active", profile)
                .withValue("tss.hintsEnabled", true)
                .getOrCreateConfig();
        final var activeConstruction = HintsConstruction.newBuilder()
                .constructionId(123L)
                .crsId(1)
                .numParties(8)
                .hintsScheme(HintsScheme.DEFAULT)
                .build();
        final var startupCrsState = CRSState.newBuilder()
                .stage(COMPLETED)
                .ceremonyId(1)
                .numParties(8)
                .crs(Bytes.wrap(new byte[304 + 8 * 288]))
                .build();
        final var hintsKey = Bytes.wrap("startup-hints-key");
        final var network = Network.newBuilder()
                .tssMetadata(TssMetadata.newBuilder()
                        .activeHintsConstruction(activeConstruction)
                        .crsState(startupCrsState))
                .nodeTssMetadata(NodeTssMetadata.newBuilder().hintsKey(hintsKey).build())
                .build();
        subject = new HintsServiceImpl(component, library, () -> network);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.ACTIVE_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(activeConstructionState);
        given(writableStates.<HintsConstruction>getSingleton(V059HintsSchema.NEXT_HINTS_CONSTRUCTION_STATE_ID))
                .willReturn(nextConstructionState);
        given(writableStates.<CRSState>getSingleton(V060HintsSchema.CRS_STATE_STATE_ID))
                .willReturn(crsState);
        final var newCrs = Bytes.wrap("new-crs");
        if (profile.equals("PROD")) {
            given(library.newCrs((short) partySizeForRosterNodeCount(7))).willReturn(newCrs);
        } else {
            given(writableStates.<HintsPartyId, HintsKeySet>get(V059HintsSchema.HINTS_KEY_SETS_STATE_ID))
                    .willReturn(hintsKeys);
        }

        assertTrue(subject.doGenesisSetup(writableStates, config, 7));

        verify(nextConstructionState).put(HintsConstruction.DEFAULT);
        verify(nextCrsState).put(CRSState.DEFAULT);
        if (profile.equals("PROD")) {
            verify(activeConstructionState).put(HintsConstruction.DEFAULT);
            verify(crsState)
                    .put(CRSState.newBuilder()
                            .stage(com.hedera.hapi.node.state.hints.CRSStage.GATHERING_CONTRIBUTIONS)
                            .nextContributingNodeId(0L)
                            .crs(newCrs)
                            .initialCrs(newCrs)
                            .numParties(partySizeForRosterNodeCount(7))
                            .build());
            verify(writableStates, never()).get(V059HintsSchema.HINTS_KEY_SETS_STATE_ID);
            verifyNoInteractions(hintsKeys, component, context);
        } else {
            verify(activeConstructionState).put(activeConstruction);
            verify(crsState).put(startupCrsState);
            verifyNoInteractions(context);
            verify(hintsKeys)
                    .put(
                            new HintsPartyId(0, 8, 1),
                            HintsKeySet.newBuilder()
                                    .nodeId(0L)
                                    .adoptionTime(asTimestamp(Instant.EPOCH))
                                    .key(hintsKey)
                                    .build());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void registersTwoSchemasWhenHintsEnabled() {
        given(component.signingContext()).willReturn(context);

        subject.registerSchemas(schemaRegistry);

        final var captor = ArgumentCaptor.forClass(Schema.class);
        verify(schemaRegistry, times(4)).register(captor.capture());
        final var schemas = captor.getAllValues();
        assertThat(schemas.getFirst()).isInstanceOf(V059HintsSchema.class);
        assertThat(schemas.get(1)).isInstanceOf(V060HintsSchema.class);
        assertThat(schemas.get(2)).isInstanceOf(V073HintsSchema.class);
        assertThat(schemas.getLast()).isInstanceOf(V079HintsSchema.class);
    }

    @Test
    void growingFromSixToSevenNodesStartsNextCeremonyBeforeHints() {
        final var selected = prepareTransition(7, 8);
        final var seed = Bytes.wrap("fresh seed");
        given(library.newCrs((short) 16)).willReturn(seed);
        given(hintsStore.allocateCrsId()).willReturn(2L);
        given(activeRosters.transitionWeights(any())).willReturn(transitionWeights);
        given(transitionWeights.sourceNodeWeights()).willReturn(new TreeMap<>(Map.of(42L, 2L, 99L, 1L)));
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);
        assertEquals(16, selected.get().numParties());
        assertEquals(2, selected.get().ceremonyId());
        assertEquals(seed, selected.get().initialCrs());
        assertEquals(42, selected.get().nextContributingNodeIdOrThrow());
        verify(hintsStore, never()).setCrsState(any());
        verify(hintsStore, never()).startHintsKeyGracePeriod(anyLong(), any(), any());
        verify(controller, never()).advanceConstruction(any(), any(), any(Boolean.class));
    }

    @Test
    void growingFromThirtyToThirtyOneNodesStartsTheMaximumSupportedCeremony() {
        final var selected = prepareTransition(31, 32);
        final var seed = Bytes.wrap("fresh maximum-capacity seed");
        given(library.newCrs((short) 64)).willReturn(seed);
        given(hintsStore.allocateCrsId()).willReturn(2L);
        given(activeRosters.transitionWeights(any())).willReturn(transitionWeights);
        given(transitionWeights.sourceNodeWeights()).willReturn(new TreeMap<>(Map.of(42L, 2L, 99L, 1L)));

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        assertEquals(64, selected.get().numParties());
        assertEquals(2, selected.get().ceremonyId());
        assertEquals(seed, selected.get().initialCrs());
        verify(hintsStore, never()).setCrsState(any());
        verify(hintsStore, never()).startHintsKeyGracePeriod(anyLong(), any(), any());
        verify(controller, never()).advanceConstruction(any(), any(), any(Boolean.class));
    }

    @Test
    void sixtyTwoNodesReuseTheMaximumSupportedCrs() {
        prepareTransition(62, 64);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        verify(hintsStore).bindConstructionToCrs(2, 1, 64);
        verifyNoInteractions(library);
        verify(controller).advanceConstruction(CONSENSUS_NOW, hintsStore, true);
    }

    @Test
    void shrinkingFromSevenToSixNodesKeepsSixteenParties() {
        prepareTransition(6, 16);
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);
        verify(hintsStore).bindConstructionToCrs(2, 1, 16);
        verifyNoInteractions(library);
        verify(hintsStore).startHintsKeyGracePeriod(2, CONSENSUS_NOW, CONSENSUS_NOW.plusSeconds(300));
        verify(controller).advanceConstruction(CONSENSUS_NOW, hintsStore, true);
    }

    @Test
    void sameCapacityReusesCompletedCrs() {
        prepareTransition(5, 8);
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, false);
        verify(hintsStore).bindConstructionToCrs(2, 1, 8);
        verifyNoInteractions(library);
        verify(controller).advanceConstruction(CONSENSUS_NOW, hintsStore, false);
    }

    @Test
    void unsupportedCapacityLeavesActiveSigningAndCrsUntouched() {
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.TRANSITION);
        given(activeRosters.targetRoster())
                .willReturn(new Roster(IntStream.range(0, 63)
                        .mapToObj(i ->
                                RosterEntry.newBuilder().nodeId(i).weight(1).build())
                        .toList()));
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(HintsConstruction.newBuilder().constructionId(99).build());
        given(component.controllers()).willReturn(controllers);
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);
        verify(controllers).stop();
        verify(controllers, never()).getOrCreateFor(any(), any(), any(), any(), isNull());
        verify(hintsStore, never()).allocateCrsId();
        verify(hintsStore, never()).setCrsState(any());
        verify(hintsStore, never()).setNextCrsState(any());
        verifyNoInteractions(context, library);
    }

    @ParameterizedTest
    @CsvSource({"128,64", "64,128"})
    void refusesUnsupportedPersistedActiveOrBoundCapacityWithoutChangingSigning(
            final int activeCapacity, final int boundCapacity) {
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.TRANSITION);
        given(hintsStore.getCrsState())
                .willReturn(CRSState.newBuilder()
                        .ceremonyId(1)
                        .numParties(activeCapacity)
                        .stage(COMPLETED)
                        .crs(Bytes.wrap("persisted-active-crs"))
                        .build());
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(HintsConstruction.newBuilder()
                        .constructionId(99)
                        .crsId(2)
                        .numParties(boundCapacity)
                        .build());
        given(component.controllers()).willReturn(controllers);

        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);

        verify(controllers).stop();
        verify(controllers, never()).getOrCreateFor(any(), any(), any(), any(), isNull());
        verify(hintsStore, never()).allocateCrsId();
        verify(hintsStore, never()).setCrsState(any());
        verify(hintsStore, never()).setNextCrsState(any());
        verifyNoInteractions(context, library);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ceremonyWeightsAndControllerUsePersistedConstructionEvenWithStaleSigningContext(final boolean stale) {
        final var selected = prepareTransition(7, 8);
        final var persisted = HintsConstruction.newBuilder()
                .constructionId(1)
                .crsId(1)
                .numParties(8)
                .hintsScheme(new HintsScheme(PreprocessedKeys.DEFAULT, List.of(new NodePartyId(42, 1, 7))))
                .build();
        given(hintsStore.getActiveConstruction()).willReturn(persisted);
        lenient().when(component.signingContext()).thenReturn(context);
        lenient().when(context.activeConstruction()).thenReturn(stale ? HintsConstruction.DEFAULT : null);
        given(library.newCrs((short) 16)).willReturn(Bytes.wrap("seed"));
        given(hintsStore.allocateCrsId()).willReturn(2L);
        given(activeRosters.transitionWeights(new TreeMap<>(Map.of(42L, 7L)))).willReturn(transitionWeights);
        given(transitionWeights.sourceNodeWeights()).willReturn(new TreeMap<>(Map.of(42L, 7L)));
        subject.reconcile(activeRosters, hintsStore, CONSENSUS_NOW, tssConfig, true);
        assertEquals(
                List.of(new com.hedera.hapi.node.state.hints.CrsContributor(42, 7)),
                selected.get().contributors());
        verify(controllers).getOrCreateFor(eq(activeRosters), any(), eq(hintsStore), eq(persisted), isNull());
        verifyNoInteractions(context);
    }

    private AtomicReference<CRSState> prepareTransition(int targetNodes, int activeParties) {
        final var old = HintsConstruction.newBuilder()
                .constructionId(1)
                .crsId(1)
                .numParties(activeParties)
                .hintsScheme(HintsScheme.DEFAULT)
                .build();
        final var upcoming = HintsConstruction.newBuilder().constructionId(2).build();
        final var activeCrs = CRSState.newBuilder()
                .ceremonyId(1)
                .numParties(activeParties)
                .stage(COMPLETED)
                .crs(Bytes.wrap("active"))
                .build();
        final var selected = new AtomicReference<>(activeCrs);
        given(activeRosters.phase()).willReturn(ActiveRosters.Phase.TRANSITION);
        given(activeRosters.targetRoster())
                .willReturn(new Roster(IntStream.range(0, targetNodes)
                        .mapToObj(i ->
                                RosterEntry.newBuilder().nodeId(i).weight(1).build())
                        .toList()));
        given(hintsStore.getOrCreateConstruction(activeRosters, CONSENSUS_NOW, tssConfig))
                .willReturn(upcoming);
        given(hintsStore.getCrsState()).willReturn(activeCrs);
        lenient().when(hintsStore.getActiveConstruction()).thenReturn(old);
        given(hintsStore.bindConstructionToCrs(eq(2L), anyLong(), anyInt()))
                .willAnswer(inv -> upcoming.copyBuilder()
                        .crsId((long) inv.getArgument(1))
                        .numParties((int) inv.getArgument(2))
                        .build());
        given(hintsStore.getCrsStateFor(any())).willAnswer(inv -> selected.get());
        lenient()
                .when(hintsStore.startHintsKeyGracePeriod(eq(2L), any(), any()))
                .thenAnswer(inv -> upcoming.copyBuilder()
                        .crsId(selected.get().ceremonyId())
                        .numParties(selected.get().numParties())
                        .gracePeriodEndTime(asTimestamp((Instant) inv.getArgument(2)))
                        .build());
        lenient()
                .doAnswer(inv -> {
                    final CRSState value = inv.getArgument(0);
                    if (!value.equals(CRSState.DEFAULT)) selected.set(value);
                    return null;
                })
                .when(hintsStore)
                .setNextCrsState(any());
        given(component.controllers()).willReturn(controllers);
        given(controllers.getOrCreateFor(any(), any(), any(), any(), isNull())).willReturn(controller);
        lenient().when(tssConfig.crsUpdateContributionTime()).thenReturn(Duration.ofSeconds(10));
        lenient().when(tssConfig.transitionHintsKeyGracePeriod()).thenReturn(Duration.ofSeconds(300));
        return selected;
    }

    @Test
    void delegatesHandlersAndKeyToComponent() {
        given(component.handlers()).willReturn(handlers);
        given(component.signingContext()).willReturn(context);
        given(context.verificationKeyOrThrow()).willReturn(Bytes.EMPTY);

        assertThat(subject.handlers()).isSameAs(handlers);
        assertThat(subject.activeVerificationKeyOrThrow()).isSameAs(Bytes.EMPTY);
    }
}
