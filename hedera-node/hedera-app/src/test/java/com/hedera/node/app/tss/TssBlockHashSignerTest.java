// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.tss;

import static com.hedera.node.app.blocks.BlockHashSigner.Request.LIST_OF_PARTIAL_SIGNATURES;
import static com.hedera.node.app.blocks.BlockHashSigner.Request.SUCCINCT_SIGNATURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.history.ChainOfTrustProof;
import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hapi.utils.CommonUtils;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.HintsService.SigningResult;
import com.hedera.node.app.hints.impl.HintsContext;
import com.hedera.node.app.hints.impl.RsaContext;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.node.config.types.StreamMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.concurrent.CompletableFuture;
import org.hiero.base.crypto.DigestType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TssBlockHashSignerTest {
    private static final Bytes FAKE_BLOCK_HASH = Bytes.wrap("FAKE_BLOCK_HASH");
    private static final Bytes FAKE_HINTS_SIGNATURE = CommonUtils.noThrowSha384HashOf(FAKE_BLOCK_HASH);

    @Mock
    private HintsService hintsService;

    @Mock
    private HistoryService historyService;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private HintsContext.Signing signing;

    @Mock
    private RsaContext.Signing rsaSigning;

    private TssBlockHashSigner subject;

    enum HintsEnabled {
        YES,
        NO
    }

    enum HistoryEnabled {
        YES,
        NO
    }

    enum ForceMockSignatures {
        YES,
        NO
    }

    @Test
    void asExpectedWithNothingEnabled() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.NO);

        assertTrue(subject.isReady());

        final var signature = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE)
                .signatureFuture()
                .join();

        assertEquals(FAKE_HINTS_SIGNATURE, signature);
    }

    @Test
    void asExpectedWithJustHintsEnabled() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.NO);
        final var verificationKey = Bytes.wrap("verification-key");

        assertFalse(subject.isReady());
        assertThrows(IllegalStateException.class, () -> subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE));
        given(hintsService.isReady()).willReturn(true);
        assertTrue(subject.isReady());
        given(signing.future()).willReturn(CompletableFuture.completedFuture(FAKE_HINTS_SIGNATURE));
        given(signing.verificationKey()).willReturn(verificationKey);
        given(signing.constructionId()).willReturn(7L);
        final var submissionFuture = CompletableFuture.<Void>completedFuture(null);
        given(hintsService.sign(FAKE_BLOCK_HASH)).willReturn(new SigningResult(signing, submissionFuture));

        final var attempt = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE);
        final var signature = attempt.signatureFuture().join();

        assertSame(FAKE_HINTS_SIGNATURE, signature);
        assertSame(verificationKey, attempt.verificationKey());
        assertEquals(7L, attempt.constructionId());
        assertNull(attempt.chainOfTrustProof());
        assertSame(submissionFuture, attempt.submissionFuture());
    }

    @Test
    void asExpectedWithJustHistoryEnabled() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.YES);

        assertFalse(subject.isReady());
        assertThrows(IllegalStateException.class, () -> subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE));
        given(historyService.isReady()).willReturn(true);
        assertTrue(subject.isReady());

        final var signature = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE)
                .signatureFuture()
                .join();

        assertEquals(FAKE_HINTS_SIGNATURE, signature);
    }

    @Test
    void asExpectedWithBothEnabled() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.YES);
        final var verificationKey = Bytes.wrap("verification-key");
        final var chainOfTrustProof = ChainOfTrustProof.newBuilder()
                .wrapsProof(Bytes.wrap("chain-of-trust-proof"))
                .build();

        assertFalse(subject.isReady());
        assertThrows(IllegalStateException.class, () -> subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE));
        given(historyService.isReady()).willReturn(true);
        assertFalse(subject.isReady());
        assertThrows(IllegalStateException.class, () -> subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE));
        given(hintsService.isReady()).willReturn(true);
        assertTrue(subject.isReady());
        given(signing.future()).willReturn(CompletableFuture.completedFuture(FAKE_HINTS_SIGNATURE));
        given(signing.verificationKey()).willReturn(verificationKey);
        given(signing.constructionId()).willReturn(7L);
        final var submissionFuture = CompletableFuture.<Void>completedFuture(null);
        given(hintsService.sign(FAKE_BLOCK_HASH)).willReturn(new SigningResult(signing, submissionFuture));
        given(historyService.getCurrentChainOfTrustProof(verificationKey)).willReturn(chainOfTrustProof);

        final var attempt = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE);
        final var signature = attempt.signatureFuture().join();

        assertEquals(FAKE_HINTS_SIGNATURE, signature);
        assertSame(verificationKey, attempt.verificationKey());
        assertEquals(7L, attempt.constructionId());
        assertSame(chainOfTrustProof, attempt.chainOfTrustProof());
        assertSame(submissionFuture, attempt.submissionFuture());
    }

    @Test
    void passesCapturedWitnessToHistoryAndSuppressesMockPublication() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.YES);
        final var witness =
                HintsKeyWitness.newBuilder().targetHintsConstructionId(7).build();
        final var verificationKey = Bytes.wrap("captured key");
        subject.publishKeyWitness(verificationKey, witness);
        verify(historyService).publishKeyWitness(verificationKey, witness);
    }

    @Test
    void doesNotPublishWitnessWithoutHistoryOrWithMockSignatures() {
        final var witness = HintsKeyWitness.DEFAULT;
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.NO);
        subject.publishKeyWitness(Bytes.EMPTY, witness);
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.YES, StreamMode.BOTH);
        subject.publishKeyWitness(Bytes.EMPTY, witness);
        verifyNoInteractions(historyService);
    }

    @Test
    void forceMockSignaturesOverridesTssReadinessAndUsesMockSignature() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.YES, StreamMode.BOTH);

        assertTrue(subject.isReady());
        assertTrue(subject.isReady());

        final var attempt = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE);

        assertNull(attempt.verificationKey());
        assertNull(attempt.chainOfTrustProof());
        assertEquals(FAKE_HINTS_SIGNATURE, attempt.signatureFuture().join());
        verifyNoInteractions(hintsService, historyService);
    }

    @Test
    void mockSignatureHashLengthFollowsDigestType() {
        // The forced-mock-signature path "signs" by hashing the block hash with the digest selected by
        // BlockStreamConfig.digestType: SHA-384 (48 bytes) for SHA_384, SHA-256 (32 bytes) for SHA_256.
        given(configProvider.getConfiguration())
                .willReturn(new VersionedConfigImpl(mockSignatureConfigWithDigestType(DigestType.SHA_384), 123));
        subject = new TssBlockHashSigner(hintsService, historyService, configProvider);
        final var sha384Sig = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE)
                .signatureFuture()
                .join();

        given(configProvider.getConfiguration())
                .willReturn(new VersionedConfigImpl(mockSignatureConfigWithDigestType(DigestType.SHA_256), 123));
        subject = new TssBlockHashSigner(hintsService, historyService, configProvider);
        final var sha256Sig = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE)
                .signatureFuture()
                .join();

        assertEquals(48L, sha384Sig.length(), "SHA-384 mock signature is 48 bytes");
        assertEquals(32L, sha256Sig.length(), "SHA-256 mock signature is 32 bytes");
        assertEquals(
                Bytes.wrap(CommonUtils.noThrowHashOf(FAKE_BLOCK_HASH.toByteArray(), DigestType.SHA_256)), sha256Sig);
        assertNotEquals(sha384Sig, sha256Sig);
        verifyNoInteractions(hintsService, historyService);
    }

    private Configuration mockSignatureConfigWithDigestType(final DigestType digestType) {
        return HederaTestConfigBuilder.create()
                .withValue("tss.hintsEnabled", "true")
                .withValue("tss.historyEnabled", "true")
                .withValue("tss.forceMockSignatures", "true")
                .withValue("blockStream.streamMode", StreamMode.BOTH.name())
                .withValue("blockStream.digestType", digestType.name())
                .getOrCreateConfig();
    }

    @Test
    void recordsStreamModeDisablesTssServicesEvenIfEnabled() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.NO, StreamMode.RECORDS);

        assertTrue(subject.isReady());

        final var attempt = subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE);

        assertNull(attempt.verificationKey());
        assertNull(attempt.chainOfTrustProof());
        assertEquals(FAKE_HINTS_SIGNATURE, attempt.signatureFuture().join());
        verifyNoInteractions(hintsService, historyService);
    }

    @Test
    void blockStartNotificationsForwardToHintsServiceWhenEnabled() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.NO);

        subject.onBlockStarted(123L);

        verify(hintsService).onBlockStarted(123L);
        verifyNoInteractions(historyService);
    }

    @Test
    void blockStartNotificationsAreIgnoredWhenHintsDisabled() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.NO);

        subject.onBlockStarted(123L);

        verifyNoInteractions(hintsService, historyService);
    }

    @Test
    void heldSignatureReleasesForwardToHintsServiceWhenEnabled() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.NO);

        subject.releaseHeldSignatures(BlockHashSigner.HoldRelease.FREEZE);

        verify(hintsService).releaseHeldSignatures(BlockHashSigner.HoldRelease.FREEZE);
        verifyNoInteractions(historyService);
    }

    @Test
    void heldSignatureReleasesAreIgnoredWhenHintsDisabled() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.NO);

        subject.releaseHeldSignatures(BlockHashSigner.HoldRelease.FREEZE);

        verifyNoInteractions(hintsService, historyService);
    }

    @Test
    void rejectsListOfPartialSignatureRequests() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.NO);

        assertThrows(IllegalArgumentException.class, () -> subject.sign(FAKE_BLOCK_HASH, LIST_OF_PARTIAL_SIGNATURES));
    }

    @Test
    void rejectsNonHintsSigningReturnedByHintsService() {
        givenSubjectWith(HintsEnabled.YES, HistoryEnabled.NO);
        given(hintsService.isReady()).willReturn(true);
        given(hintsService.sign(FAKE_BLOCK_HASH))
                .willReturn(new SigningResult(rsaSigning, CompletableFuture.completedFuture(null)));

        assertThrows(IllegalStateException.class, () -> subject.sign(FAKE_BLOCK_HASH, SUCCINCT_SIGNATURE));
    }

    @Test
    void rejectsNullBlockHash() {
        givenSubjectWith(HintsEnabled.NO, HistoryEnabled.NO);

        assertThrows(NullPointerException.class, () -> subject.sign(null, SUCCINCT_SIGNATURE));
        assertThrows(NullPointerException.class, () -> subject.sign(FAKE_BLOCK_HASH, null));
    }

    @Test
    void chainOfTrustIsOnlyInUseWhenSigningActuallyReachesForIt() {
        // The only combination in which sign() packages a chain-of-trust proof
        assertTrue(usesChainOfTrust(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.NO, StreamMode.BOTH));

        // Mock signatures short-circuit before the history service is consulted
        assertFalse(usesChainOfTrust(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.YES, StreamMode.BOTH));
        // As does a record-only stream, which wires up neither service
        assertFalse(usesChainOfTrust(HintsEnabled.YES, HistoryEnabled.YES, ForceMockSignatures.NO, StreamMode.RECORDS));
        // And there is no chain of trust to carry with either half of the protocol disabled
        assertFalse(usesChainOfTrust(HintsEnabled.NO, HistoryEnabled.YES, ForceMockSignatures.NO, StreamMode.BOTH));
        assertFalse(usesChainOfTrust(HintsEnabled.YES, HistoryEnabled.NO, ForceMockSignatures.NO, StreamMode.BOTH));
    }

    private boolean usesChainOfTrust(
            @NonNull final HintsEnabled hintsEnabled,
            @NonNull final HistoryEnabled historyEnabled,
            @NonNull final ForceMockSignatures forceMockSignatures,
            @NonNull final StreamMode streamMode) {
        final var config = configWith(hintsEnabled, historyEnabled, forceMockSignatures, streamMode);
        return TssBlockHashSigner.usesChainOfTrustProof(
                config.getConfigData(TssConfig.class), config.getConfigData(BlockStreamConfig.class));
    }

    private void givenSubjectWith(
            @NonNull final HintsEnabled hintsEnabled, @NonNull final HistoryEnabled historyEnabled) {
        givenSubjectWith(hintsEnabled, historyEnabled, ForceMockSignatures.NO, StreamMode.BOTH);
    }

    private void givenSubjectWith(
            @NonNull final HintsEnabled hintsEnabled,
            @NonNull final HistoryEnabled historyEnabled,
            @NonNull final ForceMockSignatures forceMockSignatures,
            @NonNull final StreamMode streamMode) {
        given(configProvider.getConfiguration())
                .willReturn(new VersionedConfigImpl(
                        configWith(hintsEnabled, historyEnabled, forceMockSignatures, streamMode), 123));
        subject = new TssBlockHashSigner(hintsService, historyService, configProvider);
    }

    private Configuration configWith(
            @NonNull final HintsEnabled hintsEnabled,
            @NonNull final HistoryEnabled historyEnabled,
            @NonNull final ForceMockSignatures forceMockSignatures,
            @NonNull final StreamMode streamMode) {
        return HederaTestConfigBuilder.create()
                .withValue("tss.hintsEnabled", "" + (hintsEnabled == HintsEnabled.YES))
                .withValue("tss.historyEnabled", "" + (historyEnabled == HistoryEnabled.YES))
                .withValue("tss.forceMockSignatures", "" + (forceMockSignatures == ForceMockSignatures.YES))
                .withValue("blockStream.streamMode", streamMode.name())
                // FAKE_HINTS_SIGNATURE is a SHA-384 hash; mockSignatureHashLengthFollowsDigestType covers SHA-256
                .withValue("blockStream.digestType", DigestType.SHA_384.name())
                .getOrCreateConfig();
    }
}
