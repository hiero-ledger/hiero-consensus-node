// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.steps;

import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_SUBMIT_BUNDLE;
import static com.hedera.hapi.node.base.HederaFunctionality.STATE_SIGNATURE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.OK;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.NODE;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.SCHEDULED;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.workflows.handle.HandleWorkflow.ALERT_MESSAGE;
import static com.hedera.node.app.workflows.handle.TransactionType.INTERNAL_TRANSACTION;
import static com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory.functionOfTxn;
import static com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory.getKeyVerifier;
import static com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory.getTxnInfoFrom;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.PRE_HANDLE_FAILURE;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.SO_FAR_SO_GOOD;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.UNKNOWN_FAILURE;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;
import static org.hiero.hapi.fees.HighVolumePricingCalculator.HIGH_VOLUME_PRICING_FUNCTIONS;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.fees.AppFeeCharging;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.fees.FeeAccumulator;
import com.hedera.node.app.fees.FeeManager;
import com.hedera.node.app.fees.ResourcePriceCalculatorImpl;
import com.hedera.node.app.records.BlockRecordManager;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.service.entityid.impl.EntityNumGeneratorImpl;
import com.hedera.node.app.service.entityid.impl.WritableEntityIdStoreImpl;
import com.hedera.node.app.service.token.api.FeeStreamBuilder;
import com.hedera.node.app.service.token.api.TokenServiceApi;
import com.hedera.node.app.services.ServiceScopeLookup;
import com.hedera.node.app.signature.AppKeyVerifier;
import com.hedera.node.app.signature.DefaultKeyVerifier;
import com.hedera.node.app.spi.api.ServiceApiProvider;
import com.hedera.node.app.spi.authorization.Authorizer;
import com.hedera.node.app.spi.fees.NodeFeeAccumulator;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.app.store.ServiceApiFactory;
import com.hedera.node.app.store.StoreFactoryImpl;
import com.hedera.node.app.store.WritableStoreFactory;
import com.hedera.node.app.throttle.AppThrottleAdviser;
import com.hedera.node.app.throttle.NetworkUtilizationManager;
import com.hedera.node.app.workflows.TransactionChecker;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.dispatcher.TransactionDispatcher;
import com.hedera.node.app.workflows.handle.Dispatch;
import com.hedera.node.app.workflows.handle.DispatchHandleContext;
import com.hedera.node.app.workflows.handle.DispatchProcessor;
import com.hedera.node.app.workflows.handle.RecordDispatch;
import com.hedera.node.app.workflows.handle.TransactionType;
import com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory;
import com.hedera.node.app.workflows.handle.record.TokenContextImpl;
import com.hedera.node.app.workflows.handle.stack.SavepointStackImpl;
import com.hedera.node.app.workflows.prehandle.PreHandleContextImpl;
import com.hedera.node.app.workflows.prehandle.PreHandleResult;
import com.hedera.node.app.workflows.prehandle.PreHandleWorkflow;
import com.hedera.node.app.workflows.prehandle.PreHandleWorkflow.ShortCircuitCallback;
import com.hedera.node.app.workflows.purechecks.PureChecksContextImpl;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.ConsensusConfig;
import com.hedera.node.config.data.ContractsConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.data.SchedulingConfig;
import com.hedera.node.config.types.StreamMode;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.main.model.ConsensusLayerConstants;
import org.hiero.consensus.main.model.ConsensusTransaction;

@Singleton
public class ParentTxnFactory {
    private static final Logger log = LogManager.getLogger(ParentTxnFactory.class);

    private final ConfigProvider configProvider;
    private final ImmediateStateChangeListener immediateStateChangeListener;
    private final BoundaryStateChangeListener boundaryStateChangeListener;
    private final PreHandleWorkflow preHandleWorkflow;
    private final Authorizer authorizer;
    private final NetworkInfo networkInfo;
    private final FeeManager feeManager;
    private final AppFeeCharging appFeeCharging;
    private final DispatchProcessor dispatchProcessor;
    private final ServiceScopeLookup serviceScopeLookup;
    private final ExchangeRateManager exchangeRateManager;
    private final TransactionDispatcher dispatcher;
    private final NetworkUtilizationManager networkUtilizationManager;
    private final StreamMode streamMode;
    private final BlockRecordManager blockRecordManager;
    private final BlockStreamManager blockStreamManager;
    private final ChildDispatchFactory childDispatchFactory;
    private final TransactionChecker transactionChecker;
    private final Map<Class<?>, ServiceApiProvider<?>> apiProviders;
    private final NodeFeeAccumulator nodeFeeAccumulator;
    private final int transactionOffsetNanos;

