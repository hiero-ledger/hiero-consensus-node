// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.spi.workflows;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.entityid.EntityNumGenerator;
import com.hedera.node.app.spi.authorization.SystemPrivilege;
import com.hedera.node.app.spi.fees.ExchangeRateInfo;
import com.hedera.node.app.spi.fees.Fees;
import com.hedera.node.app.spi.fees.ResourcePriceCalculator;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.key.KeyVerifier;
import com.hedera.node.app.spi.records.BlockRecordInfo;
import com.hedera.node.app.spi.store.StoreFactory;
import com.hedera.node.app.spi.throttle.ThrottleAdviser;
import com.hedera.node.app.spi.validation.AttributeValidator;
import com.hedera.node.app.spi.validation.ExpiryValidator;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.config.data.LedgerConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.hiero.hapi.support.fees.FeeSchedule;

/**
 * Represents the context of a single {@code handle()}-call.
 * <p>
 * The information and functionality provided by a {@code HandleContext} is valid only for the duration of the call. It
 * can be grouped into five categories:
 * <ul>
 *     <li>Information about the transaction being handled, such as its consensus time, its body, and its category</li>
 *     <li>Configuration data and objects that depend on the current configuration</li>
 *     <li>Verification data, that has been assembled during pre-handle</li>
 *     <li>State related data and the possibility to rollback changes</li>
 *     <li>Data related to the record stream</li>
 *     <li>Functionality to dispatch preceding and child transactions</li>
 * </ul>
 */
@SuppressWarnings("UnusedReturnValue")
public interface HandleContext {
    /**
     * Category of the current transaction.
     */
    enum TransactionCategory {
        /**
         * A transaction submitted by a user via HAPI or by a node via {@link com.hedera.node.app.spi.AppContext.Gossip}.
         */
        USER,
        /**
         * An independent, top-level transaction that is executed before the user transaction.
         */
        PRECEDING,
        /**
         * A child transaction that is executed as part of a user transaction.
         */
        CHILD,
        /**
         * A transaction executed via the schedule service.
         */
        SCHEDULED,
        /**
         * A transaction submitted by Node for TSS service
         */
        NODE,
        /**
         * A child transaction submitted via atomic batch user transaction.
         */
        BATCH_INNER
    }

    /**
     * Enumerates the possible kinds of limits on preceding transaction records.
     */
    enum PrecedingTransactionCategory {
        /**
         * No limit on preceding transactions, true at genesis since there are no previous consensus
         * times to collide with.
         */
        UNLIMITED_CHILD_RECORDS,
        /**
         * The number of preceding transactions is limited by the number of nanoseconds between the
         * last-assigned consensus time and the current platform-assigned consensus time. (Or,
         * before block streams, even further artificially limited to three records for
         * backward compatibility.)
         */
        LIMITED_CHILD_RECORDS
    }

    /**
     * Metadata that can be attached to a dispatch.
     * This metadata is passed when dispatching a child transaction and can
     * be used to pass additional information to the targeted handlers.
     */
    class DispatchMetadata {
        public static final DispatchMetadata EMPTY_METADATA = new DispatchMetadata(Map.of());

        private final Map<Type, Object> metadata;

        /**
         * Constructs a new DispatchMetadata instance with the given metadata map.
         *
         * @param metadata the metadata map
         */
        public DispatchMetadata(@NonNull final Map<Type, Object> metadata) {
            this.metadata = requireNonNull(metadata);
        }

        /**
         * Creates an independently mutable copy of the given dispatch metadata.
         *
         * @param source the metadata to copy
         */
        public DispatchMetadata(@NonNull final DispatchMetadata source) {
            this.metadata = new HashMap<>(requireNonNull(source).metadata);
        }

        /**
         * Constructs a new DispatchMetadata instance with a single metadata entry.
         *
         * @param type the metadata key
         * @param value the metadata value
         */
        public DispatchMetadata(@NonNull final Type type, @NonNull Object value) {
            this.metadata = new HashMap<>(Map.of(type, value));
        }

        /**
         * Adds or updates a metadata entry.
         *
         * @param type the metadata key
         * @param value the metadata value
         */
        public <T> void putMetadata(@NonNull final Type type, @NonNull final T value) {
            metadata.put(type, value);
        }

