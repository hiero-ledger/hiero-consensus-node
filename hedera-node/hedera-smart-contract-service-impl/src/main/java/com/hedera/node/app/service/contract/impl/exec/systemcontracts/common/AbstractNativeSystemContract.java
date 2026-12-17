// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.common;

import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_GAS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.MAX_CHILD_RECORDS_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.MAX_MESSAGE_PAYLOAD_BYTES;
import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.VERIFIABLE_SYNC_BYTES;
import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.VERIFIER_CALL_OVERHEAD_BYTES;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.haltResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.revertResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.successResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.sendmessage.SendMessageTranslator.SEND_MESSAGE;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.CallType.UNQUALIFIED_DELEGATE;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.configOf;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.contractsConfigOf;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.hederaConfigOf;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.isClprDispatch;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.proxyUpdaterFor;
import static com.hedera.node.app.service.contract.impl.utils.ConversionUtils.tuweniToPbjBytes;
import static com.hedera.node.app.service.contract.impl.utils.SystemContractUtils.contractFunctionResultFailedFor;
import static com.hedera.node.app.service.contract.impl.utils.SystemContractUtils.successResultOf;
import static com.hedera.node.app.service.contract.impl.utils.SystemContractUtils.txResultFailedFor;
import static com.hedera.node.app.service.contract.impl.utils.SystemContractUtils.txSuccessResultOf;
import static com.hedera.node.app.spi.workflows.HandleException.validateTrue;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static java.util.Objects.requireNonNull;
import static org.hyperledger.besu.evm.frame.ExceptionalHaltReason.INVALID_OPERATION;
import static org.hyperledger.besu.evm.frame.ExceptionalHaltReason.PRECOMPILE_ERROR;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.node.app.service.contract.impl.exec.failure.CustomExceptionalHaltReason;
import com.hedera.node.app.service.contract.impl.exec.metrics.ContractMetrics;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.AbstractFullContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.ClprSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HasSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HederaSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HtsSystemContract;
import com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils;
import com.hedera.node.app.service.contract.impl.hevm.HederaWorldUpdater;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Arrays;
import java.util.function.Consumer;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.tuweni.bytes.Bytes;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.gascalculator.GasCalculator;

/**
 * Abstract class for native system contracts.
 * Descendants include {@link HtsSystemContract}, {@link HasSystemContract},
 * and {@link com.hedera.node.app.service.contract.impl.exec.systemcontracts.ClprSystemContract}.
 */
@Singleton
public abstract class AbstractNativeSystemContract extends AbstractFullContract implements HederaSystemContract {
    private static final Logger log = LogManager.getLogger(AbstractNativeSystemContract.class);
    /**
     * Function selector byte length
     */
    public static final int FUNCTION_SELECTOR_LENGTH = 4;

    private static final Bytes SEND_MESSAGE_SELECTOR = Bytes.wrap(SEND_MESSAGE.selector());
    private static final long CLPR_ROUTER_SYSTEM_CONTRACT_NUM = 0x16eL;
    private static final long BESU_QBFT_VERIFIER_SYSTEM_CONTRACT_NUM = 0x16fL;
    private static final long SEI_VERIFIER_SYSTEM_CONTRACT_NUM = 0x170L;
    private static final long ETHEREUM_VERIFIER_SYSTEM_CONTRACT_NUM = 0x171L;
    private static final long CANTON_VERIFIER_SYSTEM_CONTRACT_NUM = 0x173L;
    private static final byte[] CLPR_ROUTER_EVM_ADDRESS = systemContractAddress(0x6e);
    private static final byte[] BESU_QBFT_VERIFIER_EVM_ADDRESS = systemContractAddress(0x6f);
    private static final byte[] SEI_VERIFIER_EVM_ADDRESS = systemContractAddress(0x70);

    private static final byte[] ETHEREUM_VERIFIER_EVM_ADDRESS = systemContractAddress(0x71);
    private static final byte[] CANTON_VERIFIER_EVM_ADDRESS = systemContractAddress(0x73);

    private final CallFactory callFactory;
    private final ContractMetrics contractMetrics;

    protected AbstractNativeSystemContract(
            @NonNull final String name,
            @NonNull final CallFactory callFactory,
            @NonNull final GasCalculator gasCalculator,
            @NonNull final ContractMetrics contractMetrics) {
        super(name, gasCalculator);
        this.callFactory = requireNonNull(callFactory);
        this.contractMetrics = requireNonNull(contractMetrics);
    }

