// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.dispatch;

import static com.hedera.hapi.node.base.HederaFunctionality.ATOMIC_BATCH;
import static com.hedera.hapi.node.base.ResponseCodeEnum.DUPLICATE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_TX_FEE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_PAYER_ACCOUNT_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_PAYER_SIGNATURE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_DELETED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.util.HapiUtils.isHollow;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.BATCH_INNER;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.NODE;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.SCHEDULED;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.state.HederaRecordCache.DuplicateCheckResult.NO_DUPLICATE;
import static com.hedera.node.app.state.HederaRecordCache.DuplicateCheckResult.OTHER_NODE;
import static com.hedera.node.app.state.HederaRecordCache.DuplicateCheckResult.SAME_NODE;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newCreatorError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newGenesisWaiver;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newPayerDuplicateError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newPayerUniqueError;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.NODE_DUE_DILIGENCE_FAILURE;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.SO_FAR_SO_GOOD;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.fees.AppFeeCharging;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.signature.DefaultKeyVerifier;
import com.hedera.node.app.spi.fees.FeeCharging;
import com.hedera.node.app.spi.fees.Fees;
import com.hedera.node.app.spi.key.KeyRequirement;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.ComputeDispatchFeesAsTopLevel;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.workflows.TransactionChecker;
import com.hedera.node.app.workflows.handle.Dispatch;
import com.hedera.node.config.data.HederaConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * A class that reports errors that occurred during the processing of a transaction.
 * This includes the creator error, the payer error, and whether the payer was unable to pay the service fee.
 * It also records whether the transaction is a duplicate.
 */
@Singleton
public class DispatchValidator {
    private final HederaRecordCache recordCache;
    private final TransactionChecker transactionChecker;
    private final AppFeeCharging feeCharging;

    /**
     * Decides whether a NODE-category dispatch with a non-node-controlled payer must be rejected. A live consensus node
     * enforces this; the in-process standalone transaction executor binds a no-op. Encapsulated behind a policy object
     * so this validator does not need to know why the standalone executor is exempt, only whether to reject.
     */
    private final NodeControlledPayerGuard nodeControlledPayerGuard;

    @Nullable
    private final AtomicBoolean systemEntitiesCreatedFlag;

    /**
     * Creates an error reporter with the given dependencies.
     *
     * @param recordCache the record cache
     * @param transactionChecker the transaction checker
     * @param feeCharging the fee-charging strategy
     * @param systemEntitiesCreatedFlag the genesis system-entities-created flag (present only on a genesis boot)
     * @param nodeControlledPayerGuard the NODE-category foreign-payer guard for this component
     */
    @Inject
    public DispatchValidator(
            @NonNull final HederaRecordCache recordCache,
            @NonNull final TransactionChecker transactionChecker,
            @NonNull final AppFeeCharging feeCharging,
            @Nullable final AtomicBoolean systemEntitiesCreatedFlag,
            @NonNull final NodeControlledPayerGuard nodeControlledPayerGuard) {
        this.recordCache = requireNonNull(recordCache);
        this.transactionChecker = requireNonNull(transactionChecker);
        this.feeCharging = requireNonNull(feeCharging);
        this.systemEntitiesCreatedFlag = systemEntitiesCreatedFlag;
        this.nodeControlledPayerGuard = requireNonNull(nodeControlledPayerGuard);
    }