        /**
         * Returns a copy of this metadata with the given entry added or updated. Unlike
         * {@link #putMetadata(Type, Object)} this never mutates the receiver, so it is safe to call on
         * {@link #EMPTY_METADATA}, whose backing map is immutable.
         *
         * @param type the metadata key
         * @param value the metadata value
         * @return a new instance including the given entry
         */
        public DispatchMetadata with(@NonNull final Type type, @NonNull final Object value) {
            requireNonNull(type);
            requireNonNull(value);
            final var copy = new HashMap<>(metadata);
            copy.put(type, value);
            return new DispatchMetadata(copy);
        }

        /**
         * Retrieves the metadata value associated with the given key.
         *
         * @param type the metadata key
         * @param javaType the Java type of the metadata value
         * @return the metadata value, if present
         */
        public <T> @Nullable T getMetadataIfPresent(@NonNull final Type type, @NonNull final Class<T> javaType) {
            requireNonNull(type);
            requireNonNull(javaType);
            final var v = metadata.get(type);
            if (v == null) {
                return null;
            } else {
                return javaType.cast(v);
            }
        }

        /**
         * Retrieves the metadata value associated with the given key.
         *
         * @param type the metadata key
         * @param javaType the Java type of the metadata value
         * @return the metadata value, if present
         */
        public <T> Optional<T> getMetadata(@NonNull final Type type, @NonNull final Class<T> javaType) {
            requireNonNull(type);
            requireNonNull(javaType);
            return Optional.ofNullable(metadata.get(type)).map(javaType::cast);
        }

        /**
         * Enumerates the possible types of dispatch metadata.
         */
        public enum Type {
            /**
             * The fixed fee of a transaction.
             */
            TRANSACTION_FIXED_FEE,
            /**
             * A fee charging strategy that should be used to customize further dispatches.
             */
            CUSTOM_FEE_CHARGING,
            /**
             * Whether a contract dispatch should externalize explicit writes with its slot usage traces.
             */
            EXPLICIT_WRITE_TRACING,
            /**
             * Batch inner transaction bytes. Used to pre-handle inner transaction while dispatching them.
             */
            INNER_TRANSACTION_BYTES,
            /**
             * A consumer of a callback to be invoked when a previously successful transaction is to be reverted because
             * a following transaction failed inside a batch.
             * This is used to ensure that all needed side effects (nonce updates, code delegations) are kept.
             */
            BATCH_ROLLBACK_CALLBACK_CONSUMER,
            /**
             * Metadata for a contract child dispatch executed by the native CLPR service.
             */
            CLPR_DISPATCH,
            /** Parent-owned network gas payments and remaining execution budget for CLPR. */
            CLPR_GAS_ACCOUNTING,
            /**
             * Boolean marker identifying the verifier call within a native CLPR transaction.
             */
            CLPR_VERIFIER,
            /**
             * The CLPR parent transaction whose successful gas reservation funds a verifier child dispatch.
             * Set by the app after capacity screening and passed only to the direct verifier child.
             */
            CLPR_GAS_RESERVATION,
            /** Caller-owned billed-gas report that remains available after child-dispatch rollback. */
            CONTRACT_GAS_USAGE,
            /**
             * The gas limits, as a {@code long[]}, of the hook calls a crypto transfer attempted before it failed, in
             * the order they ran. Set by the token service so the app can give back the gas it reserved for the hook
             * calls that never ran.
             */
            ATTEMPTED_HOOK_CALL_GAS_LIMITS,
            /**
             * Boolean marker set by the app when dispatching a trusted internal system transaction.
             * Never populate this from a submitted transaction or propagate it to child dispatches.
             */
            INTERNAL_SYSTEM_TRANSACTION,
            /**
             * An entity num to be created by transplant system transactions.
             */
            SYSTEM_TXN_CREATION_ENTITY_NUM,
            /**
             * The {@link com.hedera.hapi.node.base.TransactionID} of the atomic batch inner transaction a dispatch
             * belongs to, when that cannot be inferred from the dispatching stack; used to attribute the side effects
             * an inner transaction is replayed with after the batch has already unwound its savepoints.
             */
            ATTRIBUTED_BATCH_INNER_ID,
            /**
             * Marks a {@code CryptoUpdate} dispatched by the Hedera Account Service system contract to configure
             * an account's staking (HIP-1522). Such a dispatch may name a contract account, provided its body
             * carries staking fields only; see {@code CryptoUpdateHandler}.
             */
            ACCOUNT_SERVICE_STAKING_UPDATE
        }
    }

    /**
     * Returns the current consensus time.
     *
     * @return the current consensus time
     */
    @NonNull
    Instant consensusNow();

    /**
     * Returns the {@link TransactionBody}
     *
     * @return the {@code TransactionBody}
     */
    @NonNull
    TransactionBody body();

