// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify.HieroVerifierGas.BASE_GAS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify.HieroVerifierGas.GAS_PER_PATH;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify.HieroVerifierGas.GAS_PER_SIBLING_HASH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.block.stream.TssSignedBlockProof;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.platform.state.StateItem;
import com.hedera.hapi.platform.state.StateValue;
import com.hedera.node.app.hapi.utils.blocks.TssVerifier;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult;
import com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.ArrayDeque;
import java.util.stream.IntStream;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The gas requirement of {@link VerifyBundleCall}: it grows with the proof's state-item paths and sibling hashes, and
 * is checked against the frame's remaining gas before the TSS signature is checked.
 */
class VerifyBundleCallPricingTest extends CallTestBase {
    private static final byte[] TRUST_ANCHOR = {1, 2, 3, 4};
    private static final byte[] CHANNEL_CONTEXT = new byte[32];
    private static final int SIBLINGS_PER_PATH = 5;

    private final TssVerifier tssVerifier = mock(TssVerifier.class);

    @BeforeEach
    void setUp() {
        lenient().when(frame.getMessageFrameStack()).thenReturn(new ArrayDeque<>());
        lenient()
                .when(frame.getContextVariable(FrameUtils.CONFIG_CONTEXT_VARIABLE))
                .thenReturn(HederaTestConfigBuilder.createConfig());
    }

    @Test
    void revertsWithoutCheckingTheSignatureWhenTheFrameCannotPayTheGasRequirement() {
        final long required = expectedGas(3);
        given(frame.getRemainingGas()).willReturn(required - 1);

        final var result = subject(proofWithPaths(3)).execute(frame);

        assertFailed(result, required);
        verify(tssVerifier, never()).verifyTss(any(), any(), any());
    }

    @Test
    void checksTheSignatureWhenTheFrameCanPayExactlyTheGasRequirement() {
        final long required = expectedGas(3);
        given(frame.getRemainingGas()).willReturn(required);

        final var result = subject(proofWithPaths(3)).execute(frame);

        // The synthetic paths do not authenticate, but the call got as far as the signature check.
        assertFailed(result, required);
        verify(tssVerifier).verifyTss(any(), any(), any());
    }

    @Test
    void theGasRequirementGrowsWithTheProvenPathsAndTheirSiblings() {
        final long onePath = requirementOf(proofWithPaths(1));
        final long fourPaths = requirementOf(proofWithPaths(4));

        assertThat(onePath).isEqualTo(expectedGas(1));
        assertThat(fourPaths).isEqualTo(expectedGas(4));
        assertThat(fourPaths - onePath).isEqualTo(3 * (GAS_PER_PATH + SIBLINGS_PER_PATH * GAS_PER_SIBLING_HASH));
    }

    @Test
    void anUnparseableProofRevertsAtTheBaseGas() {
        final var result = subject(new byte[] {(byte) 0xFF, 0x01}).execute(frame);

        assertFailed(result, BASE_GAS);
        verify(tssVerifier, never()).verifyTss(any(), any(), any());
    }

    /**
     * The gas requirement of a proof, read from a call that cannot pay it, so nothing past the price is checked.
     */
    private long requirementOf(final byte[] proof) {
        given(frame.getRemainingGas()).willReturn(0L);
        return subject(proof).execute(frame).fullResult().gasRequirement();
    }

    /** The base, plus each path and its siblings, with the first path's siblings hashed twice. */
    private static long expectedGas(final int paths) {
        return BASE_GAS + paths * GAS_PER_PATH + (paths + 1L) * SIBLINGS_PER_PATH * GAS_PER_SIBLING_HASH;
    }

    private VerifyBundleCall subject(final byte[] bundlePayload) {
        return new VerifyBundleCall(
                mockEnhancement(), gasCalculator, bundlePayload, TRUST_ANCHOR, CHANNEL_CONTEXT, tssVerifier);
    }

    /** A signed proof of {@code count} manifest leaves, each path carrying {@link #SIBLINGS_PER_PATH} siblings. */
    private static byte[] proofWithPaths(final int count) {
        final var leaf = StateItem.PROTOBUF.toBytes(StateItem.newBuilder()
                .value(StateValue.newBuilder()
                        .clprServiceIEndpointManifest(
                                ClprEndpointManifest.newBuilder().version(1).build())
                        .build())
                .build());
        final var siblings = IntStream.range(0, SIBLINGS_PER_PATH)
                .mapToObj(i -> SiblingNode.newBuilder()
                        .isLeft(i % 2 == 0)
                        .hash(Bytes.wrap(new byte[32]))
                        .build())
                .toList();
        final var paths = IntStream.range(0, count)
                .mapToObj(i -> MerklePath.newBuilder()
                        .stateItemLeaf(leaf)
                        .siblings(siblings)
                        .nextPathIndex(-1)
                        .build())
                .toList();
        return StateProof.PROTOBUF
                .toBytes(StateProof.newBuilder()
                        .paths(paths)
                        .signedBlockProof(TssSignedBlockProof.newBuilder()
                                .blockSignature(Bytes.wrap(new byte[] {9, 9, 9, 9}))
                                .build())
                        .build())
                .toByteArray();
    }

    private static void assertFailed(final PricedResult result, final long gasRequirement) {
        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        assertThat(result.fullResult().gasRequirement()).isEqualTo(gasRequirement);
    }
}