    /**
     * Reports an error for the given dispatch. This first checks if there is a creator error, and if so, returns it.
     * Otherwise, checks signatures for non-hollow payer. Also checks if the user transaction is duplicate and if payer
     * can pay the fees.
     *
     * @param dispatch the dispatch
     * @return the error report
     */
    public FeeCharging.Validation validateFeeChargingScenario(@NonNull final Dispatch dispatch) {
        if (systemEntitiesCreatedFlag != null && !systemEntitiesCreatedFlag.get()) {
            return newGenesisWaiver(dispatch.creatorInfo().accountId());
        }
        // A NODE-category dispatch skips payer-signature verification below, so its payer MUST be node-controlled.
        // Any other payer means a node is charging a foreign account it never authorized; treat it as a node
        // due-diligence failure so the creator node is charged instead of the named payer. Genesis is already waived
        // above. The guard enforces this on a live consensus node and is a no-op in the standalone executor, which
        // legitimately dispatches NODE transactions with a caller-chosen payer.
        if (nodeControlledPayerGuard.rejectsForeignNodePayer(dispatch)) {
            return newCreatorError(dispatch.creatorInfo().accountId(), INVALID_PAYER_ACCOUNT_ID);
        }
        final var creatorError = creatorErrorIfKnown(dispatch);
        if (creatorError != null) {
            return newCreatorError(dispatch.creatorInfo().accountId(), creatorError);
        }
        if (dispatch.txnCategory() == USER && isContract(dispatch.readableStoreFactory(), dispatch.payerId())) {
            return newCreatorError(dispatch.creatorInfo().accountId(), PAYER_ACCOUNT_NOT_FOUND);
        }
        final var payer = getPayerAccount(dispatch.readableStoreFactory(), dispatch.payerId(), dispatch.txnCategory());
        final var category = dispatch.txnCategory();
        // Check payer signature for all batch inner transactions, scheduled, and user transactions
        final var requiresPayerSig = category == SCHEDULED || category == USER || category == BATCH_INNER;
        if (requiresPayerSig) {
            // A hollow payer has no key to verify against; it is authorized by a signature from the key behind
            // its alias. Ingest checks that signature, but a transaction can reach consensus without passing
            // any node's ingest, so it must be verified here, before the payer is charged
            final var verification = isHollow(payer)
                    ? dispatch.keyVerifier().verificationFor(payer.alias())
                    : dispatch.keyVerifier()
                            .verificationFor(KeyRequirement.forAccount(payer.accountIdOrThrow(), payer.keyOrThrow()));
            if (verification.failed()) {
                return newCreatorError(dispatch.creatorInfo().accountId(), INVALID_PAYER_SIGNATURE);
            }
        }
        final var duplicateCheckResult = category != USER && category != NODE && category != BATCH_INNER
                ? NO_DUPLICATE
                : recordCache.hasDuplicate(
                        dispatch.txnInfo().txBody().transactionIDOrThrow(),
                        dispatch.creatorInfo().nodeId());
        return switch (duplicateCheckResult) {
            case NO_DUPLICATE -> {
                // An atomic batch is only as valid as its inner transactions, and ingest checks each of them against
                // the same state the batch is about to run on. So before any inner runs, repeat those per-inner checks
                // here; an inner that fails one is a batch the submitting node should have rejected, and the node is
                // charged for it as for any other due-diligence failure. (An inner that fails later, while the batch
                // runs, was made to fail by an earlier inner and is the batch payer's problem, not the node's.)
                // Only a batch that is about to run has its inners checked: a duplicate batch never runs them, and a
                // copy re-sent through other nodes must charge its payer as any other duplicate does, not each node
                // for an inner that the first copy made fail.
                final var innerCreatorError = innerCreatorErrorIfKnown(dispatch);
                yield innerCreatorError != null
                        ? newCreatorError(dispatch.creatorInfo().accountId(), innerCreatorError)
                        : getFinalPayerValidation(payer, DuplicateStatus.NO_DUPLICATE, dispatch);
            }
            case SAME_NODE -> newCreatorError(dispatch.creatorInfo().accountId(), DUPLICATE_TRANSACTION);
            case OTHER_NODE -> getFinalPayerValidation(payer, DuplicateStatus.DUPLICATE, dispatch);
        };
    }

    /**
     * Checks payer solvency for Schedule and User transactions. If the payer is a super-user, it will not be checked.
     *
     * @param payer the payer account
     * @param duplicateStatus whether the transaction is a duplicate
     * @param dispatch the dispatch
     * @return the error report
     */
    @NonNull
    private FeeCharging.Validation getFinalPayerValidation(
            @NonNull final Account payer,
            @NonNull final DuplicateStatus duplicateStatus,
            @NonNull final Dispatch dispatch) {
        final var creatorId = dispatch.creatorInfo().accountId();
        final boolean isDuplicate = duplicateStatus == DuplicateStatus.DUPLICATE;
        final var validation = dispatch.feeChargingOrElse(feeCharging)
                .validate(
                        payer,
                        creatorId,
                        dispatch.fees(),
                        dispatch.txnInfo().txBody(),
                        isDuplicate,
                        dispatch.txnInfo().functionality(),
                        dispatch.txnCategory());
        if (validation.maybeErrorStatus() != null) {
            return validation;
        }
        return switch (duplicateStatus) {
            case DUPLICATE -> newPayerDuplicateError(creatorId, payer);
            case NO_DUPLICATE ->
                dispatch.preHandleResult().status() == SO_FAR_SO_GOOD
                        ? validation
                        : newPayerUniqueError(
                                creatorId, payer, dispatch.preHandleResult().responseCode());
        };
    }