    /**
     * Gets the payer {@link AccountID}.
     *
     * @return the {@link AccountID} of the payer in this context
     */
    @NonNull
    AccountID payer();

    /**
     * Attempts to charge the payer in this context the given amount of tinybar.
     *
     * @param amount the amount to charge
     * @return true if the entire amount was successfully charged, false otherwise
     */
    default boolean tryToChargePayer(final long amount) {
        return tryToCharge(payer(), amount);
    }

    /**
     * Tries to charge the requested account in this context the given amount of tinybar,
     * distributing the fees proportionally to the active collection accounts.
     *
     * @param amount the amount to charge
     * @return true if the entire amount was successfully charged, false otherwise
     */
    boolean tryToCharge(AccountID accountId, long amount);

    /**
     * Tries to refund the requested account in this context the given amount of tinybar,
     * reclaiming the fees proportionally from the active collection accounts. This is
     * a best effort operation, and in some extremely unusual edge cases (like the fee
     * collection accounts themselves being debited in the transaction), may not refund
     * the full amount.
     *
     * @param amount the amount to refund.
     */
    void refundBestEffort(AccountID accountId, long amount);

    /** Refunds an extra handler charge through the same fee component and strategy as {@link #tryToCharge}. */
    void refundHandlerCharge(@NonNull AccountID accountId, long amount);

    /**
     * Refunds the requested account in this context the given amount of service fee.
     * @param accountId the account to refund
     * @param amount the amount to refund.
     */
    void refundServiceFee(@NonNull final AccountID accountId, final long amount);

    /**
     * Returns the current {@link Configuration} for the node.
     *
     * @return the {@code Configuration}
     */
    @NonNull
    Configuration configuration();

    /**
     * Returns the ledger id to surface in responses produced during this handle. By default this is the configured
     * ledger id, but implementations may override it with an externalized ledger id from state when one is available.
     *
     * @return the ledger id to surface from this handle
     */
    @NonNull
    default Bytes ledgerId() {
        return configuration().getConfigData(LedgerConfig.class).id();
    }

    /**
     * Returns the genesis-rooted TSS ledger id from this transaction's consensus state, or empty bytes
     * if it has not been established. Unlike {@link #ledgerId()}, this never falls back to the configured
     * network id, which cannot serve as a cryptographic trust anchor.
     *
     * @return the history ledger id in consensus state, or empty bytes
     */
    @NonNull
    Bytes historyLedgerId();

    /**
     * Returns information on current block and record file
     *
     * @return current BlockRecordInfo
     */
    @NonNull
    BlockRecordInfo blockRecordInfo();

    /**
     * Returns a {@link ResourcePriceCalculator} that provides functionality to calculate fees for transactions.
     *
     * @return the {@link ResourcePriceCalculator}
     */
    @NonNull
    ResourcePriceCalculator resourcePriceCalculator();

    /**
     * Gets a {@link ExchangeRateInfo} which provides information about the current exchange rate.
     *
     * @return The {@link ExchangeRateInfo} .
     */
    @NonNull
    ExchangeRateInfo exchangeRateInfo();

    /**
     * Returns an {@link EntityNumGenerator} that can be used to generate entity numbers.
     *
     * @return the entity number generator
     */
    EntityNumGenerator entityNumGenerator();

    /**
     * Returns the validator for attributes of entities created or updated by handlers.
     *
     * @return the validator for attributes
     */
    @NonNull
    AttributeValidator attributeValidator();

    /**
     * Returns the validator for expiry metadata (both explicit expiration times and auto-renew configuration) of
     * entities created or updated by handlers.
     *
     * @return the validator for expiry metadata
     */
    @NonNull
    ExpiryValidator expiryValidator();

    /**
     * Returns all (required and optional) keys of a nested transaction.
     *
     * @param nestedTxn the {@link TransactionBody} which keys are needed
     * @param payerForNested the payer for the nested transaction
     * @return the set of keys
     * @throws PreCheckException If there is a problem with the nested transaction
     */
    @NonNull
    TransactionKeys allKeysForTransaction(@NonNull TransactionBody nestedTxn, @NonNull AccountID payerForNested)
            throws PreCheckException;

    /**
     * Returns the {@link KeyVerifier} which can be used to verify signatures.
     *
     * @return the {@link KeyVerifier}
     */
    @NonNull
    KeyVerifier keyVerifier();