    /**
     * Computes the result synchronously; since the caller cannot resume a suspended frame, calls made this way never
     * schedule child frames (so, e.g., a CLPR {@code sendMessage} fails closed without its authorization).
     */
    @Override
    public FullResult computeFully(
            @NonNull final ContractID contractID, @NonNull final Bytes input, @NonNull final MessageFrame frame) {
        final var completion = new SynchronousCompletion();
        computeFully(contractID, input, frame, completion);
        return requireNonNull(completion.result);
    }

    @Override
    public void computeFully(
            @NonNull final ContractID contractID,
            @NonNull final Bytes input,
            @NonNull final MessageFrame frame,
            @NonNull final Consumer<FullResult> completion) {
        requireNonNull(completion);
        requireNonNull(input);
        requireNonNull(frame);
        final var callType = callTypeOf(frame);
        final var logClprVerifier = isClprVerifierDebugTarget(contractID, input);
        if (logClprVerifier) {
            log.debug(
                    "[CLPR-VERIFY-NATIVE] compute ENTER name={} contractID={} selector={} inputBytes={} "
                            + "callType={} frameStatic={} remainingGas={}",
                    getName(),
                    contractID,
                    selectorOf(input),
                    input.size(),
                    callType,
                    frame.isStatic(),
                    frame.getRemainingGas());
        }
        if (callType == UNQUALIFIED_DELEGATE) {
            if (logClprVerifier) {
                log.warn(
                        "[CLPR-VERIFY-NATIVE] compute HALT name={} contractID={} reason=UNQUALIFIED_DELEGATE",
                        getName(),
                        contractID);
            }
            completion.accept(haltResult(PRECOMPILE_ERROR, frame.getRemainingGas()));
            return;
        }
        final Call call;
        AbstractCallAttempt<?> attempt = null;
        FullResult earlyResult = null;
        try {
            // Bound the input before ABI decoding or executing the call.
            final var maxInputBytes = maxInputBytes(input, frame);
            validateTrue(
                    input.size() >= FUNCTION_SELECTOR_LENGTH && input.size() <= maxInputBytes,
                    INVALID_TRANSACTION_BODY);
            attempt = callFactory.createCallAttemptFrom(contractID, input, callType, frame);
            // check if the calldata size of the call to
            call = attempt.asExecutableCall();
            if (call == null) {
                earlyResult = successResult(Bytes.EMPTY, 0);
            } else {
                if (logClprVerifier) {
                    log.debug(
                            "[CLPR-VERIFY-NATIVE] translator MATCH name={} contractID={} selector={} method={} "
                                    + "sender={} allowsStatic={} frameStatic={}",
                            getName(),
                            contractID,
                            selectorOf(input),
                            call.getSystemContractMethod(),
                            attempt.senderId(),
                            call.allowsStaticFrame(),
                            frame.isStatic());
                }
                if (frame.isStatic() && !call.allowsStaticFrame()) {
                    // FUTURE - we should really set an explicit halt reason here; instead we just halt the frame
                    // without setting a halt reason to simulate mono-service for differential testing
                    if (logClprVerifier) {
                        log.warn(
                                "[CLPR-VERIFY-NATIVE] compute HALT name={} contractID={} selector={} "
                                        + "reason=STATIC_FRAME_NOT_ALLOWED method={}",
                                getName(),
                                contractID,
                                selectorOf(input),
                                call.getSystemContractMethod());
                    }
                    earlyResult = haltResult(contractsConfigOf(frame).precompileHtsDefaultGasCost());
                }
            }
        } catch (final HandleException exception) {
            if (logClprVerifier) {
                log.warn(
                        "[CLPR-VERIFY-NATIVE] translate HANDLE_EXCEPTION name={} contractID={} selector={} status={}",
                        getName(),
                        contractID,
                        selectorOf(input),
                        exception.getStatus());
            }
            if (exception.getStatus().equals(INVALID_TRANSACTION_BODY)) {
                completion.accept(haltResult(INVALID_OPERATION, frame.getRemainingGas()));
                return;
            } else {
                final var enhancement = proxyUpdaterFor(frame).enhancement();
                externalizeFailure(
                        frame.getRemainingGas(),
                        input,
                        Bytes.EMPTY,
                        requireNonNull(attempt),
                        exception.getStatus(),
                        enhancement,
                        contractID);
                completion.accept(revertResult(exception.getStatus(), frame.getRemainingGas()));
                return;
            }
        } catch (final Exception ignore) {
            // Input that cannot be translated to an executable call, for any
            // reason, halts the frame and consumes all remaining gas
            completion.accept(haltResult(INVALID_OPERATION, frame.getRemainingGas()));
            return;
        }
        // Complete outside the try, so a failing completion is never completed again by its catch blocks
        if (earlyResult != null) {
            completion.accept(earlyResult);
            return;
        }
        final var result = resultOfExecuting(
                attempt,
                call,
                input,
                frame,
                contractID,
                completion instanceof SynchronousCompletion ? null : completion);
        if (result != null) {
            completion.accept(result);
        }
    }

