// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.spi.workflows;

import static com.hedera.node.app.spi.fees.NoopFeeCharging.DISPATCH_ONLY_NOOP_FEE_CHARGING;
import static com.hedera.node.app.spi.fees.NoopFeeCharging.UNIVERSAL_NOOP_FEE_CHARGING;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CUSTOM_FEE_CHARGING;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.NOOP_SIGNED_TX_CUSTOMIZER;
import static org.junit.jupiter.api.Assertions.*;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.spi.fees.FeeCharging;
import com.hedera.node.app.spi.key.RequirementVerifier;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DispatchOptionsTest {
    @Test
    void contextualSubDispatchPreservesWholeRequirementPolicy() {
        final RequirementVerifier verifier = requirement -> false;
        final var options = DispatchOptions.subDispatchWithRequirements(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                verifier,
                Set.of(),
                StreamBuilder.class,
                DispatchOptions.StakingRewards.OFF,
                DispatchOptions.UsePresetTxnId.YES,
                UNIVERSAL_NOOP_FEE_CHARGING,
                DispatchOptions.PropagateFeeChargingStrategy.YES);

        assertSame(verifier, options.requirementVerifier());
        assertEquals(HandleContext.TransactionCategory.CHILD, options.category());
        assertSame(
                UNIVERSAL_NOOP_FEE_CHARGING,
                options.dispatchMetadata()
                        .getMetadata(CUSTOM_FEE_CHARGING, FeeCharging.class)
                        .orElseThrow());
        assertNotNull(options.effectiveKeyVerifier());
    }

    @Test
    void stepDispatchCanUseCustomFeeCharging() {
        final var options = DispatchOptions.stepDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                StreamBuilder.class,
                NOOP_SIGNED_TX_CUSTOMIZER,
                DISPATCH_ONLY_NOOP_FEE_CHARGING);

        assertSame(DISPATCH_ONLY_NOOP_FEE_CHARGING, options.customFeeCharging());
    }

    @Test
    void withNoAuthorizedKeysRejectsEveryKeyAndKeepsOtherOptions() {
        final var options = DispatchOptions.stepDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                StreamBuilder.class,
                NOOP_SIGNED_TX_CUSTOMIZER,
                DISPATCH_ONLY_NOOP_FEE_CHARGING);
        assertNull(options.effectiveKeyVerifier());

        final var restricted = options.withNoAuthorizedKeys();

        final var keyVerifier = restricted.effectiveKeyVerifier();
        assertNotNull(keyVerifier);
        assertFalse(keyVerifier.test(Key.DEFAULT));
        assertEquals(
                options,
                new DispatchOptions<>(
                        restricted.commit(),
                        restricted.payerId(),
                        restricted.body(),
                        restricted.usePresetTxnId(),
                        options.keyVerifier(),
                        restricted.authorizingKeys(),
                        restricted.category(),
                        restricted.throttling(),
                        restricted.streamBuilderType(),
                        restricted.reversingBehavior(),
                        restricted.signedTxCustomizer(),
                        restricted.dispatchMetadata(),
                        restricted.customFeeCharging(),
                        restricted.requirementVerifier()));
    }

    @Test
    void hookExecutionDispatchTreatsNoKeyAsSigned() {
        final var options = DispatchOptions.hookDispatchForExecution(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                StreamBuilder.class,
                NOOP_SIGNED_TX_CUSTOMIZER,
                HandleContext.DispatchMetadata.EMPTY_METADATA);

        final var keyVerifier = options.effectiveKeyVerifier();
        assertNotNull(keyVerifier);
        assertFalse(keyVerifier.test(Key.DEFAULT));
        assertEquals(StreamBuilder.ReversingBehavior.REVERSIBLE, options.reversingBehavior());
    }

    @Test
    void propagatesSubDispatchCustomFeeChargingViaExpectedKeyIfRequested() {
        final var options = DispatchOptions.subDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                ignore -> true,
                Set.of(),
                StreamBuilder.class,
                DispatchOptions.StakingRewards.OFF,
                DispatchOptions.UsePresetTxnId.YES,
                UNIVERSAL_NOOP_FEE_CHARGING,
                DispatchOptions.PropagateFeeChargingStrategy.YES);

        final var maybeFeeCharging = options.dispatchMetadata().getMetadata(CUSTOM_FEE_CHARGING, FeeCharging.class);
        assertTrue(maybeFeeCharging.isPresent());
        assertSame(UNIVERSAL_NOOP_FEE_CHARGING, maybeFeeCharging.get());
    }

    @Test
    void doesNotPropagateSubDispatchCustomFeeChargingViaExpectedKeyIfNotRequested() {
        final var options = DispatchOptions.subDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                ignore -> true,
                Set.of(),
                StreamBuilder.class,
                DispatchOptions.StakingRewards.OFF,
                DispatchOptions.UsePresetTxnId.YES,
                UNIVERSAL_NOOP_FEE_CHARGING,
                DispatchOptions.PropagateFeeChargingStrategy.NO);

        final var maybeFeeCharging = options.dispatchMetadata().getMetadata(CUSTOM_FEE_CHARGING, FeeCharging.class);
        assertTrue(maybeFeeCharging.isEmpty());
    }

    @Test
    void setupDispatchRecordIsRemovedOnRollback() {
        final var options = DispatchOptions.setupDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                StreamBuilder.class,
                null,
                HandleContext.ConsensusThrottling.ON);

        assertEquals(HandleContext.TransactionCategory.PRECEDING, options.category());
        assertEquals(StreamBuilder.ReversingBehavior.REMOVABLE, options.reversingBehavior());
    }

    @Test
    void reversibleSetupDispatchRecordIsKeptOnRollback() {
        final var options = DispatchOptions.reversibleSetupDispatch(
                AccountID.DEFAULT,
                TransactionBody.DEFAULT,
                StreamBuilder.class,
                DISPATCH_ONLY_NOOP_FEE_CHARGING,
                HandleContext.ConsensusThrottling.ON);

        assertEquals(HandleContext.TransactionCategory.PRECEDING, options.category());
        assertEquals(StreamBuilder.ReversingBehavior.REVERSIBLE, options.reversingBehavior());
        assertEquals(DispatchOptions.Commit.WITH_PARENT, options.commit());
        assertSame(DISPATCH_ONLY_NOOP_FEE_CHARGING, options.customFeeCharging());
        assertNull(options.effectiveKeyVerifier());
    }
}