    @Inject
    public ParentTxnFactory(
            @NonNull final ConfigProvider configProvider,
            @NonNull final ImmediateStateChangeListener immediateStateChangeListener,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final PreHandleWorkflow preHandleWorkflow,
            @NonNull final Authorizer authorizer,
            @NonNull final NetworkInfo networkInfo,
            @NonNull final FeeManager feeManager,
            @NonNull final AppFeeCharging appFeeCharging,
            @NonNull final DispatchProcessor dispatchProcessor,
            @NonNull final ServiceScopeLookup serviceScopeLookup,
            @NonNull final ExchangeRateManager exchangeRateManager,
            @NonNull final TransactionDispatcher dispatcher,
            @NonNull final NetworkUtilizationManager networkUtilizationManager,
            @NonNull final BlockRecordManager blockRecordManager,
            @NonNull final BlockStreamManager blockStreamManager,
            @NonNull final ChildDispatchFactory childDispatchFactory,
            @NonNull final TransactionChecker transactionChecker,
            @NonNull final Map<Class<?>, ServiceApiProvider<?>> apiProviders,
            @NonNull final NodeFeeAccumulator nodeFeeAccumulator,
            @Named("transactionOffsetNanos") final int transactionOffsetNanos) {
        this.configProvider = requireNonNull(configProvider);
        this.immediateStateChangeListener = requireNonNull(immediateStateChangeListener);
        this.boundaryStateChangeListener = requireNonNull(boundaryStateChangeListener);
        this.preHandleWorkflow = requireNonNull(preHandleWorkflow);
        this.authorizer = requireNonNull(authorizer);
        this.networkInfo = requireNonNull(networkInfo);
        this.feeManager = requireNonNull(feeManager);
        this.appFeeCharging = requireNonNull(appFeeCharging);
        this.dispatcher = requireNonNull(dispatcher);
        this.networkUtilizationManager = requireNonNull(networkUtilizationManager);
        this.dispatchProcessor = requireNonNull(dispatchProcessor);
        this.serviceScopeLookup = requireNonNull(serviceScopeLookup);
        this.exchangeRateManager = requireNonNull(exchangeRateManager);
        this.blockStreamManager = requireNonNull(blockStreamManager);
        this.blockRecordManager = requireNonNull(blockRecordManager);
        this.childDispatchFactory = requireNonNull(childDispatchFactory);
        this.streamMode = configProvider
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .streamMode();
        this.transactionChecker = requireNonNull(transactionChecker);
        this.apiProviders = requireNonNull(apiProviders);
        this.nodeFeeAccumulator = requireNonNull(nodeFeeAccumulator);
        this.transactionOffsetNanos = transactionOffsetNanos;
    }

    /**
     * Returns whether a {@link PreHandleResult} should be categorized as a node or user transaction.
     *
     * @param preHandleResult the pre-handle result
     * @return the transaction category
     */
    public static HandleContext.TransactionCategory getTxnCategory(@NonNull final PreHandleResult preHandleResult) {
        requireNonNull(preHandleResult);
        return preHandleResult.txnInfoOrThrow().signatureMap().sigPair().isEmpty() ? NODE : USER;
    }