    /**
     * Collects the result of a synchronous {@link #computeFully(ContractID, Bytes, MessageFrame)}.
     */
    private static final class SynchronousCompletion implements Consumer<FullResult> {
        @Nullable
        private FullResult result;

        @Override
        public void accept(@NonNull final FullResult result) {
            this.result = requireNonNull(result);
        }
    }

    @SuppressWarnings({"java:S2637", "java:S2259"}) // this function is going to be refactored soon.
    private @Nullable FullResult resultOfExecuting(
            @NonNull final AbstractCallAttempt<?> attempt,
            @NonNull final Call call,
            @NonNull final Bytes input,
            @NonNull final MessageFrame frame,
            @NonNull final ContractID contractID,
            @Nullable final Consumer<FullResult> completion) {
        final Call.PricedResult pricedResult;
        final var logClprVerifier = isClprVerifierDebugTarget(contractID, input);
        try {
            if (logClprVerifier) {
                log.debug(
                        "[CLPR-VERIFY-NATIVE] execute START name={} contractID={} selector={} method={} "
                                + "sender={} remainingGas={}",
                        getName(),
                        contractID,
                        selectorOf(input),
                        call.getSystemContractMethod(),
                        attempt.senderId(),
                        frame.getRemainingGas());
            }
            if (completion != null
                    && call.scheduleChildFrame(
                            frame,
                            () -> completion.accept(requireNonNull(
                                    resultOfExecuting(attempt, call, input, frame, contractID, null))))) {
                return null;
            }
            pricedResult = call.execute(frame);
            final var gasRequirement = pricedResult.fullResult().gasRequirement();
            final var insufficientGas = frame.getRemainingGas() < gasRequirement;
            final var dispatchedRecordBuilder = pricedResult.fullResult().recordBuilder();
            if (logClprVerifier) {
                log.debug(
                        "[CLPR-VERIFY-NATIVE] execute RESULT name={} contractID={} selector={} method={} "
                                + "responseCode={} evmState={} gasRequirement={} remainingGas={} insufficientGas={} "
                                + "recordBuilderPresent={} isViewCall={} outputBytes={}",
                        getName(),
                        contractID,
                        selectorOf(input),
                        call.getSystemContractMethod(),
                        pricedResult.responseCode(),
                        pricedResult.fullResult().result().state(),
                        gasRequirement,
                        frame.getRemainingGas(),
                        insufficientGas,
                        dispatchedRecordBuilder != null,
                        pricedResult.isViewCall(),
                        pricedResult.fullResult().output().size());
            }
            if (dispatchedRecordBuilder != null) {
                if (logClprVerifier) {
                    log.debug(
                            "[CLPR-VERIFY-NATIVE] externalize via recordBuilder name={} contractID={} selector={} "
                                    + "insufficientGas={}",
                            getName(),
                            contractID,
                            selectorOf(input),
                            insufficientGas);
                }
                // (FUTURE) Remove after switching to block stream — BlockStreamBuilder doesn't support
                // contractCallResult.
                final var streamMode =
                        configOf(frame).getConfigData(BlockStreamConfig.class).streamMode();
                if (insufficientGas) {
                    dispatchedRecordBuilder.status(INSUFFICIENT_GAS);
                    final var callData = tuweniToPbjBytes(input);
                    if (streamMode != BLOCKS) {
                        dispatchedRecordBuilder.contractCallResult(pricedResult.asResultOfInsufficientGasRemaining(
                                attempt.senderId(), contractID, callData, frame.getRemainingGas()));
                    }
                    dispatchedRecordBuilder.evmCallTransactionResult(pricedResult.txAsResultOfInsufficientGasRemaining(
                            attempt.senderId(), contractID, callData, frame.getRemainingGas()));
                } else {
                    if (streamMode != BLOCKS) {
                        dispatchedRecordBuilder.contractCallResult(pricedResult.asResultOfCall(
                                attempt.senderId(), contractID, tuweniToPbjBytes(input), frame.getRemainingGas()));
                    }
                    dispatchedRecordBuilder.evmCallTransactionResult(pricedResult.txAsResultOfCall(
                            attempt.senderId(), contractID, tuweniToPbjBytes(input), frame.getRemainingGas()));
                }
            } else if (pricedResult.isViewCall()) {
                final var proxyWorldUpdater = proxyUpdaterFor(frame);
                final var enhancement = proxyWorldUpdater.enhancement();
                // Insufficient gas preempts any other response code
                final var status = insufficientGas ? INSUFFICIENT_GAS : pricedResult.responseCode();
                if (logClprVerifier) {
                    log.debug(
                            "[CLPR-VERIFY-NATIVE] externalize view result name={} contractID={} selector={} status={} "
                                    + "responseCode={} outputBytes={}",
                            getName(),
                            contractID,
                            selectorOf(input),
                            status,
                            pricedResult.responseCode(),
                            insufficientGas
                                    ? 0
                                    : pricedResult.fullResult().output().size());
                }
                if (status == SUCCESS) {
                    enhancement
                            .systemOperations()
                            .externalizeResult(
                                    successResultOf(
                                            attempt.senderId(),
                                            pricedResult.fullResult(),
                                            frame,
                                            !call.allowsStaticFrame()),
                                    pricedResult.responseCode(),
                                    enhancement
                                            .systemOperations()
                                            .syntheticSignedTxForNativeCall(input, contractID, true),
                                    txSuccessResultOf(
                                            attempt.senderId(),
                                            pricedResult.fullResult(),
                                            frame,
                                            !call.allowsStaticFrame()));
                } else {
                    externalizeFailure(
                            gasRequirement,
                            input,
                            insufficientGas
                                    ? Bytes.EMPTY
                                    : pricedResult.fullResult().output(),
                            attempt,
                            status,
                            enhancement,
                            contractID);
                }
            } else if (logClprVerifier) {
                log.debug(
                        "[CLPR-VERIFY-NATIVE] no externalization path name={} contractID={} selector={} "
                                + "responseCode={} evmState={} recordBuilderPresent=false isViewCall=false",
                        getName(),
                        contractID,
                        selectorOf(input),
                        pricedResult.responseCode(),
                        pricedResult.fullResult().result().state());
            }
        } catch (final HandleException handleException) {
            if (handleException.getStatus().equals(INVALID_TRANSACTION_BODY)) {
                log.debug(
                        "{} INVALID_TRANSACTION_BODY: reason=EXECUTE_HANDLE_EXCEPTION contractID={} selector={} "
                                + "method={} inputBytes={} callType={} frameStatic={} remainingGas={} status={}",
                        getName(),
                        contractID,
                        selectorOf(input),
                        call.getSystemContractMethod(),
                        input.size(),
                        callTypeOf(frame),
                        frame.isStatic(),
                        frame.getRemainingGas(),
                        handleException.getStatus(),
                        handleException);
            }
            if (logClprVerifier) {
                log.warn(
                        "[CLPR-VERIFY-NATIVE] execute HANDLE_EXCEPTION name={} contractID={} selector={} status={}",
                        getName(),
                        contractID,
                        selectorOf(input),
                        handleException.getStatus());
            }
            final var fullResult = haltHandleException(handleException, frame.getRemainingGas());
            reportToMetrics(call, fullResult);
            return fullResult;
        } catch (final Exception internal) {
            log.error("Unhandled failure for input {} to native system contract", input, internal);
            final var fullResult = haltResult(PRECOMPILE_ERROR, frame.getRemainingGas());
            reportToMetrics(call, fullResult);
            return fullResult;
        }
        final var fullResult = pricedResult.fullResult();
        reportToMetrics(call, fullResult);
        return fullResult;
    }