    /**
     * Checks whether the current transaction is a privileged transaction and the payer has sufficient rights.
     *
     * @return the {@code SystemPrivilege} of the current transaction
     */
    SystemPrivilege hasPrivilegedAuthorization();

    /**
     * Returns a {@link StoreFactory} that can create readable and writable stores as well as service APIs.
     *
     * @return the {@link StoreFactory}
     */
    @NonNull
    StoreFactory storeFactory();

    /**
     * Returns the information about the network this transaction is being handled in.
     *
     * @return the network information
     */
    @NonNull
    NetworkInfo networkInfo();

    /**
     * Dispatches the fee calculation for a child transaction (that might then be dispatched), with
     * an optional override {@link SignatureMap} whose serialized size replaces the context-derived
     * value when computing fees. Pass {@code null} for {@code overrideSignatureMap} to preserve
     * existing behavior.
     *
     * <p>The override payer id still matters for this purpose, because a transaction can add
     * state whose lifetime is scoped to a payer account (the main current example is a
     * {@link HederaFunctionality#CRYPTO_APPROVE_ALLOWANCE} dispatch).
     *
     * @param txBody the {@link TransactionBody} of the child transaction to compute fees for
     * @param syntheticPayerId the child payer
     * @param computeDispatchFeesAsTopLevel for mono fidelity, whether to compute fees as a top-level transaction
     * @param overrideSignatureMap when non-null, the serialized size of this map is used instead of the
     *                             context-derived signature map size
     * @return the calculated fees
     */
    Fees dispatchComputeFees(
            @NonNull TransactionBody txBody,
            @NonNull AccountID syntheticPayerId,
            @NonNull ComputeDispatchFeesAsTopLevel computeDispatchFeesAsTopLevel,
            @Nullable SignatureMap overrideSignatureMap);

    /**
     * Dispatches a child transaction with the given options.
     *
     * @param options the options to use
     * @param <T> the type of the stream builder
     * @return the stream builder of the child transaction
     */
    <T extends StreamBuilder> T dispatch(@NonNull DispatchOptions<T> options);

    /**
     * Returns the current {@link SavepointStack}.
     *
     * @return the current {@code TransactionStack}
     */
    @NonNull
    SavepointStack savepointStack();

    /**
     * Returns the {@link ThrottleAdviser} for this transaction, which provides information about throttles.
     *
     * @return the {@link ThrottleAdviser} for this transaction
     */
    @NonNull
    ThrottleAdviser throttleAdviser();

    /**
     * A stack of savepoints.
     *
     * <p>A new savepoint can be created manually. In addition, a new entry is added to the savepoint stack every time
     * a child transaction is dispatched and executed successfully. The transaction stack allows to rollback an
     * arbitrary number of transactions. Please be aware that rolling back a child transaction will also rollbacks all
     * state changes that were introduced afterward.
     */
    interface SavepointStack {
        /**
         * Create a savepoint manually.
         * <p>
         * This method will add a new entry to the savepoint stack. A subsequent rollback will roll back all state
         * changes that were introduced after the savepoint was added.
         */
        void createSavepoint();

        /**
         * Creates a savepoint like {@link #createSavepoint()} that holds at most {@code maxChildRecords} child
         * records, or fewer if the current savepoint has less capacity. While it is the current savepoint, a
         * dispatch that would exceed this limit fails with {@code MAX_CHILD_RECORDS_EXCEEDED}.
         *
         * @param maxChildRecords the maximum number of child records the savepoint holds
         */
        void createSavepoint(int maxChildRecords);

        /**
         * Returns the number of child records the current savepoint can still hold. A dispatch that needs more
         * fails with {@code MAX_CHILD_RECORDS_EXCEEDED}.
         *
         * @return the remaining child record capacity
         */
        int childRecordCapacity();

        /**
         * Commits all changes since the last savepoint.
         *
         * @throws IllegalStateException if the savepoint stack is empty
         */
        void commit();

        /**
         * Rolls back the changes up until the last savepoint.
         *
         * @throws IllegalStateException if the savepoint stack is empty
         */
        void rollback();

        /** Rolls back application effects while retaining finalized child resource usage in the enclosing savepoint. */
        void rollbackPreservingThrottleUsage();

        /**
         * Returns the depth of the savepoint stack.
         *
         * @return the depth of the savepoint stack
         */
        int depth();

