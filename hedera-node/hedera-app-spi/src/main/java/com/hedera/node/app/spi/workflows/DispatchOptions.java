// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.spi.workflows;

import static com.hedera.node.app.spi.fees.NoopFeeCharging.UNIVERSAL_NOOP_FEE_CHARGING;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.EMPTY_METADATA;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CUSTOM_FEE_CHARGING;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.NOOP_SIGNED_TX_CUSTOMIZER;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.SUPPRESSING_SIGNED_TX_CUSTOMIZER;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.spi.fees.FeeCharging;
import com.hedera.node.app.spi.key.RequirementVerifier;
import com.hedera.node.app.spi.workflows.HandleContext.ConsensusThrottling;
import com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata;
import com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The options a {@link HandleContext} client can customize its dispatch with.
 */
public record DispatchOptions<T extends StreamBuilder>(
        @NonNull Commit commit,
        @NonNull AccountID payerId,
        @NonNull TransactionBody body,
        @NonNull UsePresetTxnId usePresetTxnId,
        @NonNull Predicate<Key> keyVerifier,
        @NonNull Set<Key> authorizingKeys,
        @NonNull TransactionCategory category,
        @NonNull ConsensusThrottling throttling,
        @NonNull Class<T> streamBuilderType,
        @NonNull ReversingBehavior reversingBehavior,
        @NonNull StreamBuilder.SignedTxCustomizer signedTxCustomizer,
        @NonNull DispatchMetadata dispatchMetadata,
        @Nullable FeeCharging customFeeCharging,
        @Nullable RequirementVerifier requirementVerifier) {
    /**
     * The set of keys that are authorized to sign the transaction. This should be used only for the dispatches
     * that don't have any signatures to verify.
     */
    private static final Predicate<Key> PREAUTHORIZED_KEYS = k -> true;
    /**
     * The set of keys that are authorized to sign the transaction. If none of the keys sign
     * for atomic batch inner transaction dispatches, the transaction will fail.
     */
    private static final Predicate<Key> NO_AUTHORIZED_KEYS = k -> false;

    /**
     * The choice of when to commit the dispatched transaction's effects on state.
     */
    public enum Commit {
        /**
         * Wait to commit the dispatched transaction's effects with its parent; hence, only commit these effects
         * if the parent dispatch does not roll back.
         */
        WITH_PARENT
    }

    /**
     * Whether a dispatch can trigger staking rewards to involved accounts.
     */
    public enum StakingRewards {
        /**
         * The dispatch can trigger staking rewards.
         */
        ON,
        /**
         * The dispatch cannot trigger staking rewards.
         */
        OFF,
    }

    /**
     * Whether the dispatch's {@link TransactionBody} should use a preset transaction ID
     * instead of receiving one at the end of the dispatch.
     */
    public enum UsePresetTxnId {
        /**
         * The dispatch's {@link TransactionBody} should include the expected transaction ID.
         */
        YES,
        /**
         * The dispatch's {@link TransactionBody} should not include the expected transaction ID.
         */
        NO,
    }

    /**
     * Whether a dispatch's custom fee charging strategy should propagate from the receiving handler.
     */
    public enum PropagateFeeChargingStrategy {
        /**
         * The receiving handler should propagate the custom fee charging strategy.
         */
        YES,
        /**
         * The receiving handler should not propagate the custom fee charging strategy.
         */
        NO,
    }

    public DispatchOptions {
        requireNonNull(commit);
        requireNonNull(payerId);
        requireNonNull(body);
        requireNonNull(usePresetTxnId);
        requireNonNull(keyVerifier);
        requireNonNull(category);
        requireNonNull(throttling);
        requireNonNull(authorizingKeys);
        requireNonNull(streamBuilderType);
        requireNonNull(reversingBehavior);
        requireNonNull(signedTxCustomizer);
        requireNonNull(dispatchMetadata);
    }

    /**
     * Returns the effective key verifier for the dispatch ({@code null} if all keys should be treated as authorized).
     */
    public @Nullable Predicate<Key> effectiveKeyVerifier() {
        return keyVerifier == PREAUTHORIZED_KEYS ? null : keyVerifier;
    }

    /**
     * Returns a copy of these options in which no cryptographic key counts as signed. Use it for a dispatch
     * that runs contract code chosen by a user, with no transaction signatures behind it, so a key check
     * made inside that code fails instead of passing. Authorization from the contract's own id still applies.
     *
     * @return the options with no authorized keys
     */
    public DispatchOptions<T> withNoAuthorizedKeys() {
        return new DispatchOptions<>(
                commit,
                payerId,
                body,
                usePresetTxnId,
                NO_AUTHORIZED_KEYS,
                authorizingKeys,
                category,
                throttling,
                streamBuilderType,
                reversingBehavior,
                signedTxCustomizer,
                dispatchMetadata,
                customFeeCharging,
                requirementVerifier);
    }

    /**
     * Returns options for a dispatch that is part of the parent dispatch's transactional unit, but in a setup role
     * that logically precedes the parent transaction's effects; and whose record is removed from the stream if
     * the parent rolls back. Use cases include,
     * <ul>
     *     <li>Externalizing completion of a "hollow" account that signed the parent transaction.</li>
     * </ul>
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param customFeeCharging the custom fee charging strategy for the dispatch, if any
     * @param consensusThrottling the consensus throttling for the dispatch
     * @return the options for the setup dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> setupDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @Nullable final FeeCharging customFeeCharging,
            @NonNull final ConsensusThrottling consensusThrottling) {
        return setupDispatch(
                payerId, body, streamBuilderType, customFeeCharging, consensusThrottling, ReversingBehavior.REMOVABLE);
    }

    /**
     * Returns options for a setup dispatch whose record is kept in the stream if the parent rolls back; as
     * {@link com.hedera.hapi.node.base.ResponseCodeEnum#REVERTED_SUCCESS}, or with its own status if the
     * dispatch itself failed. So a rolled back parent still shows every record that counted toward its child
     * record limit. Use cases include,
     * <ul>
     *     <li>Externalizing creation of a "hollow" account when an EVM transaction or a parent
     *     {@link HederaFunctionality#CRYPTO_TRANSFER} first sends value to its EVM address.</li>
     *     <li>Externalizing auto-creation of a key-aliased account that receives value in a parent
     *     {@link HederaFunctionality#CRYPTO_TRANSFER} transaction.</li>
     * </ul>
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param customFeeCharging the custom fee charging strategy for the dispatch, if any
     * @param consensusThrottling the consensus throttling for the dispatch
     * @return the options for the reversible setup dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> reversibleSetupDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @Nullable final FeeCharging customFeeCharging,
            @NonNull final ConsensusThrottling consensusThrottling) {
        return setupDispatch(
                payerId, body, streamBuilderType, customFeeCharging, consensusThrottling, ReversingBehavior.REVERSIBLE);
    }

    private static <T extends StreamBuilder> DispatchOptions<T> setupDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @Nullable final FeeCharging customFeeCharging,
            @NonNull final ConsensusThrottling consensusThrottling,
            @NonNull final ReversingBehavior reversingBehavior) {
        return new DispatchOptions<>(
                Commit.WITH_PARENT,
                payerId,
                body,
                UsePresetTxnId.NO,
                PREAUTHORIZED_KEYS,
                emptySet(),
                TransactionCategory.PRECEDING,
                consensusThrottling,
                streamBuilderType,
                reversingBehavior,
                NOOP_SIGNED_TX_CUSTOMIZER,
                EMPTY_METADATA,
                customFeeCharging,
                null);
    }

    /**
     * Returns options for a dispatch that is part of the parent dispatch's transactional unit, as a sub-transaction
     * that forms a logical step explaining the entirety of the parent transaction's effects; no matter if the parent
     * transaction succeeds or fails. Use cases include,
     * <ul>
     *     <li>Triggering a scheduled transaction.</li>
     *     <li>Dispatching a native Hedera transaction from within the EVM via a system contract.</li>
     * </ul>
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param keyVerifier the key verifier to use for the dispatch
     * @param authorizingKeys the set of keys authorizing the dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param stakingRewards whether the dispatch can trigger staking rewards
     * @param usePresetTxnId whether the dispatch's {@link TransactionBody} should include the expected txn id
     * @param customFeeCharging the custom fee charging strategy for the dispatch
     * @param propagateFeeChargingStrategy whether the dispatch's custom fee charging strategy should propagate
     * @return the options for the sub-dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> subDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Predicate<Key> keyVerifier,
            @NonNull final Set<Key> authorizingKeys,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StakingRewards stakingRewards,
            @NonNull final UsePresetTxnId usePresetTxnId,
            @NonNull final FeeCharging customFeeCharging,
            @NonNull final PropagateFeeChargingStrategy propagateFeeChargingStrategy) {
        return subDispatch(
                payerId,
                body,
                keyVerifier,
                authorizingKeys,
                streamBuilderType,
                stakingRewards,
                usePresetTxnId,
                customFeeCharging,
                propagateFeeChargingStrategy,
                EMPTY_METADATA);
    }

    /**
     * Same as {@link #subDispatch(AccountID, TransactionBody, Predicate, Set, Class, StakingRewards, UsePresetTxnId,
     * FeeCharging, PropagateFeeChargingStrategy)}, but lets the caller attach extra {@link DispatchMetadata} for the
     * handler that will execute the dispatch.
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param keyVerifier the key verifier to use for the dispatch
     * @param authorizingKeys the set of keys authorizing the dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param stakingRewards whether the dispatch can trigger staking rewards
     * @param usePresetTxnId whether the dispatch's {@link TransactionBody} should include the expected txn id
     * @param customFeeCharging the custom fee charging strategy for the dispatch
     * @param propagateFeeChargingStrategy whether the dispatch's custom fee charging strategy should propagate
     * @param extraMetadata metadata to pass to the dispatched handler, in addition to any this factory adds
     * @return the options for the sub-dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> subDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Predicate<Key> keyVerifier,
            @NonNull final Set<Key> authorizingKeys,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StakingRewards stakingRewards,
            @NonNull final UsePresetTxnId usePresetTxnId,
            @NonNull final FeeCharging customFeeCharging,
            @NonNull final PropagateFeeChargingStrategy propagateFeeChargingStrategy,
            @NonNull final DispatchMetadata extraMetadata) {
        requireNonNull(customFeeCharging);
        requireNonNull(propagateFeeChargingStrategy);
        requireNonNull(extraMetadata);
        final var category = switch (requireNonNull(stakingRewards)) {
            case ON -> TransactionCategory.SCHEDULED;
            case OFF -> TransactionCategory.CHILD;
        };
        final var metadata = switch (propagateFeeChargingStrategy) {
            case YES -> extraMetadata.with(CUSTOM_FEE_CHARGING, customFeeCharging);
            case NO -> extraMetadata;
        };
        return new DispatchOptions<>(
                Commit.WITH_PARENT,
                payerId,
                body,
                usePresetTxnId,
                keyVerifier,
                authorizingKeys,
                category,
                ConsensusThrottling.ON,
                streamBuilderType,
                ReversingBehavior.REVERSIBLE,
                NOOP_SIGNED_TX_CUSTOMIZER,
                metadata,
                customFeeCharging,
                null);
    }

    /**
     * Returns sub-dispatch options whose verifier evaluates a complete identity-scoped requirement.
     * The verifier is invoked once for each requirement, rather than once for each primitive key.
     *
     * @param <T> the stream builder type
     * @param payerId the account paying for the dispatch
     * @param body the transaction to dispatch
     * @param requirementVerifier the verifier of complete requirements
     * @param authorizingKeys the simple keys independently authorizing the dispatch
     * @param streamBuilderType the stream builder type
     * @param stakingRewards whether the dispatch can trigger staking rewards
     * @param usePresetTxnId whether to use a preset transaction ID
     * @param customFeeCharging the custom fee charging strategy
     * @param propagateFeeChargingStrategy whether to propagate the fee charging strategy
     * @return the sub-dispatch options
     */
    public static <T extends StreamBuilder> DispatchOptions<T> subDispatchWithRequirements(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final RequirementVerifier requirementVerifier,
            @NonNull final Set<Key> authorizingKeys,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StakingRewards stakingRewards,
            @NonNull final UsePresetTxnId usePresetTxnId,
            @NonNull final FeeCharging customFeeCharging,
            @NonNull final PropagateFeeChargingStrategy propagateFeeChargingStrategy) {
        return subDispatchWithRequirements(
                payerId,
                body,
                requirementVerifier,
                authorizingKeys,
                streamBuilderType,
                stakingRewards,
                usePresetTxnId,
                customFeeCharging,
                propagateFeeChargingStrategy,
                EMPTY_METADATA);
    }

    /**
     * Same as {@link #subDispatchWithRequirements(AccountID, TransactionBody, RequirementVerifier, Set, Class,
     * StakingRewards, UsePresetTxnId, FeeCharging, PropagateFeeChargingStrategy)}, but lets the caller attach extra
     * {@link DispatchMetadata} for the handler that will execute the dispatch.
     *
     * @param <T> the stream builder type
     * @param payerId the account paying for the dispatch
     * @param body the transaction to dispatch
     * @param requirementVerifier the verifier of complete requirements
     * @param authorizingKeys the simple keys independently authorizing the dispatch
     * @param streamBuilderType the stream builder type
     * @param stakingRewards whether the dispatch can trigger staking rewards
     * @param usePresetTxnId whether to use a preset transaction ID
     * @param customFeeCharging the custom fee charging strategy
     * @param propagateFeeChargingStrategy whether to propagate the fee charging strategy
     * @param extraMetadata metadata to pass to the dispatched handler, in addition to any this factory adds
     * @return the sub-dispatch options
     */
    public static <T extends StreamBuilder> DispatchOptions<T> subDispatchWithRequirements(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final RequirementVerifier requirementVerifier,
            @NonNull final Set<Key> authorizingKeys,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StakingRewards stakingRewards,
            @NonNull final UsePresetTxnId usePresetTxnId,
            @NonNull final FeeCharging customFeeCharging,
            @NonNull final PropagateFeeChargingStrategy propagateFeeChargingStrategy,
            @NonNull final DispatchMetadata extraMetadata) {
        requireNonNull(requirementVerifier);
        final var options = subDispatch(
                payerId,
                body,
                NO_AUTHORIZED_KEYS,
                authorizingKeys,
                streamBuilderType,
                stakingRewards,
                usePresetTxnId,
                customFeeCharging,
                propagateFeeChargingStrategy,
                extraMetadata);
        return new DispatchOptions<>(
                options.commit(),
                options.payerId(),
                options.body(),
                options.usePresetTxnId(),
                options.keyVerifier(),
                options.authorizingKeys(),
                options.category(),
                options.throttling(),
                options.streamBuilderType(),
                options.reversingBehavior(),
                options.signedTxCustomizer(),
                options.dispatchMetadata(),
                options.customFeeCharging(),
                requirementVerifier);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds.
     * <ul>
     *     <li>Dispatching an internal contract creation in the EVM.</li>
     * </ul>
     *
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @return the options for the sub-dispatch
     * @param <T> the type of stream builder to use for the dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer) {
        return stepDispatch(
                payerId, body, streamBuilderType, signedTxCustomizer, ReversingBehavior.REMOVABLE, EMPTY_METADATA);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds, using the given fee charging strategy.
     *
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @param customFeeCharging the custom fee charging strategy for the dispatch
     * @return the options for the sub-dispatch
     * @param <T> the type of stream builder to use for the dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final FeeCharging customFeeCharging) {
        return stepDispatch(
                payerId,
                body,
                streamBuilderType,
                signedTxCustomizer,
                ReversingBehavior.REMOVABLE,
                EMPTY_METADATA,
                customFeeCharging);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds.
     * <ul>
     *     <li>Dispatching an internal contract creation in the EVM.</li>
     * </ul>
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @param reversingBehavior the reversing behavior for the dispatch
     * @param metadata the metadata for the dispatch
     * @return the options for the sub-dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final ReversingBehavior reversingBehavior,
            @NonNull final DispatchMetadata metadata) {
        return stepDispatch(
                payerId,
                body,
                streamBuilderType,
                signedTxCustomizer,
                reversingBehavior,
                metadata,
                UNIVERSAL_NOOP_FEE_CHARGING);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds, using the given fee charging strategy.
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @param reversingBehavior the reversing behavior for the dispatch
     * @param metadata the metadata for the dispatch
     * @param customFeeCharging the custom fee charging strategy for the dispatch
     * @return the options for the sub-dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final ReversingBehavior reversingBehavior,
            @NonNull final DispatchMetadata metadata,
            @NonNull final FeeCharging customFeeCharging) {
        return new DispatchOptions<>(
                Commit.WITH_PARENT,
                payerId,
                body,
                UsePresetTxnId.NO,
                PREAUTHORIZED_KEYS,
                emptySet(),
                TransactionCategory.CHILD,
                ConsensusThrottling.OFF,
                streamBuilderType,
                reversingBehavior,
                signedTxCustomizer,
                metadata,
                customFeeCharging,
                null);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds.
     * <ul>
     *     <li>Charging a custom topic fee from inside the consensus service.</li>
     * </ul>
     *
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @return the options for the sub-dispatch
     * @param <T> the type of stream builder to use for the dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final DispatchMetadata metaData) {
        return stepDispatch(payerId, body, streamBuilderType, signedTxCustomizer, metaData, ConsensusThrottling.OFF);
    }

    /** Returns a parent business-logic dispatch with an explicit consensus throttling policy. */
    public static <T extends StreamBuilder> DispatchOptions<T> stepDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final DispatchMetadata metaData,
            @NonNull final ConsensusThrottling throttling) {
        return new DispatchOptions<>(
                Commit.WITH_PARENT,
                payerId,
                body,
                UsePresetTxnId.NO,
                PREAUTHORIZED_KEYS,
                emptySet(),
                TransactionCategory.CHILD,
                throttling,
                streamBuilderType,
                ReversingBehavior.REMOVABLE,
                signedTxCustomizer,
                metaData,
                UNIVERSAL_NOOP_FEE_CHARGING,
                null);
    }

    /**
     * returns options for a dispatch for atomic batch transaction
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param customFeeCharging the custom fee charging strategy for the dispatch
     * @param dispatchMetadata metadata with the inner txn bytes used for pre-handling
     * @return the options for the atomic batch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> atomicBatchDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final FeeCharging customFeeCharging,
            @NonNull final DispatchMetadata dispatchMetadata) {
        return new DispatchOptions<>(
                Commit.WITH_PARENT,
                payerId,
                body,
                UsePresetTxnId.NO,
                NO_AUTHORIZED_KEYS,
                emptySet(),
                TransactionCategory.BATCH_INNER,
                ConsensusThrottling.ON,
                streamBuilderType,
                ReversingBehavior.REVERSIBLE,
                NOOP_SIGNED_TX_CUSTOMIZER,
                dispatchMetadata,
                customFeeCharging,
                null);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds. This is used for hook dispatches that don't need to externalize a stream
     * builder.
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @return the options for the sub-dispatch
     * @param <T> the type of stream builder to use for the dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> hookDispatch(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType) {
        return stepDispatch(payerId, body, streamBuilderType, SUPPRESSING_SIGNED_TX_CUSTOMIZER);
    }

    /**
     * Returns options for a dispatch that is a step in the parent dispatch's business logic, but only appropriate
     * to externalize if the parent succeeds. This is used for hook dispatches.
     * <p>
     * The hook's code is chosen by the hook owner, and no transaction signature authorizes it; so no cryptographic
     * key counts as signed while it runs. Authority from contract ids and the hook owner's account still applies.
     *
     * @param <T> the type of stream builder to use for the dispatch
     * @param payerId the account to pay for the dispatch
     * @param body the transaction to dispatch
     * @param streamBuilderType the type of stream builder to use for the dispatch
     * @param signedTxCustomizer the customizer for the transaction
     * @param metadata the metadata for the dispatch
     * @return the options for the sub-dispatch
     */
    public static <T extends StreamBuilder> DispatchOptions<T> hookDispatchForExecution(
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            @NonNull final Class<T> streamBuilderType,
            @NonNull final StreamBuilder.SignedTxCustomizer signedTxCustomizer,
            @NonNull final DispatchMetadata metadata) {
        return stepDispatch(
                        payerId, body, streamBuilderType, signedTxCustomizer, ReversingBehavior.REVERSIBLE, metadata)
                .withNoAuthorizedKeys();
    }
}