    private void reportToMetrics(@NonNull final Call call, @NonNull final FullResult fullResult) {
        contractMetrics.incrementSystemMethodCall(
                call.getSystemContractMethod(), fullResult.result().state());
    }

    private static void externalizeFailure(
            final long gasRequirement,
            @NonNull final Bytes input,
            @NonNull final Bytes output,
            @NonNull final AbstractCallAttempt<?> attempt,
            @NonNull final ResponseCodeEnum status,
            @NonNull final HederaWorldUpdater.Enhancement enhancement,
            @NonNull final ContractID contractID) {
        enhancement
                .systemOperations()
                .externalizeResult(
                        contractFunctionResultFailedFor(
                                attempt.senderId(), output, gasRequirement, status.toString(), contractID),
                        status,
                        enhancement.systemOperations().syntheticSignedTxForNativeCall(input, contractID, true),
                        txResultFailedFor(attempt.senderId(), output, gasRequirement, status.toString(), contractID));
    }

    // potentially other cases could be handled here if necessary; a re-thrown exception is
    // resolved by FrameRunner as an exceptional halt of the whole EVM transaction that
    // preserves the exception's status
    private static FullResult haltHandleException(
            @NonNull final HandleException handleException, final long remainingGas) {
        if (handleException.getStatus().equals(MAX_CHILD_RECORDS_EXCEEDED)) {
            return haltResult(CustomExceptionalHaltReason.INSUFFICIENT_CHILD_RECORDS, remainingGas);
        }
        throw handleException;
    }