    /**
     * Returns the response code if there is any error in pre-handle. If there is no error, checks the
     * transaction expiry.
     *
     * @param dispatch the dispatch
     * @return the response code
     */
    @Nullable
    private ResponseCodeEnum creatorErrorIfKnown(@NonNull final Dispatch dispatch) {
        final var preHandleResult = dispatch.preHandleResult();
        return switch (preHandleResult.status()) {
            case NODE_DUE_DILIGENCE_FAILURE -> preHandleResult.responseCode();
            case SO_FAR_SO_GOOD -> getExpiryError(dispatch);
            case UNKNOWN_FAILURE, PAYER_UNWILLING_OR_UNABLE_TO_PAY_SERVICE_FEE, PRE_HANDLE_FAILURE -> null;
        };
    }

    /**
     * For a top-level atomic batch, returns the first status with which one of its inner transactions fails a check
     * the submitting node must have passed it through at ingest; or null if every inner passes them all, or the
     * dispatch is not a top-level atomic batch.
     * <p>
     * Each inner is checked on its own against the state the batch starts from, exactly as ingest checks it: the
     * pre-handle result (recomputed at handle time, so it reflects that state), the timebox, that the payer exists
     * and is neither deleted nor a contract, the payer signature, a duplicate submitted by the same node, and the
     * payer's solvency for that inner's fees, including that its offered fee covers them. The fees are computed the
     * way the inner's own dispatch computes them, so the two agree.
     *
     * @param dispatch the dispatch
     * @return the status of the first inner that fails an ingest-level check, or null if none does
     */
    @Nullable
    private ResponseCodeEnum innerCreatorErrorIfKnown(@NonNull final Dispatch dispatch) {
        if (dispatch.txnCategory() != USER || dispatch.txnInfo().functionality() != ATOMIC_BATCH) {
            return null;
        }
        final var innerResults = dispatch.preHandleResult().innerResults();
        if (innerResults == null) {
            return null;
        }
        final var creatorInfo = dispatch.creatorInfo();
        final var accountStore = dispatch.readableStoreFactory().readableStore(ReadableAccountStore.class);
        final var hederaConfig = dispatch.config().getConfigData(HederaConfig.class);
        for (final var innerResult : innerResults) {
            if (innerResult.status() == NODE_DUE_DILIGENCE_FAILURE) {
                return innerResult.responseCode();
            }
            final var txInfo = innerResult.txInfo();
            if (txInfo == null) {
                continue;
            }
            final var body = txInfo.txBody();
            try {
                transactionChecker.checkTimeBox(
                        body, dispatch.consensusNow(), TransactionChecker.RequireMinValidLifetimeBuffer.NO);
            } catch (PreCheckException e) {
                return e.responseCode();
            }
            final var payerId = txInfo.payerID();
            final var payer = accountStore.getAccountById(payerId);
            if (payer == null) {
                return PAYER_ACCOUNT_NOT_FOUND;
            } else if (payer.deleted()) {
                return PAYER_ACCOUNT_DELETED;
            } else if (payer.smartContract()) {
                return PAYER_ACCOUNT_NOT_FOUND;
            }
            // A hollow inner payer's alias signature is checked when the inner itself is dispatched
            if (!isHollow(payer)) {
                final var verifier = new DefaultKeyVerifier(hederaConfig, innerResult.getVerificationResults());
                if (verifier.verificationFor(payer.keyOrThrow()).failed()) {
                    return INVALID_PAYER_SIGNATURE;
                }
            }
            final var duplicateCheckResult =
                    recordCache.hasDuplicate(body.transactionIDOrThrow(), creatorInfo.nodeId());
            if (duplicateCheckResult == SAME_NODE) {
                return DUPLICATE_TRANSACTION;
            }
            // Ingest computes the same fees for the inner, so a body whose fees cannot be computed would have
            // failed there too; report it as the node's error instead of letting it escape the dispatch
            final Fees fees;
            try {
                fees = dispatch.handleContext()
                        .dispatchComputeFees(body, payerId, ComputeDispatchFeesAsTopLevel.YES, txInfo.signatureMap());
            } catch (HandleException e) {
                return e.getStatus();
            }
            final var validation = feeCharging.validate(
                    payer,
                    creatorInfo.accountId(),
                    // Ingest compares the offered fee and the payer balance against the fees without the service
                    // component, so do the same here; otherwise an inner that ingest accepts could be rejected
                    fees.withoutServiceComponent(),
                    body,
                    duplicateCheckResult == OTHER_NODE,
                    txInfo.functionality(),
                    // Validate as ingest does, which treats each inner as a top-level transaction (including the
                    // check that the offered fee covers the fees), so that a failure here is exactly one that the
                    // submitting node should have caught
                    USER);
            // Only a failure the submitting node should have caught is the node's error. A payer whose balance
            // dropped after ingest below the node fee is charged by the inner's own dispatch, as a top-level
            // transaction would be; but an offered fee below the fees stays the node's error, since the inner's
            // own dispatch does not check it.
            final var status = validation.maybeErrorStatus();
            if (status != null && (!validation.creatorDidDueDiligence() || status == INSUFFICIENT_TX_FEE)) {
                return status;
            }
        }
        return null;
    }