    /**
     * Creates a new {@link ParentTxn} instance from the given parameters.
     *
     * @param state the state the transaction will be applied to
     * @param creatorInfo the node information of the creator
     * @param platformTxn the transaction itself
     * @param consensusNow the current consensus time
     * @param shortCircuitCallback A callback to be called when encountering any short-circuiting
     * transaction type
     * @return the new top-level transaction, or {@code null} if the transaction is not parseable
     */
    public @Nullable ParentTxn createTopLevelTxn(
            @NonNull final State state,
            @Nullable final NodeInfo creatorInfo,
            @NonNull final ConsensusTransaction platformTxn,
            @NonNull final Instant consensusNow,
            @NonNull final ShortCircuitCallback shortCircuitCallback) {
        requireNonNull(state);
        requireNonNull(platformTxn);
        requireNonNull(consensusNow);
        requireNonNull(shortCircuitCallback);
        final var config = configProvider.getConfiguration();
        var stack = createRootSavepointStack(state);
        var readableStoreFactory = new ReadableStoreFactoryImpl(stack);
        final var preHandleResult = preHandleWorkflow.getCurrentPreHandleResult(
                creatorInfo, platformTxn, readableStoreFactory, shortCircuitCallback);
        // In case we got this without a prehandle call, ensure there's metadata for quiescence controller
        if (platformTxn.getMetadata() == null) {
            log.error(
                    "Transaction {} has no metadata (preHandleResult={}), creating one", platformTxn, preHandleResult);
            platformTxn.setMetadata(preHandleResult);
        }
        final var txnInfo = preHandleResult.txInfo();
        if (txnInfo == null) {
            log.error(
                    "Node {} submitted an unparseable transaction {}",
                    creatorInfo != null ? creatorInfo.nodeId() : null,
                    platformTxn);
            return null;
        }
        if (creatorInfo == null || txnInfo.functionality() == STATE_SIGNATURE_TRANSACTION) {
            return null;
        }
        if (txnInfo.functionality() == CLPR_SUBMIT_BUNDLE) {
            // A bundle dispatches a callback for each of its messages, so it gets more following records. Pre-handle
            // only read through the first stack, so replace it before handling starts.
            stack = createRootSavepointStack(state, clprSubmitBundleFollowingRecords(config, transactionOffsetNanos));
            readableStoreFactory = new ReadableStoreFactoryImpl(stack);
        }
        final var tokenContext = new TokenContextImpl(
                config,
                stack,
                consensusNow,
                new WritableEntityIdStoreImpl(stack.getWritableStates(EntityIdService.NAME)));
        return new ParentTxn(
                txnInfo.functionality(),
                consensusNow,
                state,
                txnInfo,
                tokenContext,
                stack,
                preHandleResult,
                readableStoreFactory,
                config,
                creatorInfo);
    }

    /**
     * Creates a new {@link ParentTxn} for a transaction triggered by a system state transition
     * like the passage of consensus time or a software upgrade.
     *
     * @param state the state the transaction will be applied to
     * @param creatorInfo the node information of the creator
     * @param consensusNow the current consensus time
     * @param type the type of the transaction
     * @param body system transaction body
     * @return the new user transaction
     */
    public ParentTxn createSystemTxn(
            @NonNull final State state,
            @NonNull final NodeInfo creatorInfo,
            @NonNull final Instant consensusNow,
            @NonNull final TransactionType type,
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body) {
        requireNonNull(state);
        requireNonNull(creatorInfo);
        requireNonNull(consensusNow);
        requireNonNull(type);
        requireNonNull(payerId);
        requireNonNull(body);
        final var config = configProvider.getConfiguration();
        final var stack = createRootSavepointStack(state);
        final var readableStoreFactory = new ReadableStoreFactoryImpl(stack);
        final var functionality = functionOfTxn(body);
        final var preHandleResult =
                preHandleSystemTransaction(body, payerId, config, readableStoreFactory, creatorInfo, type);
        final var entityIdStore = new WritableEntityIdStoreImpl(stack.getWritableStates(EntityIdService.NAME));
        final var tokenContext = new TokenContextImpl(config, stack, consensusNow, entityIdStore);
        return new ParentTxn(
                functionality,
                consensusNow,
                state,
                preHandleResult.txnInfoOrThrow(),
                tokenContext,
                stack,
                preHandleResult,
                readableStoreFactory,
                config,
                creatorInfo);
    }

    /**
     * Creates a new {@link Dispatch} instance for this user transaction in the given context.
     *
     * @param parentTxn user transaction
     * @param exchangeRates the exchange rates to use
     * @return the new dispatch instance
     */
    public Dispatch createDispatch(@NonNull final ParentTxn parentTxn, @NonNull final ExchangeRateSet exchangeRates) {
        requireNonNull(parentTxn);
        requireNonNull(exchangeRates);
        final var preHandleResult = parentTxn.preHandleResult();
        final var keyVerifier = new DefaultKeyVerifier(
                parentTxn.config().getConfigData(HederaConfig.class), preHandleResult.getVerificationResults());
        final var category = getTxnCategory(preHandleResult);
        final var baseBuilder = parentTxn.initBaseBuilder(exchangeRates);
        return createDispatch(parentTxn, baseBuilder, keyVerifier, category, DispatchMetadata.EMPTY_METADATA);
    }