    //
    protected abstract FrameUtils.CallType callTypeOf(@NonNull final MessageFrame frame);

    @VisibleForTesting
    static boolean isClprVerifierDebugTarget(@NonNull final ContractID contractID, @NonNull final Bytes input) {
        if (contractID.hasContractNum()) {
            final var num = contractID.contractNumOrThrow();
            return num == CLPR_ROUTER_SYSTEM_CONTRACT_NUM
                    || num == BESU_QBFT_VERIFIER_SYSTEM_CONTRACT_NUM
                    || num == SEI_VERIFIER_SYSTEM_CONTRACT_NUM
                    || num == ETHEREUM_VERIFIER_SYSTEM_CONTRACT_NUM
                    || num == CANTON_VERIFIER_SYSTEM_CONTRACT_NUM;
        }
        if (contractID.hasEvmAddress()) {
            final var evmAddress = contractID.evmAddressOrThrow().toByteArray();
            return Arrays.equals(evmAddress, CLPR_ROUTER_EVM_ADDRESS)
                    || Arrays.equals(evmAddress, BESU_QBFT_VERIFIER_EVM_ADDRESS)
                    || Arrays.equals(evmAddress, SEI_VERIFIER_EVM_ADDRESS)
                    || Arrays.equals(evmAddress, ETHEREUM_VERIFIER_EVM_ADDRESS)
                    || Arrays.equals(evmAddress, CANTON_VERIFIER_EVM_ADDRESS);
        }
        return false;
    }

    private int maxInputBytes(final Bytes input, final MessageFrame frame) {
        if (this instanceof AbstractClprSystemContract) {
            if (this instanceof ClprSystemContract && selectorOf(input).equals(SEND_MESSAGE_SELECTOR)) {
                // Four argument words, two dynamic lengths and at most two words of padding.
                return Math.max(hederaConfigOf(frame).transactionMaxBytes(), MAX_MESSAGE_PAYLOAD_BYTES + 4 + 8 * 32);
            }
            // The verifier ABI also carries the trust anchor and channel context.
            if (isClprDispatch(frame)) {
                return Math.max(
                        configOf(frame)
                                .getConfigData(JumboTransactionsConfig.class)
                                .maxTxnSize(),
                        VERIFIABLE_SYNC_BYTES + VERIFIER_CALL_OVERHEAD_BYTES);
            }
        }
        return hederaConfigOf(frame).transactionMaxBytes();
    }

    @NonNull
    private static Bytes selectorOf(@NonNull final Bytes input) {
        return input.slice(0, Math.min(FUNCTION_SELECTOR_LENGTH, input.size()));
    }

    private static byte[] systemContractAddress(final int lowByte) {
        final var address = new byte[20];
        address[18] = 0x01;
        address[19] = (byte) lowByte;
        return address;
    }
}