    /**
     * Checks the transaction expiry only for user transactions. If the transaction is expired, returns the response code.
     *
     * @param dispatch the dispatch
     * @return the response code
     */
    @Nullable
    private ResponseCodeEnum getExpiryError(final @NonNull Dispatch dispatch) {
        if (dispatch.txnCategory() != USER && dispatch.txnCategory() != NODE && dispatch.txnCategory() != BATCH_INNER) {
            return null;
        }
        try {
            transactionChecker.checkTimeBox(
                    dispatch.txnInfo().txBody(),
                    dispatch.consensusNow(),
                    TransactionChecker.RequireMinValidLifetimeBuffer.NO);
        } catch (PreCheckException e) {
            return e.responseCode();
        }
        return null;
    }

    /**
     * Returns the payer account for the given account ID. For the user transaction, the account should not be null,
     * deleted, or a smart contract. For the scheduled transaction, the account should not be null or a smart contract,
     * can be deleted.
     * For the child and preceding transactions, the payer account can be null. Because the payer for contract
     * operations can be a token address.
     *
     * @param storeFactory the store factory
     * @param accountID the account ID
     * @param category the transaction category
     * @return the payer account
     */
    private Account getPayerAccount(
            @NonNull final ReadableStoreFactory storeFactory,
            @NonNull final AccountID accountID,
            @NonNull final HandleContext.TransactionCategory category) {
        final var accountStore = storeFactory.readableStore(ReadableAccountStore.class);
        final var account = accountStore.getAccountById(accountID);
        return switch (category) {
            case USER, NODE, BATCH_INNER -> {
                if (account == null) {
                    throw new IllegalStateException(
                            String.format("Category %s payer account with id %s does not exists", category, accountID));
                }
                if (account.deleted()) {
                    throw new IllegalStateException(
                            String.format("Category %s payer account with id %s is deleted", category, accountID));
                }
                if (account.smartContract()) {
                    throw new IllegalStateException(String.format(
                            "Category %s payer account with id %s is a smart contract", category, accountID));
                }
                yield account;
            }
            case CHILD, PRECEDING, SCHEDULED -> {
                if (account == null) {
                    throw new IllegalStateException(
                            "Category " + category + " payer account should have been rejected " + account);
                }
                yield account;
            }
        };
    }

    private static boolean isContract(
            @NonNull final ReadableStoreFactory storeFactory, @NonNull final AccountID accountId) {
        final var account =
                storeFactory.readableStore(ReadableAccountStore.class).getAccountById(accountId);
        return account != null && account.smartContract();
    }

    /**
     * Enumerates whether the transaction is a duplicate.
     */
    public enum DuplicateStatus {
        /**
         * The transaction is a duplicate.
         */
        DUPLICATE,
        /**
         * The transaction is not a duplicate.
         */
        NO_DUPLICATE
    }

    /**
     * Enumerates if the offered fee should be checked. The fee should be checked in solvency preCheck only
     * for user and scheduled transaction categories. It will be skipped for child and preceding
     * transactions.
     */
    public enum OfferedFeeCheck {
        /**
         * The offered fee should be checked.
         */
        CHECK_OFFERED_FEE,
        /**
         * The offered fee check should be skipped.
         */
        SKIP_OFFERED_FEE_CHECK
    }

    /**
     * Enumerates whether the payer can pay the service fee. This status is set in the validation report
     * generated by TransactionValidator. If the payer cannot pay service fee.
     */
    public enum ServiceFeeStatus {
        /**
         * The payer can pay the service fee.
         */
        CAN_PAY_SERVICE_FEE,
        /**
         * The payer cannot pay the service fee, we charge all fees except service fees.
         */
        UNABLE_TO_PAY_SERVICE_FEE
    }

    /**
     * Enumerates whether the workflow is an ingest or not ingest workflow.
     */
    public enum WorkflowCheck {
        INGEST,
        NOT_INGEST
    }
}
