// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows;

import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_CREATE_CHANNEL;
import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_SUBMIT_BUNDLE;
import static com.hedera.hapi.node.base.HederaFunctionality.CRS_PUBLICATION;
import static com.hedera.hapi.node.base.HederaFunctionality.HINTS_PREPROCESSING_VOTE;
import static com.hedera.hapi.node.base.HederaFunctionality.HISTORY_PROOF_VOTE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_TX_FEE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_SERIALIZED_TX_MESSAGE_HASH_ALGORITHM;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_DURATION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_START;
import static com.hedera.hapi.node.base.ResponseCodeEnum.KEY_PREFIX_MISMATCH;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_EXPIRED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_HAS_UNKNOWN_FIELDS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_ID_FIELD_NOT_ALLOWED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_OVERSIZE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TRANSACTION_TOO_MANY_LAYERS;
import static com.hedera.node.app.hapi.utils.CommonPbjConverters.fromPbj;
import static com.hedera.node.app.spi.validation.PreCheckValidator.checkMaxCustomFees;
import static com.hedera.node.app.spi.validation.PreCheckValidator.checkMemo;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateFalsePreCheck;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.SignaturePair;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.util.HapiUtils;
import com.hedera.hapi.util.UnknownHederaFunctionality;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.workflows.prehandle.DueDiligenceException;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.GovernanceTransactionsConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.UnknownFieldException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.BufferUnderflowException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Checks transactions for internal consistency and validity.
 *
 * <p>This is used in every workflow that deals with transactions including the query workflow for paid queries where
 * it checks the attached {@link HederaFunctionality#CRYPTO_TRANSFER} transaction.
 *
 * <p>Transactions have a deprecated set of fields. Deprecation metrics are kept to track their usage.
 *
 * <p>This class is a thread-safe singleton.
 */
@Singleton
public class TransactionChecker {
    private static final Logger logger = LogManager.getLogger(TransactionChecker.class);

    private static final int USER_TRANSACTION_NONCE = 0;
    // These are inner transactions that are not jumbo but sometimes are bigger than 6kb.
    private static final List<HederaFunctionality> NON_JUMBO_TRANSACTIONS_BIGGER_THAN_6_KB = List.of(
            CRS_PUBLICATION, HISTORY_PROOF_VOTE, HINTS_PREPROCESSING_VOTE, CLPR_CREATE_CHANNEL, CLPR_SUBMIT_BUNDLE);

    // Metric config for keeping track of the number of deprecated transactions received
    private static final String COUNTER_DEPRECATED_TXNS_NAME = "DeprTxnsRcv";
    private static final String COUNTER_RECEIVED_DEPRECATED_DESC =
            "number of deprecated txns (bodyBytes, sigMap) received";
    private static final String COUNTER_SUPER_DEPRECATED_TXNS_NAME = "SuperDeprTxnsRcv";
    private static final String COUNTER_RECEIVED_SUPER_DEPRECATED_DESC =
            "number of super-deprecated txns (body, sigs) received";
    private static final String COUNTER_NON_GOVERNANCE_OVERSIZED_TXNS = "NonGovernanceOversizedTxnsRcv";
    private static final String NON_GOVERNANCE_OVERSIZED_TXNS_DESC =
            "number of oversized txns received from a non-governance payer";
    private static final String COUNTER_NON_CANONICAL_ENCODING_TXNS = "NonCanonicalTxnEncodingRcv";
    private static final String NON_CANONICAL_ENCODING_TXNS_DESC =
            "number of txns whose wire length differs from their parsed size (non-canonical protobuf encoding)";

    // Metric config for tracking parse failures by cause type
    private static final String COUNTER_PARSE_ERR_UNKNOWN_FIELD_NAME = "ParseErrUnknownFieldRcv";
    private static final String COUNTER_PARSE_ERR_UNKNOWN_FIELD_DESC =
            "number of txns rejected due to unknown protobuf fields (newer client on older network)";
    private static final String COUNTER_PARSE_ERR_BUF_UNDERFLOW_NAME = "ParseErrBufUnderflowRcv";
    private static final String COUNTER_PARSE_ERR_BUF_UNDERFLOW_DESC =
            "number of txns rejected due to protobuf BufferUnderflowException (truncated bytes)";
    private static final String COUNTER_PARSE_ERR_STRUCTURAL_NAME = "ParseErrStructuralRcv";
    private static final String COUNTER_PARSE_ERR_STRUCTURAL_DESC =
            "number of txns rejected due to structural protobuf violations (max depth or field size exceeded)";
    private static final String COUNTER_PARSE_ERR_OTHER_NAME = "ParseErrOtherRcv";
    private static final String COUNTER_PARSE_ERR_OTHER_DESC =
            "number of txns rejected due to other unexpected protobuf parse failures";

    /** The {@link Counter} used to track the number of deprecated transactions (bodyBytes, sigMap) received. */
    private final Counter deprecatedCounter;
    /** The {@link Counter} used to track the number of super deprecated transactions (body, sigs) received. */
    private final Counter superDeprecatedCounter;
    /** The {@link Counter} used to track the number of oversized transactions from a non-governance payer. */
    private final Counter nonGovernanceOversizedTransactionsCounter;
    /** The {@link Counter} used to track transactions whose wire length exceeds their parsed size. */
    private final Counter nonCanonicalEncodingCounter;
    /** The {@link Counter} used to track parse failures caused by {@link UnknownFieldException}. */
    private final Counter parseErrUnknownFieldCounter;
    /** The {@link Counter} used to track parse failures caused by {@link BufferUnderflowException}. */
    private final Counter parseErrBufferUnderflowCounter;
    /** The {@link Counter} used to track parse failures from direct structural violations (max depth, field size). */
    private final Counter parseErrStructuralCounter;
    /** The {@link Counter} used to track parse failures from other unexpected causes. */
    private final Counter parseErrOtherCounter;

    private final ConfigProvider configProvider;

    /**
     * Create a new {@link TransactionChecker}
     *
     * @param configProvider access to configuration
     * @param metrics metrics related to workflows
     * @throws NullPointerException if one of the arguments is {@code null}
     */
    @Inject
    public TransactionChecker(@NonNull final ConfigProvider configProvider, @NonNull final Metrics metrics) {
        requireNonNull(metrics, "metrics must not be null");
        this.configProvider = requireNonNull(configProvider, "configProvider must not be null");

        this.deprecatedCounter = metrics.getOrCreate(new Counter.Config("app", COUNTER_DEPRECATED_TXNS_NAME)
                .withDescription(COUNTER_RECEIVED_DEPRECATED_DESC));
        this.superDeprecatedCounter = metrics.getOrCreate(new Counter.Config("app", COUNTER_SUPER_DEPRECATED_TXNS_NAME)
                .withDescription(COUNTER_RECEIVED_SUPER_DEPRECATED_DESC));
        this.nonGovernanceOversizedTransactionsCounter =
                metrics.getOrCreate(new Counter.Config("app", COUNTER_NON_GOVERNANCE_OVERSIZED_TXNS)
                        .withDescription(NON_GOVERNANCE_OVERSIZED_TXNS_DESC));
        this.nonCanonicalEncodingCounter =
                metrics.getOrCreate(new Counter.Config("app", COUNTER_NON_CANONICAL_ENCODING_TXNS)
                        .withDescription(NON_CANONICAL_ENCODING_TXNS_DESC));
        this.parseErrUnknownFieldCounter =
                metrics.getOrCreate(new Counter.Config("app", COUNTER_PARSE_ERR_UNKNOWN_FIELD_NAME)
                        .withDescription(COUNTER_PARSE_ERR_UNKNOWN_FIELD_DESC));
        this.parseErrBufferUnderflowCounter =
                metrics.getOrCreate(new Counter.Config("app", COUNTER_PARSE_ERR_BUF_UNDERFLOW_NAME)
                        .withDescription(COUNTER_PARSE_ERR_BUF_UNDERFLOW_DESC));
        this.parseErrStructuralCounter =
                metrics.getOrCreate(new Counter.Config("app", COUNTER_PARSE_ERR_STRUCTURAL_NAME)
                        .withDescription(COUNTER_PARSE_ERR_STRUCTURAL_DESC));
        this.parseErrOtherCounter = metrics.getOrCreate(
                new Counter.Config("app", COUNTER_PARSE_ERR_OTHER_NAME).withDescription(COUNTER_PARSE_ERR_OTHER_DESC));
    }

    /**
     * Parses and checks the transaction encoded as protobuf in the given buffer.
     * @param buffer The buffer containing the protobuf bytes of the transaction
     * @return The parsed {@link TransactionInfo}
     * @throws PreCheckException If parsing fails or any of the checks fail.
     */
    @NonNull
    public TransactionInfo parseAndCheck(@NonNull final Bytes buffer) throws PreCheckException {
        final int maxBytes = maxIngestParseSize();
        // Fail fast if there are too many transaction bytes
        if (buffer.length() > maxBytes) {
            throw new PreCheckException(TRANSACTION_OVERSIZE);
        }
        final var tx = parse(buffer, maxBytes);
        return check(tx, maxBytes);
    }

    /**
     * Parses and checks a signed transaction encoded as protobuf in the given buffer.
     * @param buffer The buffer containing the protobuf bytes of the signed transaction
     * @return The parsed {@link TransactionInfo}
     * @throws PreCheckException If parsing fails or any of the checks fail.
     */
    @NonNull
    public TransactionInfo parseSignedAndCheck(@NonNull final Bytes buffer) throws PreCheckException {
        return parseSignedAndCheck(buffer, maxIngestParseSize());
    }

    /**
     * Parses and checks a signed transaction encoded as protobuf in the given buffer.
     * @param buffer The buffer containing the protobuf bytes of the signed transaction
     * @param maxBytes The maximum number of bytes that can exist in the transaction
     * @return The parsed {@link TransactionInfo}
     * @throws PreCheckException If parsing fails or any of the checks fail.
     */
    @NonNull
    public TransactionInfo parseSignedAndCheck(@NonNull final Bytes buffer, final int maxBytes)
            throws PreCheckException {
        // Fail fast if there are too many transaction bytes
        if (buffer.length() > maxBytes) {
            throw new PreCheckException(TRANSACTION_OVERSIZE);
        }
        final var signedTx = parseSigned(buffer, maxBytes);
        return checkSigned(signedTx, buffer, maxBytes);
    }

    /**
     * Parse the given {@link Bytes} into a signed transaction.
     *
     * <p>After verifying that the number of bytes comprising the transaction does not exceed the maximum allowed, the
     * transaction is parsed. A transaction can be checked with {@link #check(Transaction, int)}.
     *
     * @param buffer the {@code ByteBuffer} with the serialized transaction
     * @param maxSize the maximum size of the data
     * @return an {@link TransactionInfo} with the parsed and checked entities
     * @throws PreCheckException if the data is not valid
     * @throws NullPointerException if one of the arguments is {@code null}
     */
    @NonNull
    public SignedTransaction parseSigned(@NonNull final Bytes buffer, final int maxSize) throws PreCheckException {
        return parseStrict(buffer.toReadableSequentialData(), SignedTransaction.PROTOBUF, INVALID_TRANSACTION, maxSize);
    }

    /**
     * Check the validity of the provided {@link Transaction}
     *
     * <p>The following checks are made:
     * <ul>
     *   <li>Check that the transaction either uses the deprecated fields, or the new field, but not both</li>
     *   <li>Check that the transaction has a transaction body (either deprecated or non-deprecated field)</li>
     *   <li>If using {@code signedTransactionBytes}, verify that the {@link SignedTransaction} can be parsed</li>
     *   <li>Check that the {@link TransactionBody} can be parsed</li>
     *   <li>Check that the {@code transactionID} is specified</li>
     *   <li>Check that the {@code transactionID} has an accountID that is plausible, meaning that it may exist.</li>
     *   <li>Check that the {@code transactionID} does not have the "scheduled" flag set</li>
     *   <li>Check that the {@code transactionID} does not have a nonce set</li>
     *   <li>Check that this transaction is still live (i.e. its timestamp is within the last 3 minutes).</li>
     *   <li>Check that the {@code memo} is not too large</li>
     *   <li>Check that the {@code transaction fee} is non-zero</li>
     * </ul>
     *
     * <p>In all cases involving parsing, parse <strong>strictly</strong>, meaning, if there are any fields in the
     * protobuf that we do not understand, then throw a {@link PreCheckException}. This means that we are *NOT*
     * forward compatible. You cannot send a protobuf encoded object to any of the workflows that is newer than the
     * version of software that is running.
     *
     * <p>As can be seen from the above list, these checks are verifying that the transaction is internally consistent,
     * rather than comparing with state, OTHER THAN deduplication. The account on the transaction may not actually
     * exist, or may not have enough balance, or the transaction may not have paid enough to cover the fees, or many
     * other scenarios. Those will be checked in later stages of the workflow (and in many cases, within the service
     * modules themselves).</p>
     * <p>
     * Note this method is <b>only</b> used at HAPI ingest, since by the time a transaction has been submitted,
     * it no longer has a {@link Transaction} wrapper and is a serialized {@link SignedTransaction}.
     *
     * @param tx the {@link Transaction} that needs to be checked
     * @param maxSize the maximum size of the data
     * @return an {@link TransactionInfo} with the parsed and checked entities
     * @throws PreCheckException if the data is not valid
     * @throws NullPointerException if one of the arguments is {@code null}
     */
    @NonNull
    public TransactionInfo check(@NonNull final Transaction tx, final int maxSize) throws PreCheckException {
        // NOTE: Since we've already parsed the transaction, we assume that the
        // transaction was not too many bytes. This is a safe assumption because
        // the code that receives the transaction bytes and parses the transaction
        // also verifies that the transaction is not too large.
        checkTransactionDeprecation(tx);

        final Bytes serializedSignedTx;
        final SignedTransaction signedTx;
        if (tx.signedTransactionBytes().length() > 0) {
            serializedSignedTx = tx.signedTransactionBytes();
            signedTx = parseStrict(
                    serializedSignedTx.toReadableSequentialData(),
                    SignedTransaction.PROTOBUF,
                    INVALID_TRANSACTION,
                    maxSize);
            validateFalsePreCheck(
                    signedTx.useSerializedTxMessageHashAlgorithm(), INVALID_SERIALIZED_TX_MESSAGE_HASH_ALGORITHM);
        } else {
            signedTx = new SignedTransaction(tx.bodyBytes(), tx.sigMap(), true);
            serializedSignedTx = SignedTransaction.PROTOBUF.toBytes(signedTx);
        }
        if (!signedTx.hasSigMap()) {
            throw new PreCheckException(INVALID_TRANSACTION_BODY);
        }
        return check(signedTx, serializedSignedTx, maxSize);
    }

    /**
     * Check the validity of the provided {@link SignedTransaction}
     *
     * <p>The following checks are made:
     * <ul>
     *   <li>Check that the {@link SignedTransaction} can be parsed</li>
     *   <li>Check that the {@link TransactionBody} can be parsed</li>
     *   <li>Check that the {@code transactionID} is specified</li>
     *   <li>Check that the {@code transactionID} has an accountID that is plausible, meaning that it may exist.</li>
     *   <li>Check that the {@code transactionID} does not have the "scheduled" flag set</li>
     *   <li>Check that the {@code transactionID} does not have a nonce set</li>
     *   <li>Check that this transaction is still live (i.e. its timestamp is within the last 3 minutes).</li>
     *   <li>Check that the {@code memo} is not too large</li>
     *   <li>Check that the {@code transaction fee} is non-zero</li>
     * </ul>
     *
     * <p>In all cases involving parsing, parse <strong>strictly</strong>, meaning, if there are any fields in the
     * protobuf that we do not understand, then throw a {@link PreCheckException}. This means that we are *NOT*
     * forward compatible. You cannot send a protobuf encoded object to any of the workflows that is newer than the
     * version of software that is running.
     *
     * <p>As can be seen from the above list, these checks are verifying that the transaction is internally consistent,
     * rather than comparing with state, OTHER THAN deduplication. The account on the transaction may not actually
     * exist, or may not have enough balance, or the transaction may not have paid enough to cover the fees, or many
     * other scenarios. Those will be checked in later stages of the workflow (and in many cases, within the service
     * modules themselves).</p>
     *
     * @param signedTx the {@link SignedTransaction} that needs to be checked
     * @param serializedSignedTx if set, the serialized transaction bytes to include in the {@link TransactionInfo}
     * @param maxBytes the maximum size of the data
     * @return an {@link TransactionInfo} with the parsed and checked entities
     * @throws PreCheckException if the data is not valid
     * @throws NullPointerException if one of the arguments is {@code null}
     */
    @NonNull
    public TransactionInfo checkSigned(
            @NonNull final SignedTransaction signedTx, @NonNull final Bytes serializedSignedTx, final int maxBytes)
            throws PreCheckException {
        requireNonNull(signedTx);
        requireNonNull(serializedSignedTx);
        return check(signedTx, serializedSignedTx, maxBytes);
    }

    public TransactionInfo checkParsed(@NonNull final TransactionInfo txInfo) throws PreCheckException {
        try {
            checkPrefixMismatch(txInfo.signatureMap().sigPair());
            checkTransactionBody(txInfo.txBody(), txInfo.functionality());
            return txInfo;
        } catch (PreCheckException e) {
            throw new DueDiligenceException(e.responseCode(), txInfo);
        }
    }

    /**
     * Verifies that a transaction is either using deprecated fields, or not, but not both. If it is using
     * deprecated fields, then increment associated metrics.
     *
     * @param tx the {@code Transaction}
     * @throws PreCheckException If the transaction is using both deprecated and non-deprecated fields
     * @throws NullPointerException if {@code tx} is {@code null}
     */
    private void checkTransactionDeprecation(@NonNull final Transaction tx) throws PreCheckException {
        // There are three ways a transaction can be used. Two of these are deprecated. One is not supported:
        //   1. body & sigs. DEPRECATED, NOT SUPPORTED
        //   2. sigMap & bodyBytes. DEPRECATED, SUPPORTED
        //   3. signedTransactionBytes. SUPPORTED
        //
        // While #1 above is NOT SUPPORTED, we also don't throw an error if either or both field is used
        // as long as the transaction ALSO has either #2 or #3 populated. This seems really odd, and ideally
        // we would be able to remove support for #1 entirely. To do this, we need metrics to see if anyone
        // is using #1 in any way.
        if (tx.hasBody() || tx.hasSigs()) {
            superDeprecatedCounter.increment();
        }

        // A transaction can either use signedTransactionBytes, or sigMap and bodyBytes. Using
        // sigMap and bodyBytes is deprecated.
        final var hasSignedTxnBytes = tx.signedTransactionBytes().length() > 0;
        final var hasDeprecatedSigMap = tx.sigMap() != null;
        final var hasDeprecatedBodyBytes = tx.bodyBytes().length() > 0;

        // Increment the counter if either of `bodyBytes` or `sigMap` were used
        if (hasDeprecatedSigMap || hasDeprecatedBodyBytes) {
            deprecatedCounter.increment();
        }

        // The user either has to use `signedTransactionBytes`, or `bodyBytes` and `sigMap`, but not both.
        if (hasSignedTxnBytes) {
            if (hasDeprecatedBodyBytes || hasDeprecatedSigMap) {
                throw new PreCheckException(INVALID_TRANSACTION);
            }
        } else if (!hasDeprecatedBodyBytes) {
            // If they didn't use `signedTransactionBytes` and they didn't use `bodyBytes` then they didn't send a body
            // NOTE: If they sent a `sigMap` without a `bodyBytes`, then the `sigMap` will be ignored, just like
            // `body` and `sigs` are. This isn't really nice but not fatal.
            throw new PreCheckException(INVALID_TRANSACTION_BODY);
        }
    }

    /**
     * Validates a {@link TransactionBody}
     *
     * @param txBody the {@link TransactionBody} to check
     * @throws PreCheckException if validation fails
     * @throws NullPointerException if any of the parameters is {@code null}
     */
    private void checkTransactionBody(@NonNull final TransactionBody txBody, HederaFunctionality functionality)
            throws PreCheckException {
        final var hederaConfig = hederaConfig();
        checkTransactionID(txBody.transactionIDOrThrow());
        checkMemo(txBody.memo(), hederaConfig.transactionMaxMemoUtf8Bytes());
        checkMaxCustomFees(txBody.maxCustomFees(), functionality, hederaConfig.shard(), hederaConfig.realm());

        // You cannot have a negative transaction fee!! We're not paying you, buddy.
        if (txBody.transactionFee() < 0) {
            throw new PreCheckException(INSUFFICIENT_TX_FEE);
        }

        if (!txBody.hasTransactionValidDuration()) {
            throw new PreCheckException(INVALID_TRANSACTION_DURATION);
        }
    }

    /**
     * Validates the transaction size during preliminary checks (before payer is known).
     * This is a "soft" check that allows governance-sized transactions through for later validation.
     *
     * @param txInfo the {@link TransactionInfo} to check
     * @throws PreCheckException if the transaction exceeds the maximum allowed size
     */
    public void checkTransactionSize(@NonNull final TransactionInfo txInfo) throws PreCheckException {
        final int txSize = txInfo.wireSize();
        final HederaFunctionality functionality = txInfo.functionality();

        // Get max size without payer context (preliminary check)
        final int maxSizeAllowed = getMaxAllowedTransactionSize(functionality, null);

        // Check if the transaction exceeds the limit
        if (txSize > maxSizeAllowed && !isExemptFromStandardSizeLimit(functionality)) {
            throw new PreCheckException(TRANSACTION_OVERSIZE);
        }
    }

    /**
     * Validates transaction size limits based on the payer account's privileges.
     * This is the "hard" check that enforces payer-specific limits.
     *
     * <p>This method should be called after {@link #checkTransactionSize(TransactionInfo)}
     * once the payer account is known. It re-evaluates the size limit based on whether
     * the payer is a governance account.
     *
     * @param txInfo the {@link TransactionInfo} to check
     * @param payerAccountId the {@link AccountID} of the transaction payer
     * @throws PreCheckException if the transaction exceeds the payer-specific size limit
     */
    public void checkTransactionSizeLimitBasedOnPayer(
            @NonNull final TransactionInfo txInfo, @NonNull final AccountID payerAccountId) throws PreCheckException {
        // Only perform payer-based validation when governance transactions are enabled
        // (otherwise the preliminary check in checkTransactionSize is sufficient)
        if (!governanceTransactionsConfig().isEnabled()) {
            return;
        }

        final int txSize = txInfo.wireSize();
        final HederaFunctionality functionality = txInfo.functionality();

        // Get max size with payer context
        final int maxSizeAllowed = getMaxAllowedTransactionSize(functionality, payerAccountId);

        // Check if the transaction exceeds the payer-specific limit
        if (txSize > maxSizeAllowed && !isExemptFromStandardSizeLimit(functionality)) {
            if (!isGovernanceAccount(payerAccountId)) {
                // Track non-governance oversized transactions
                nonGovernanceOversizedTransactionsCounter.increment();
            }
            throw new PreCheckException(TRANSACTION_OVERSIZE);
        }
    }

    /**
     * Determines the maximum allowed transaction size based on the current feature flags
     * and optionally the payer's privileges.
     *
     * <p>The size limit determination follows this priority:
     * <ol>
     *   <li>If governance is enabled and payer is a governance account → governance max size</li>
     *   <li>If governance is enabled but payer is unknown (preliminary check) → governance max size (permissive)</li>
     *   <li>If jumbo is enabled and functionality is allowed for jumbo → jumbo max size</li>
     *   <li>Otherwise → standard max bytes</li>
     * </ol>
     *
     * @param functionality the transaction functionality type
     * @param payerAccountId the payer account ID (null if payer is not yet known)
     * @return the maximum allowed transaction size in bytes
     */
    private int getMaxAllowedTransactionSize(
            @NonNull final HederaFunctionality functionality, @Nullable final AccountID payerAccountId) {
        final var jumboConfig = jumboTransactionsConfig();
        final var governanceConfig = governanceTransactionsConfig();
        final boolean isJumboEnabled = jumboConfig.isEnabled();
        final boolean isGovernanceEnabled = governanceConfig.isEnabled();

        // If governance is enabled, allow governance max size when:
        // - payer is unknown (preliminary check, be permissive for later validation), OR
        // - payer is a governance account
        if (isGovernanceEnabled
                && (payerAccountId == null
                        || governanceConfig.accountsRange().contains(payerAccountId.accountNumOrElse(-1L)))) {
            return governanceConfig.maxTxnSize();
        }

        // If jumbo is enabled, check if this functionality is allowed for jumbo
        if (isJumboEnabled) {
            final var allowedJumboFunctionalities = jumboConfig.allowedHederaFunctionalities();
            if (allowedJumboFunctionalities.contains(fromPbj(functionality))) {
                return jumboConfig.maxTxnSize();
            }
        }

        // Default to standard max bytes
        return hederaConfig().transactionMaxBytes();
    }

    /**
     * Checks if the transaction functionality is exempt from standard size limits.
     * These are internal transaction types that may exceed 6KB but are not jumbo transactions.
     *
     * @param functionality the transaction functionality to check
     * @return true if the functionality is exempt from standard size limits
     */
    private boolean isExemptFromStandardSizeLimit(@NonNull final HederaFunctionality functionality) {
        return NON_JUMBO_TRANSACTIONS_BIGGER_THAN_6_KB.contains(functionality);
    }

    /**
     * Checks if the given account is a governance account.
     *
     * @param accountId the account ID to check
     * @return true if the account is a governance account
     */
    private boolean isGovernanceAccount(@NonNull final AccountID accountId) {
        return governanceTransactionsConfig().accountsRange().contains(accountId.accountNumOrElse(-1L));
    }

    public enum RequireMinValidLifetimeBuffer {
        YES,
        NO
    }

    /**
     * Checks whether the transaction duration is valid as per the configuration for valid durations
     * for the network, and whether the current node wall-clock time falls between the transaction
     * start and the transaction end (transaction start + duration).
     *
     * @param txBody The transaction body that needs to be checked.
     * @param consensusTime The consensus time used for comparison (either exact or an approximation)
     * @param requireMinValidLifetimeBuffer Whether to require a minimum valid lifetime buffer
     * @throws PreCheckException if the transaction duration is invalid, or if the start time is too old, or in the future.
     */
    public void checkTimeBox(
            @NonNull final TransactionBody txBody,
            @NonNull final Instant consensusTime,
            @NonNull final RequireMinValidLifetimeBuffer requireMinValidLifetimeBuffer)
            throws PreCheckException {
        requireNonNull(txBody, "txBody must not be null");

        // At this stage the txBody should have been checked already. We simply throw if a mandatory field is missing.
        final var start = txBody.transactionIDOrThrow().transactionValidStartOrThrow();
        final var duration = txBody.transactionValidDurationOrThrow();

        // Get the configured boundaries
        final var hederaConfig = hederaConfig();
        final var min = hederaConfig.transactionMinValidDuration();
        final var max = hederaConfig.transactionMaxValidDuration();
        final var minValidityBufferSecs = requireMinValidLifetimeBuffer == RequireMinValidLifetimeBuffer.YES
                ? hederaConfig.transactionMinValidityBufferSecs()
                : 0;

        // The transaction duration must not be longer than the configured maximum transaction duration
        // or less than the configured minimum transaction duration.
        final var validForSecs = duration.seconds();
        if (validForSecs < min || validForSecs > max) {
            throw new PreCheckException(INVALID_TRANSACTION_DURATION);
        }

        final var validStart = toInstant(start);
        final var validDuration = toSecondsDuration(validForSecs, validStart, minValidityBufferSecs);
        if (validStart.plusSeconds(validDuration).isBefore(consensusTime)) {
            throw new PreCheckException(TRANSACTION_EXPIRED);
        }
        if (validStart.isAfter(consensusTime)) {
            throw new PreCheckException(INVALID_TRANSACTION_START);
        }
    }

    /**
     * Validates a {@link TransactionID}
     *
     * @param txnId the {@link TransactionID} to check
     * @throws PreCheckException if validation fails
     * @throws NullPointerException if any of the parameters is {@code null}
     */
    private void checkTransactionID(@NonNull final TransactionID txnId) throws PreCheckException {
        // Determines whether the given {@link AccountID} can possibly be valid. This method does not refer to state,
        // it simply looks at the {@code accountID} itself to determine whether it might be valid. An ID is valid if
        // the shard and realm match the shard and realm of this node, AND if the account number is positive
        // alias payer account is not allowed to submit transactions.
        final var accountID = txnId.accountID();
        final var hederaConfig = hederaConfig();
        final var isPlausibleAccount = accountID != null
                && accountID.shardNum() == hederaConfig.shard()
                && accountID.realmNum() == hederaConfig.realm()
                && accountID.hasAccountNum()
                && accountID.accountNumOrElse(0L) > 0;

        if (!isPlausibleAccount) {
            throw new PreCheckException(PAYER_ACCOUNT_NOT_FOUND);
        }

        if (txnId.scheduled() || txnId.nonce() != USER_TRANSACTION_NONCE) {
            throw new PreCheckException(TRANSACTION_ID_FIELD_NOT_ALLOWED);
        }

        if (!txnId.hasTransactionValidStart()) {
            throw new PreCheckException(INVALID_TRANSACTION_START);
        }
    }

    /**
     * This method converts a {@link Timestamp} to an {@link Instant} limited between {@link Instant#MIN} and
     * {@link Instant#MAX}
     *
     * @param timestamp the {@code Timestamp} that should be converted
     * @return the resulting {@code Instant}
     */
    @NonNull
    private Instant toInstant(final Timestamp timestamp) {
        return Instant.ofEpochSecond(
                Math.clamp(timestamp.seconds(), Instant.MIN.getEpochSecond(), Instant.MAX.getEpochSecond()),
                Math.clamp(timestamp.nanos(), Instant.MIN.getNano(), Instant.MAX.getNano()));
    }

    /**
     * This method calculates the valid duration given in seconds, which is the provided number of seconds minus a
     * buffer defined in system configuration. The result is limited to a value that, if added to the
     * {@code validStart}, will not exceed {@link Instant#MAX}.
     *
     * @param validForSecs the duration in seconds
     * @param validStart the {@link Instant} that is used to calculate the maximum
     * @param minValidBufferSecs the minimum buffer in seconds
     * @return the valid duration given in seconds
     */
    private long toSecondsDuration(final long validForSecs, final Instant validStart, final long minValidBufferSecs) {
        return Math.min(validForSecs - minValidBufferSecs, Instant.MAX.getEpochSecond() - validStart.getEpochSecond());
    }

    /**
     * A utility method for strictly parsing a protobuf message, throwing {@link PreCheckException} if the message
     * is malformed or contains unknown fields.
     *
     * @param <T> The type of the message to parseStrict.
     * @param data The protobuf data to parse.
     * @param codec The codec to use for parsing
     * @param parseErrorCode The error code to use if the data is malformed or contains unknown fields.
     * @param maxSize the maximum size of the data
     * @return The parsed message.
     * @throws PreCheckException if the data is malformed or contains unknown fields.
     */
    @NonNull
    private <T> T parseStrict(
            @NonNull final ReadableSequentialData data,
            @NonNull final Codec<T> codec,
            @NonNull final ResponseCodeEnum parseErrorCode,
            final int maxSize)
            throws PreCheckException {
        try {
            return codec.parse(data, true, false, hederaConfig().transactionMaxProtoMessageDepth(), maxSize);
        } catch (ParseException e) {
            recordParseErrorMetric(e);
            if (e.getCause() instanceof UnknownFieldException) {
                // We do not allow newer clients to send transactions to older networks.
                throw new PreCheckException(TRANSACTION_HAS_UNKNOWN_FIELDS);
            }
            if (isMaxProtoDepthExceeded(e)) {
                // Nested deeper than transaction.maxProtoMessageDepth; reject at ingest (as the legacy
                // StructuralPrecheck did) so it never reaches consensus or the record/block stream.
                throw new PreCheckException(TRANSACTION_TOO_MANY_LAYERS);
            }
            logger.debug("ParseException while parsing protobuf: ", e);
            throw new PreCheckException(parseErrorCode);
        }
    }

    private void recordParseErrorMetric(@NonNull final ParseException e) {
        final var cause = e.getCause();
        switch (cause) {
            case UnknownFieldException _ -> parseErrUnknownFieldCounter.increment();
            case BufferUnderflowException _ -> parseErrBufferUnderflowCounter.increment();
            case null -> parseErrStructuralCounter.increment();
            default -> parseErrOtherCounter.increment();
        }
    }

    /**
     * The message fragment PBJ puts in the {@link ParseException} it throws when a message nests deeper than the
     * {@code maxDepth} passed to {@link Codec#parse} (see PBJ's {@code ProtoParserTools} depth guard). PBJ has no
     * dedicated exception type for this and throws it with a {@code null} cause, so matching on this fragment is the
     * only hook available. {@code TransactionCheckerTest} pins the depth boundary so a PBJ upgrade that changes this
     * wording fails loudly rather than silently downgrading to a generic parse error.
     */
    private static final String PBJ_MAX_DEPTH_EXCEEDED_MESSAGE_FRAGMENT = "maximum allowed depth";

    /**
     * Detects the {@link ParseException} PBJ throws when a message nests more deeply than the {@code maxDepth} passed
     * to {@link Codec#parse}. PBJ signals this with a distinct message and no cause, letting us surface the dedicated
     * {@link ResponseCodeEnum#TRANSACTION_TOO_MANY_LAYERS} response code rather than a generic parse error.
     */
    private static boolean isMaxProtoDepthExceeded(@NonNull final ParseException e) {
        return e.getCause() == null
                && e.getMessage() != null
                && e.getMessage().contains(PBJ_MAX_DEPTH_EXCEEDED_MESSAGE_FRAGMENT);
    }

    private TransactionInfo check(
            @NonNull final SignedTransaction signedTx, @NonNull final Bytes serializedSignedTx, final int maxSize)
            throws PreCheckException {
        validateTruePreCheck(signedTx.hasSigMap(), INVALID_TRANSACTION_BODY);
        // A canonical encoding round-trips to the same length; when it does not, the received bytes exceed what the
        // parsed model reflects, so size accounting must be based on the retained wire length.
        if (serializedSignedTx.length() != signedTx.protobufSize()) {
            nonCanonicalEncodingCounter.increment();
        }
        final var signatureMap = signedTx.sigMapOrThrow();
        final var txBody = parseStrict(
                signedTx.bodyBytes().toReadableSequentialData(),
                TransactionBody.PROTOBUF,
                INVALID_TRANSACTION_BODY,
                maxSize);
        final HederaFunctionality functionality;
        try {
            functionality = HapiUtils.functionOf(txBody);
        } catch (UnknownHederaFunctionality e) {
            throw new PreCheckException(INVALID_TRANSACTION_BODY);
        }
        if (!txBody.hasTransactionID()) {
            throw new PreCheckException(INVALID_TRANSACTION_ID);
        } else {
            final var txnId = txBody.transactionIDOrThrow();
            if (!txnId.hasAccountID()) {
                throw new PreCheckException(PAYER_ACCOUNT_NOT_FOUND);
            }
        }
        return checkParsed(new TransactionInfo(
                signedTx, txBody, signatureMap, signedTx.bodyBytes(), functionality, serializedSignedTx));
    }

    /**
     *  We must throw KEY_PREFIX_MISMATCH if the same prefix shows up more than once in the signature map. We
     *  could check for that if we sort the keys by prefix first. Then we can march through them and if we find any
     *  duplicates then we throw KEY_PREFIX_MISMATCH. We must also throw KEY_PREFIX_MISMATCH if the prefix of one
     *  entry is the prefix of another entry (i.e. during key matching, if it would be possible for a single key to
     *  match multiple entries, then we throw).
     *
     * @param sigPairs The list of signature pairs to check. Cannot be null.
     * @throws PreCheckException if the list contains duplicate prefixes or prefixes that could apply to the same key
     */
    private void checkPrefixMismatch(@NonNull final List<SignaturePair> sigPairs) throws PreCheckException {
        final var sortedList = sort(sigPairs);
        if (sortedList.size() > 1) {
            var prev = sortedList.getFirst();
            var size = sortedList.size();
            for (int i = 1; i < size; i++) {
                final var curr = sortedList.get(i);
                final var p1 = prev.pubKeyPrefix();
                final var p2 = curr.pubKeyPrefix();
                if (p2.matchesPrefix(p1)) {
                    throw new PreCheckException(KEY_PREFIX_MISMATCH);
                }
                prev = curr;
            }
        }
    }

    /**
     * Parse the given {@link Bytes} into a transaction.
     * <p>After verifying that the number of bytes comprising the transaction does not exceed the maximum allowed, the
     * transaction is parsed. A transaction can be checked with {@link #check(Transaction, int)}.
     * @param buffer the {@code ByteBuffer} with the serialized transaction
     * @param maxSize the maximum size of the data
     * @return an {@link TransactionInfo} with the parsed and checked entities
     * @throws PreCheckException if the data is not valid
     * @throws NullPointerException if one of the arguments is {@code null}
     */
    @NonNull
    @VisibleForTesting
    Transaction parse(@NonNull final Bytes buffer, final int maxSize) throws PreCheckException {
        requireNonNull(buffer);
        return parseStrict(buffer.toReadableSequentialData(), Transaction.PROTOBUF, INVALID_TRANSACTION, maxSize);
    }

    /**
     * Sorts the list of signature pairs lexicographically by the prefix of the public key, comparing bytes as
     * unsigned values and treating a shorter prefix as coming before any prefix that extends it.
     *
     * <p>The sort order matters for correctness, not just tidiness. {@link #checkPrefixMismatch(List)} only compares
     * <em>adjacent</em> entries, which is sufficient precisely because lexicographic order places a prefix
     * immediately before the run of entries that extend it: if {@code P} is a prefix of {@code E}, then every entry
     * sorting between them must also begin with {@code P}, so the collision cannot be straddled. Sorting by length
     * first would break that property, because an unrelated prefix of an intermediate length can sort between
     * {@code P} and {@code E} and hide the collision.
     *
     * @param sigPairs The list of signature pairs to sort. Cannot be null.
     * @return the sorted list of signature pairs
     */
    @NonNull
    private List<SignaturePair> sort(@NonNull final List<SignaturePair> sigPairs) {
        final var sortedList = new ArrayList<>(sigPairs);
        sortedList.sort((s1, s2) -> {
            final var p1 = s1.pubKeyPrefix();
            final var p2 = s2.pubKeyPrefix();
            final long commonLength = Math.min(p1.length(), p2.length());

            for (long i = 0; i < commonLength; i++) {
                // Compare as unsigned, since a prefix is an opaque byte string rather than a sequence of numbers
                final int b1 = p1.getByte(i) & 0xFF;
                final int b2 = p2.getByte(i) & 0xFF;
                if (b1 != b2) {
                    return b1 - b2;
                }
            }

            return Long.compare(p1.length(), p2.length());
        });
        return sortedList;
    }

    /**
     * @return the current Hedera configuration
     */
    private HederaConfig hederaConfig() {
        return configProvider.getConfiguration().getConfigData(HederaConfig.class);
    }

    /**
     * @return the current jumbo transactions configuration
     */
    private JumboTransactionsConfig jumboTransactionsConfig() {
        return configProvider.getConfiguration().getConfigData(JumboTransactionsConfig.class);
    }

    /**
     * @return the current governance transactions configuration
     */
    private GovernanceTransactionsConfig governanceTransactionsConfig() {
        return configProvider.getConfiguration().getConfigData(GovernanceTransactionsConfig.class);
    }

    private int maxIngestParseSize() {
        final var jumboConfig = jumboTransactionsConfig();
        final var governanceConfig = governanceTransactionsConfig();
        final boolean jumboTxnEnabled = jumboConfig.isEnabled();
        final int jumboMaxTxnSize = jumboConfig.maxTxnSize();
        final int transactionMaxBytes = hederaConfig().transactionMaxBytes();
        final boolean governanceTxnEnabled = governanceConfig.isEnabled();
        final int governanceTxnSize = governanceConfig.maxTxnSize();
        return governanceTxnEnabled ? governanceTxnSize : jumboTxnEnabled ? jumboMaxTxnSize : transactionMaxBytes;
    }
}