    /**
     * Creates a new {@link Dispatch} instance for this user transaction in the given context.
     *
     * @param parentTxn user transaction
     * @param baseBuilder the base record builder
     * @param keyVerifierCallback key verifier callback
     * @param category transaction category
     * @return the new dispatch instance
     */
    public Dispatch createDispatch(
            @NonNull final ParentTxn parentTxn,
            @NonNull final StreamBuilder baseBuilder,
            @NonNull final Predicate<Key> keyVerifierCallback,
            @NonNull final HandleContext.TransactionCategory category) {
        final var config = parentTxn.config();
        final var keyVerifier = getKeyVerifier(keyVerifierCallback, config, emptySet());
        return createDispatch(parentTxn, baseBuilder, keyVerifier, category, DispatchMetadata.EMPTY_METADATA);
    }

    /**
     * Creates a new {@link Dispatch} instance for a transaction in the given context with provided dispatch metadata.
     *
     * @param parentTxn
     * @param baseBuilder
     * @param keyVerifierCallback
     * @param category
     * @param dispatchMetadata
     * @return the new dispatch instance
     */
    public Dispatch createDispatch(
            @NonNull final ParentTxn parentTxn,
            @NonNull final StreamBuilder baseBuilder,
            @NonNull final Predicate<Key> keyVerifierCallback,
            @NonNull final HandleContext.TransactionCategory category,
            @NonNull final DispatchMetadata dispatchMetadata) {
        final var config = parentTxn.config();
        final var keyVerifier = getKeyVerifier(keyVerifierCallback, config, emptySet());
        return createDispatch(parentTxn, baseBuilder, keyVerifier, category, dispatchMetadata);
    }

    /**
     * Creates the root dispatch for the given parent transaction.
     *
     * @param parentTxn the parent transaction
     * @param baseBuilder the base stream builder
     * @param keyVerifier the key verifier to use for the dispatch
     * @param transactionCategory the transaction category
     * @return the new dispatch
     */
    private Dispatch createDispatch(
            @NonNull final ParentTxn parentTxn,
            @NonNull final StreamBuilder baseBuilder,
            @NonNull final AppKeyVerifier keyVerifier,
            @NonNull final HandleContext.TransactionCategory transactionCategory,
            @NonNull final DispatchMetadata dispatchMetadata) {
        final var config = parentTxn.config();
        final var txnInfo = parentTxn.txnInfo();
        final var preHandleResult = parentTxn.preHandleResult();
        final var stack = parentTxn.stack();
        final var consensusNow = parentTxn.consensusNow();
        // The applied congestion multiplier is not saved in state; re-evaluate it at this transaction's
        // consensus time so a node that restarted or reconnected charges the same fee as its peers
        networkUtilizationManager.refreshCongestionMultipliers(consensusNow);
        final var creatorInfo = parentTxn.creatorInfo();
        final var tokenContextImpl = parentTxn.tokenContextImpl();
        final var entityIdStore = new WritableEntityIdStoreImpl(stack.getWritableStates(EntityIdService.NAME));

        final var readableStoreFactory = new ReadableStoreFactoryImpl(stack);
        final var entityNumGenerator = new EntityNumGeneratorImpl(entityIdStore);
        final var writableStoreFactory =
                new WritableStoreFactory(stack, serviceScopeLookup.getServiceName(txnInfo.txBody()), entityIdStore);
        final var serviceApiFactory = new ServiceApiFactory(stack, config, apiProviders, nodeFeeAccumulator);
        final var priceCalculator =
                new ResourcePriceCalculatorImpl(consensusNow, txnInfo, feeManager, readableStoreFactory);
        final var storeFactory = new StoreFactoryImpl(readableStoreFactory, writableStoreFactory, serviceApiFactory);
        final var throttleAdvisor = new AppThrottleAdviser(networkUtilizationManager, consensusNow);
        final var feeAccumulator = new FeeAccumulator(
                serviceApiFactory.getApi(TokenServiceApi.class), (FeeStreamBuilder) baseBuilder, stack);
        final var dispatchHandleContext = new DispatchHandleContext(
                consensusNow,
                creatorInfo,
                txnInfo,
                config,
                authorizer,
                streamMode == BLOCKS ? blockStreamManager : blockRecordManager,
                priceCalculator,
                feeManager,
                appFeeCharging,
                storeFactory,
                requireNonNull(txnInfo.payerID()),
                keyVerifier,
                txnInfo.functionality(),
                preHandleResult.payerKey() == null ? Key.DEFAULT : preHandleResult.payerKey(),
                exchangeRateManager,
                stack,
                entityNumGenerator,
                dispatcher,
                networkInfo,
                childDispatchFactory,
                dispatchProcessor,
                throttleAdvisor,
                feeAccumulator,
                dispatchMetadata,
                transactionChecker,
                preHandleResult.innerResults(),
                preHandleWorkflow,
                transactionCategory);
        final var fees = dispatcher.dispatchComputeFees(dispatchHandleContext);
        final boolean isHighVolumePriced =
                txnInfo.txBody().highVolume() && HIGH_VOLUME_PRICING_FUNCTIONS.contains(txnInfo.functionality());
        // High-volume pricing and congestion multipliers are mutually exclusive; only record the
        // one that was actually applied to the fee so the block stream is not misleading.
        if (streamMode != RECORDS && !isHighVolumePriced) {
            final var congestionMultiplier = feeManager.congestionMultiplierFor(
                    txnInfo.txBody(), txnInfo.functionality(), storeFactory.asReadOnly());
            if (congestionMultiplier > 1) {
                baseBuilder.congestionMultiplier(congestionMultiplier);
            }
        }
        if (isHighVolumePriced) {
            baseBuilder.highVolumePricingMultiplier(fees.highVolumeMultiplier());
        }
        return new RecordDispatch(
                baseBuilder,
                config,
                fees,
                txnInfo,
                requireNonNull(txnInfo.payerID()),
                readableStoreFactory,
                feeAccumulator,
                keyVerifier,
                creatorInfo,
                consensusNow,
                preHandleResult.getHollowAccounts(),
                dispatchHandleContext,
                stack,
                transactionCategory,
                tokenContextImpl,
                preHandleResult,
                transactionCategory == SCHEDULED
                        ? HandleContext.ConsensusThrottling.OFF
                        : HandleContext.ConsensusThrottling.ON,
                null);
    }

