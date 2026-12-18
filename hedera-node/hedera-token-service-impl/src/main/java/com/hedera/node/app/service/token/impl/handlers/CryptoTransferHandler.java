// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.token.impl.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.node.base.SubType.DEFAULT;
import static com.hedera.hapi.node.base.SubType.TOKEN_FUNGIBLE_COMMON;
import static com.hedera.hapi.node.base.SubType.TOKEN_FUNGIBLE_COMMON_WITH_CUSTOM_FEES;
import static com.hedera.hapi.node.base.SubType.TOKEN_NON_FUNGIBLE_UNIQUE;
import static com.hedera.hapi.node.base.SubType.TOKEN_NON_FUNGIBLE_UNIQUE_WITH_CUSTOM_FEES;
import static com.hedera.node.app.hapi.utils.CommonUtils.clampedAdd;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.EvmHookCall;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.HookCall;
import com.hedera.hapi.node.base.NftTransfer;
import com.hedera.hapi.node.base.SubType;
import com.hedera.hapi.node.base.TokenID;
import com.hedera.hapi.node.base.TokenTransferList;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.state.token.Nft;
import com.hedera.hapi.node.state.token.Token;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.service.token.ReadableNftStore;
import com.hedera.node.app.service.token.ReadableTokenRelationStore;
import com.hedera.node.app.service.token.ReadableTokenStore;
import com.hedera.node.app.service.token.impl.handlers.transfer.TransferContextImpl;
import com.hedera.node.app.service.token.impl.handlers.transfer.TransferExecutor;
import com.hedera.node.app.service.token.impl.handlers.transfer.hooks.HookCallsFactory;
import com.hedera.node.app.service.token.impl.validators.CryptoTransferValidator;
import com.hedera.node.app.service.token.records.CryptoTransferStreamBuilder;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.app.spi.workflows.TransactionHandler;
import com.hedera.node.app.spi.workflows.WarmupContext;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.config.data.AccountsConfig;
import com.hedera.node.config.data.HooksConfig;
import com.hedera.node.config.data.LedgerConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Objects;
import java.util.function.LongUnaryOperator;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * This class contains all workflow-related functionality regarding {@link
 * HederaFunctionality#CRYPTO_TRANSFER}.
 */
@Singleton
public class CryptoTransferHandler extends TransferExecutor implements TransactionHandler {
    private final CryptoTransferValidator validator;
    private final boolean enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments;

    /**
     * Summary of hook usage and total gas.
     */
    public record HookInfo(int numHookInvocations, long totalGasLimitOfHooks) {
        public static final HookInfo NO_HOOKS = new HookInfo(0, 0L);
    }

    /**
     * Default constructor for injection.
     *
     * @param validator the validator to use to validate the transaction
     */
    @Inject
    public CryptoTransferHandler(
            @NonNull final CryptoTransferValidator validator,
            @NonNull final HookCallsFactory hookCallsFactory,
            @NonNull final EntityIdFactory entityIdFactory) {
        this(validator, true, hookCallsFactory, entityIdFactory);
    }

    /**
     * Constructor for injection with the option to enforce mono-service restrictions on auto-creation custom fee.
     *
     * @param validator the validator to use to validate the transaction
     * @param enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments whether to enforce mono-service restrictions
     */
    public CryptoTransferHandler(
            @NonNull final CryptoTransferValidator validator,
            final boolean enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments,
            @NonNull final HookCallsFactory hookCallsFactory,
            @NonNull final EntityIdFactory entityIdFactory) {
        super(validator, hookCallsFactory, entityIdFactory);
        this.validator = validator;
        this.enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments =
                enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments;
    }

    @Override
    public void preHandle(@NonNull final PreHandleContext context) throws PreCheckException {
        requireNonNull(context);
        final var op = context.body().cryptoTransferOrThrow();
        preHandle(context, op);
    }

    @Override
    public void pureChecks(@NonNull final PureChecksContext context) throws PreCheckException {
        requireNonNull(context);
        final var txn = context.body();
        requireNonNull(txn);
        final var op = txn.cryptoTransfer();
        validateTruePreCheck(op != null, INVALID_TRANSACTION_BODY);
        validator.pureChecks(op);
    }

    @Override
    public void warm(@NonNull final WarmupContext context) {
        requireNonNull(context);

        final ReadableAccountStore accountStore = context.createStore(ReadableAccountStore.class);
        final ReadableTokenStore tokenStore = context.createStore(ReadableTokenStore.class);
        final ReadableNftStore nftStore = context.createStore(ReadableNftStore.class);
        final ReadableTokenRelationStore tokenRelationStore = context.createStore(ReadableTokenRelationStore.class);
        final CryptoTransferTransactionBody op = context.body().cryptoTransferOrThrow();

        // warm all accounts from the transfer list
        final TransferList transferList = op.transfersOrElse(TransferList.DEFAULT);
        transferList.accountAmounts().stream()
                .map(AccountAmount::accountID)
                .filter(Objects::nonNull)
                .forEach(accountStore::warm);

        // warm all token-data from the token transfer list
        final List<TokenTransferList> tokenTransfers = op.tokenTransfers();
        tokenTransfers.stream().filter(TokenTransferList::hasToken).forEach(tokenTransferList -> {
            final TokenID tokenID = tokenTransferList.tokenOrThrow();
            final Token token = tokenStore.get(tokenID);
            final AccountID treasuryID = token == null ? null : token.treasuryAccountId();
            if (treasuryID != null) {
                accountStore.warm(treasuryID);
            }
            for (final AccountAmount amount : tokenTransferList.transfers()) {
                amount.ifAccountID(accountID -> tokenRelationStore.warm(accountID, tokenID));
            }
            for (final NftTransfer nftTransfer : tokenTransferList.nftTransfers()) {
                warmNftTransfer(accountStore, tokenStore, nftStore, tokenRelationStore, tokenID, nftTransfer);
            }
        });
    }

    private void warmNftTransfer(
            @NonNull final ReadableAccountStore accountStore,
            @NonNull final ReadableTokenStore tokenStore,
            @NonNull final ReadableNftStore nftStore,
            @NonNull final ReadableTokenRelationStore tokenRelationStore,
            @NonNull final TokenID tokenID,
            @NonNull final NftTransfer nftTransfer) {
        // warm sender
        nftTransfer.ifSenderAccountID(senderAccountID -> {
            final Account sender = accountStore.getAliasedAccountById(senderAccountID);
            if (sender != null) {
                sender.ifHeadNftId(nftStore::warm);
            }
            tokenRelationStore.warm(senderAccountID, tokenID);
        });

        // warm receiver
        nftTransfer.ifReceiverAccountID(receiverAccountID -> {
            final Account receiver = accountStore.getAliasedAccountById(receiverAccountID);
            if (receiver != null) {
                receiver.ifHeadTokenId(headTokenID -> {
                    tokenRelationStore.warm(receiverAccountID, headTokenID);
                    tokenStore.warm(headTokenID);
                });
                receiver.ifHeadNftId(nftStore::warm);
            }
            tokenRelationStore.warm(receiverAccountID, tokenID);
        });

        // warm neighboring NFTs
        final Nft nft = nftStore.get(tokenID, nftTransfer.serialNumber());
        if (nft != null) {
            nft.ifOwnerPreviousNftId(nftStore::warm);
            nft.ifOwnerNextNftId(nftStore::warm);
        }
    }

    @Override
    public void handle(@NonNull final HandleContext context) throws HandleException {
        requireNonNull(context);
        final var txn = context.body();
        final var op = txn.cryptoTransferOrThrow();

        final var ledgerConfig = context.configuration().getConfigData(LedgerConfig.class);
        final var accountsConfig = context.configuration().getConfigData(AccountsConfig.class);
        final var hooksConfig = context.configuration().getConfigData(HooksConfig.class);

        final var transactionCategory =
                context.savepointStack().getBaseBuilder(StreamBuilder.class).category();
        final var payer = context.payer();
        validator.validateSemantics(op, ledgerConfig, accountsConfig, hooksConfig, transactionCategory, payer);

        // create a new transfer context that is specific only for this transaction
        final var transferContext = new TransferContextImpl(
                context, enforceMonoServiceRestrictionsOnAutoCreationCustomFeePayments, txn.highVolume());
        final var recordBuilder = context.savepointStack().getBaseBuilder(CryptoTransferStreamBuilder.class);

        executeCryptoTransfer(txn, transferContext, context, recordBuilder);
    }

    /**
     * Sums the gas limits offered by any EVM allowance hooks present on:
     * HBAR account transfers (pre-tx and pre+post), Fungible token account transfers (pre-tx and pre+post),
     * NFT transfers for sender and receiver (pre-tx and pre+post)
     * Each increment uses {@code clampedAdd} to avoid overflow.
     *
     * @param op the crypto transfer operation
     * @param maxGasPerTransaction the gas limit per transaction
     * @return HookInfo containing the total number of hooks and total gas limit
     */
    public static HookInfo getHookInfo(
            @NonNull final CryptoTransferTransactionBody op, final long maxGasPerTransaction) {
        return getHookInfo(op, gas -> chargeableGasLimit(gas, maxGasPerTransaction));
    }

    /**
     * Returns the number of EVM allowance hook invocations in the given transfer and the sum of their gas limits,
     * each gas limit mapped by the given operator from the nominal gas limit of its hook call. Covers the same hooks
     * as {@link #getHookInfo(CryptoTransferTransactionBody, long)}, counting each pre+post hook twice.
     *
     * @param op the crypto transfer operation
     * @param gasOfHookCall maps the nominal gas limit of a hook call to the gas limit to sum
     * @return HookInfo containing the total number of hook invocations and the sum of their mapped gas limits
     */
    public static HookInfo getHookInfo(
            @NonNull final CryptoTransferTransactionBody op, @NonNull final LongUnaryOperator gasOfHookCall) {
        requireNonNull(op);
        requireNonNull(gasOfHookCall);
        var hookInfo = HookInfo.NO_HOOKS;
        for (final var aa : op.transfersOrElse(TransferList.DEFAULT).accountAmounts()) {
            hookInfo = merge(hookInfo, getTotalHookGasIfAny(aa, gasOfHookCall));
        }
        for (final var ttl : op.tokenTransfers()) {
            for (final var aa : ttl.transfers()) {
                hookInfo = merge(hookInfo, getTotalHookGasIfAny(aa, gasOfHookCall));
            }
            for (final var nft : ttl.nftTransfers()) {
                hookInfo = merge(hookInfo, addNftHookGas(nft, gasOfHookCall));
            }
        }
        return hookInfo;
    }

    /**
     * Returns the gas limit the handler will charge for the given hook call and gas limit per transaction.
     * @param nominalGasLimit the nominal gas limit
     * @param maxGasPerTransaction the gas limit per transaction
     * @return the chargeable gas limit, in the range {@code [0, maxGasPerTransaction]}
     */
    public static long chargeableGasLimit(long nominalGasLimit, final long maxGasPerTransaction) {
        return Math.clamp(nominalGasLimit, 0, maxGasPerTransaction);
    }

    /**
     * Returns the gas limit to reserve from the gas throttle for a hook call with the given nominal gas limit. A hook
     * call whose nominal gas limit is negative or above the maximum gas limit does not execute, so it reserves none.
     *
     * @param nominalGasLimit the nominal gas limit of the hook call
     * @param maxGasLimit the maximum gas limit a hook call can execute with
     * @return the nominal gas limit if it is in the range {@code [0, maxGasLimit]}, otherwise zero
     */
    public static long reservableGasLimit(final long nominalGasLimit, final long maxGasLimit) {
        return nominalGasLimit >= 0 && nominalGasLimit <= maxGasLimit ? nominalGasLimit : 0L;
    }

    /**
     * Adds gas from pre-tx and pre+post allowance hooks on an account transfer.
     */
    private static HookInfo getTotalHookGasIfAny(
            @NonNull final AccountAmount aa, @NonNull final LongUnaryOperator gasOfHookCall) {
        final var hasPreTxHook = aa.hasPreTxAllowanceHook();
        final var hasPrePostTxHook = aa.hasPrePostTxAllowanceHook();
        if (!hasPreTxHook && !hasPrePostTxHook) {
            return HookInfo.NO_HOOKS;
        }
        long gas = 0L;
        int numHooks = 0;
        if (hasPreTxHook) {
            gas = clampedAdd(gas, gasOf(aa.preTxAllowanceHookOrThrow(), gasOfHookCall));
            numHooks++;
        }
        if (hasPrePostTxHook) {
            final long gasPerCall = gasOf(aa.prePostTxAllowanceHookOrThrow(), gasOfHookCall);
            gas = clampedAdd(clampedAdd(gas, gasPerCall), gasPerCall);
            numHooks += 2;
        }
        return new HookInfo(numHooks, gas);
    }

    /**
     * Adds gas from sender/receiver allowance hooks (pre-tx and pre+post) on an NFT transfer.
     */
    private static HookInfo addNftHookGas(
            @NonNull final NftTransfer nft, @NonNull final LongUnaryOperator gasOfHookCall) {
        final var hasSenderPre = nft.hasPreTxSenderAllowanceHook();
        final var hasSenderPrePost = nft.hasPrePostTxSenderAllowanceHook();
        final var hasReceiverPre = nft.hasPreTxReceiverAllowanceHook();
        final var hasReceiverPrePost = nft.hasPrePostTxReceiverAllowanceHook();
        if (!(hasSenderPre || hasSenderPrePost || hasReceiverPre || hasReceiverPrePost)) {
            return HookInfo.NO_HOOKS;
        }
        long gas = 0L;
        int numHooks = 0;
        if (hasSenderPre) {
            gas = clampedAdd(gas, gasOf(nft.preTxSenderAllowanceHookOrThrow(), gasOfHookCall));
            numHooks++;
        }
        if (hasSenderPrePost) {
            final long gasPerCall = gasOf(nft.prePostTxSenderAllowanceHookOrThrow(), gasOfHookCall);
            gas = clampedAdd(clampedAdd(gas, gasPerCall), gasPerCall);
            numHooks += 2;
        }
        if (hasReceiverPre) {
            gas = clampedAdd(gas, gasOf(nft.preTxReceiverAllowanceHookOrThrow(), gasOfHookCall));
            numHooks++;
        }
        if (hasReceiverPrePost) {
            final long gasPerCall = gasOf(nft.prePostTxReceiverAllowanceHookOrThrow(), gasOfHookCall);
            gas = clampedAdd(clampedAdd(gas, gasPerCall), gasPerCall);
            numHooks += 2;
        }
        return new HookInfo(numHooks, gas);
    }

    private static long gasOf(@NonNull final HookCall call, @NonNull final LongUnaryOperator gasOfHookCall) {
        return gasOfHookCall.applyAsLong(
                call.evmHookCallOrElse(EvmHookCall.DEFAULT).gasLimit());
    }

    /**
     * Get the subType based on the number of NFT ownership changes, number of fungible token transfers,
     * number of custom fee hbar transfers, number of custom fee token transfers and whether the transaction
     * tried and failed to use custom fees.
     *
     * @param numNftOwnershipChanges number of NFT ownership changes
     * @param numFungibleTokenTransfers number of fungible token transfers
     * @param customFeeHbarTransfers number of custom fee hbar transfers
     * @param customFeeTokenTransfers number of custom fee token transfers
     * @param triedAndFailedToUseCustomFees whether the transaction tried and failed while validating custom fees.
     * If the failure includes custom fee error codes, the fee charged should not
     * use SubType.DEFAULT.
     * @return the subType
     */
    private static SubType getSubType(
            final int numNftOwnershipChanges,
            final int numFungibleTokenTransfers,
            final int customFeeHbarTransfers,
            final int customFeeTokenTransfers,
            final boolean triedAndFailedToUseCustomFees) {
        if (triedAndFailedToUseCustomFees) {
            return TOKEN_FUNGIBLE_COMMON_WITH_CUSTOM_FEES;
        }
        if (numNftOwnershipChanges != 0) {
            if (customFeeHbarTransfers > 0 || customFeeTokenTransfers > 0) {
                return TOKEN_NON_FUNGIBLE_UNIQUE_WITH_CUSTOM_FEES;
            }
            return TOKEN_NON_FUNGIBLE_UNIQUE;
        }
        if (numFungibleTokenTransfers != 0) {
            if (customFeeHbarTransfers > 0 || customFeeTokenTransfers > 0) {
                return TOKEN_FUNGIBLE_COMMON_WITH_CUSTOM_FEES;
            }
            return TOKEN_FUNGIBLE_COMMON;
        }
        return DEFAULT;
    }

    /**
     * Utility to merge two partial HookInfo results.
     */
    private static HookInfo merge(final HookInfo a, final HookInfo b) {
        if (a == HookInfo.NO_HOOKS) {
            return b;
        } else if (b == HookInfo.NO_HOOKS) {
            return a;
        } else {
            return new HookInfo(
                    a.numHookInvocations() + b.numHookInvocations(),
                    clampedAdd(a.totalGasLimitOfHooks(), b.totalGasLimitOfHooks()));
        }
    }
}