        /**
         * Returns a record builder for the given record builder subtype.
         *
         * @param recordBuilderClass the record type
         * @param <T> the record type
         * @return a builder for the given record type
         * @throws NullPointerException if {@code recordBuilderClass} is {@code null}
         * @throws IllegalArgumentException if the record builder type is unknown to the app
         */
        @NonNull
        <T extends StreamBuilder> T getBaseBuilder(@NonNull Class<T> recordBuilderClass);

        /**
         * Adds a child record builder to the list of record builders. If the current {@link HandleContext} (or any parent
         * context) is rolled back, all child record builders will be reverted.
         *
         * @param <T> the record type
         * @param recordBuilderClass the record type
         * @param functionality the functionality of the record
         * @return the new child record builder
         * @throws NullPointerException if {@code recordBuilderClass} is {@code null}
         * @throws IllegalArgumentException if the record builder type is unknown to the app
         */
        @NonNull
        <T> T addChildRecordBuilder(@NonNull Class<T> recordBuilderClass, @NonNull HederaFunctionality functionality);

        /**
         * Adds a removable child record builder to the list of record builders. Unlike a regular child record builder,
         * a removable child record builder is removed, if the current {@link HandleContext} (or any parent context) is
         * rolled back.
         *
         * @param <T> the record type
         * @param recordBuilderClass the record type
         * @param functionality the functionality of the record
         * @return the new child record builder
         * @throws NullPointerException if {@code recordBuilderClass} is {@code null}
         * @throws IllegalArgumentException if the record builder type is unknown to the app
         */
        @NonNull
        <T> T addRemovableChildRecordBuilder(
                @NonNull Class<T> recordBuilderClass, @NonNull HederaFunctionality functionality);

        /**
         * For each stream builder in this stack other than the base builder, invokes the given consumer
         * with the builder cast to the given type.
         *
         * @param builderClass the type to cast the builders to
         * @param consumer     the consumer to invoke
         * @param <T>          the type to cast the builders to
         */
        <T> void forEachNonBaseBuilder(@NonNull Class<T> builderClass, @NonNull Consumer<T> consumer);

        /**
         * Registers an action to run if the changes made so far in the current savepoint are rolled back. Like those
         * changes, the action moves into the enclosing savepoint when this one commits, including the savepoint of
         * the parent dispatch when this stack commits; so it runs if any savepoint holding the changes is rolled
         * back, and is discarded once they are committed at the root.
         *
         * @param action the action to run on rollback
         */
        void onRollback(@NonNull Runnable action);

        /**
         * Attaches a value to this stack under the given type. Until it is detached, {@link #findInLineage(Class)}
         * returns it from this stack and from the stacks of all dispatches made from it, directly or indirectly.
         *
         * @param type the type to attach the value under
         * @param value the value
         * @param <T> the type of the value
         * @throws IllegalStateException if a value of this type is already attached to this stack
         */
        <T> void attach(@NonNull Class<T> type, @NonNull T value);

        /**
         * Detaches the value of the given type from this stack, if one is attached.
         *
         * @param type the type of the value
         */
        void detach(@NonNull Class<?> type);

        /**
         * Returns the value of the given type attached to this stack or, failing that, to the nearest stack of a
         * dispatch enclosing this one.
         *
         * @param type the type of the value
         * @param <T> the type of the value
         * @return the value, or {@code null} if no stack in this lineage has one attached
         */
        @Nullable
        <T> T findInLineage(@NonNull Class<T> type);
    }

    /**
     * Gets the pre-paid rewards for the current transaction. This can be non-empty for scheduled transactions.
     * Since we use the parent record finalizer to finalize schedule transactions, we need to deduct any paid staking rewards
     * already happened in the parent transaction.
     *
     * @return the paid rewards
     */
    @NonNull
    Map<AccountID, Long> dispatchPaidRewards();

    /**
     * Returns the {@link NodeInfo} for the node this transaction is created from.
     *
     * @return the node info
     */
    NodeInfo creatorInfo();

    /**
     * Whether a dispatch should be throttled at consensus. True for everything except certain dispatches
     * internal to the EVM which are only constrained by gas.
     */
    enum ConsensusThrottling {
        ON,
        OFF
    }

    /**
     * Metadata that can be attached to a dispatch.
     * This metadata is passed when dispatching a child transaction and can
     * be used to pass additional information to the targeted handlers.
     */
    DispatchMetadata dispatchMetadata();

    /**
     * Returns the gas price in tiny cents.
     * @return the gas price in tiny cents
     */
    long getGasPriceInTinycents();

    /**
     * Returns the simple fees schedule.
     * @return the simple fees schedule
     */
    @NonNull
    FeeSchedule simpleFeesSchedule();
}