    /**
     * Creates a new root savepoint stack for the given state and transaction type, where genesis and
     * post-upgrade transactions have the maximum number of preceding records; and other transaction
     * types only support the number of preceding records specified in the network configuration.
     *
     * @param state the state the stack is based on
     * @return the new root savepoint stack
     */
    private SavepointStackImpl createRootSavepointStack(@NonNull final State state) {
        return createRootSavepointStack(
                state,
                configProvider
                        .getConfiguration()
                        .getConfigData(ConsensusConfig.class)
                        .handleMaxFollowingRecords());
    }

    /**
     * Returns the following records a {@code ClprSubmitBundle} gets: {@code
     * consensus.handle.maxClprSubmitBundleFollowingRecords}, but no fewer than other transactions get, and no more than
     * end before the consensus time the next transaction reserves for system transactions and its preceding records.
     *
     * <p>The platform spaces transactions {@link ConsensusLayerConstants#MIN_TRANS_TIMESTAMP_INCR_NANOS} apart, so the
     * time between transactions is the smaller of that and {@code scheduling.consTimeSeparationNanos}. The next
     * transaction's system transactions and preceding records start {@code transactionOffsetNanos} before it. That
     * offset is fixed at startup, so a later change to the properties it is computed from does not move it.
     *
     * @param config the configuration
     * @param transactionOffsetNanos the startup offset for system transactions and preceding records, in nanoseconds
     * @return the maximum number of following records for a {@code ClprSubmitBundle}
     */
    static int clprSubmitBundleFollowingRecords(@NonNull final Configuration config, final int transactionOffsetNanos) {
        final var consensusConfig = config.getConfigData(ConsensusConfig.class);
        final var schedulingConfig = config.getConfigData(SchedulingConfig.class);
        final int separationNanos = (int) Math.min(
                schedulingConfig.consTimeSeparationNanos(), ConsensusLayerConstants.MIN_TRANS_TIMESTAMP_INCR_NANOS);
        final int ceiling = separationNanos - transactionOffsetNanos - 1;
        return Math.max(
                consensusConfig.handleMaxFollowingRecords(),
                Math.min(consensusConfig.handleMaxClprSubmitBundleFollowingRecords(), ceiling));
    }

    /**
     * Creates a new root savepoint stack like {@link #createRootSavepointStack(State)}, but with the given number of
     * following records.
     *
     * @param state the state the stack is based on
     * @param maxFollowingRecords the maximum number of following records
     * @return the new root savepoint stack
     */
    private SavepointStackImpl createRootSavepointStack(@NonNull final State state, final int maxFollowingRecords) {
        final var config = configProvider.getConfiguration();
        final var consensusConfig = config.getConfigData(ConsensusConfig.class);
        final var blockStreamConfig = config.getConfigData(BlockStreamConfig.class);
        final var contractsConfig = config.getConfigData(ContractsConfig.class);
        return SavepointStackImpl.newRootStack(
                state,
                consensusConfig.handleMaxPrecedingRecords(),
                maxFollowingRecords,
                boundaryStateChangeListener,
                immediateStateChangeListener,
                blockStreamConfig.streamMode(),
                contractsConfig.maxSerializedTraceDataBytes(),
                blockStreamManager::isSavepointOutputSuppressed);
    }

    /**
     * Creates the {@link PreHandleResult} for a system transaction, which never has additional cryptographic
     * signatures that need to be verified; hence the pre-handle process is much simpler.
     *
     * @param body the system transaction body
     * @param payerId the payer of the transaction
     * @param config the current configuration
     * @param readableStoreFactory the readable store factory
     * @param type the type of the transaction
     * @return the pre-handle result
     */
    private PreHandleResult preHandleSystemTransaction(
            @NonNull final TransactionBody body,
            @NonNull final AccountID payerId,
            @NonNull final Configuration config,
            @NonNull final ReadableStoreFactory readableStoreFactory,
            @NonNull final NodeInfo creatorInfo,
            @NonNull final TransactionType type) {

        final var txInfo = getTxnInfoFrom(payerId, body);
        // Internal transactions are synthetic and do not require pre-handle checks.
        if (type == INTERNAL_TRANSACTION) {
            return new PreHandleResult(
                    payerId, null, SO_FAR_SO_GOOD, OK, txInfo, Set.of(), Set.of(), Set.of(), Map.of(), null, 0);
        }
        try {
            final var pureChecksContext = new PureChecksContextImpl(body, dispatcher);
            dispatcher.dispatchPureChecks(pureChecksContext);
            final var preHandleContext = new PreHandleContextImpl(
                    readableStoreFactory, body, payerId, config, dispatcher, transactionChecker, creatorInfo);
            dispatcher.dispatchPreHandle(preHandleContext);
            return new PreHandleResult(
                    null,
                    null,
                    SO_FAR_SO_GOOD,
                    OK,
                    txInfo,
                    preHandleContext.requiredKeyRequirements(),
                    null,
                    preHandleContext.requiredHollowAccounts(),
                    null,
                    null,
                    0);
        } catch (final PreCheckException e) {
            return failedSystemPreHandle(PRE_HANDLE_FAILURE, e.responseCode(), txInfo);
        } catch (final RuntimeException e) {
            // An unexpected failure while checking one system transaction must not escape to its caller, where it
            // would abort the processing of every other transaction in the same batch (e.g. the other schedules
            // expiring in the same interval); fail just this transaction instead. This is still a software bug,
            // so keep the alert marker in the log
            log.error(
                    "{} - unexpected exception while pre-handling system transaction {} ({})",
                    ALERT_MESSAGE,
                    txInfo.transactionID(),
                    txInfo.functionality(),
                    e);
            return failedSystemPreHandle(UNKNOWN_FAILURE, FAIL_INVALID, txInfo);
        }
    }

    /**
     * Returns the pre-handle result of a system transaction whose checks failed with the given status and
     * response code, so that it is dispatched only to be charged and externalized as failed.
     *
     * @param status the pre-handle status
     * @param responseCode the response code to externalize
     * @param txInfo the transaction info
     * @return the failed pre-handle result
     */
    private static PreHandleResult failedSystemPreHandle(
            @NonNull final PreHandleResult.Status status,
            @NonNull final ResponseCodeEnum responseCode,
            @NonNull final TransactionInfo txInfo) {
        return new PreHandleResult(
                null, null, status, responseCode, txInfo, emptySet(), null, emptySet(), null, null, 0);
    }
}
