// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_PAYLOAD_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_RUNNING_HASH_MISMATCH;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_EVM_ADDRESS_BYTES;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_SERVICE_ACCOUNT_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.MESSAGE_QUEUE_STATE_ID;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.esaulpaugh.headlong.abi.Function;
import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.ResponseHeader;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.contract.ContractCallLocalResponse;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprControlMessage;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessageKey;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.transaction.Response;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.fees.FeeManager;
import com.hedera.node.app.service.clpr.ClprChannelLifecycle;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.service.clpr.impl.ClprHashUtils;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierFactory;
import com.hedera.node.app.service.contract.impl.handlers.ContractCallLocalHandler;
import com.hedera.node.app.service.contract.impl.handlers.ContractHandlers;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.app.spi.records.RecordCache;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.QueryContext;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import com.swirlds.state.spi.ReadableKVState;
import com.swirlds.state.spi.ReadableSingletonState;
import com.swirlds.state.spi.ReadableStates;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprBundlePrevalidatorTest {
    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);
    private static final Bytes PROOF = Bytes.fromHex("010203");
    private static final ContractID VERIFIER =
            ContractID.newBuilder().contractNum(1234).build();
    private static final long VERIFIER_GAS = 5_000_000L;
    private static final ClprChannel CHANNEL = ClprChannel.newBuilder()
            .channelId(CHANNEL_ID)
            .status(ClprChannelStatus.ACTIVE)
            .verifierContract(VERIFIER)
            .trustAnchor(Bytes.fromHex("ab"))
            .channelContext(Bytes.fromHex("cdef"))
            .nextMessageId(3)
            .receivedRunningHash(ZERO_HASH)
            .build();
    private static final ClprLedgerConfiguration LEDGER_CONFIG = ClprLedgerConfiguration.newBuilder()
            .protocolVersion(1)
            .throttles(ClprThrottles.newBuilder()
                    .maxSyncBytes(1024)
                    .maxQueueDepth(10)
                    .maxMessagesPerBundle(10)
                    .maxMessagePayloadBytes(1024))
            .build();
    private static final Timestamp EARLIER_CONFIG =
            Timestamp.newBuilder().seconds(100).nanos(1).build();
    private static final Timestamp LATER_CONFIG =
            Timestamp.newBuilder().seconds(100).nanos(2).build();
    private static final ClprSyncPayload PAYLOAD = ClprSyncPayload.newBuilder()
            .channelId(CHANNEL_ID)
            .bundlePayload(PROOF)
            .build();

    @Mock
    private Supplier<AutoCloseableWrapper<State>> stateAccessor;

    @Mock
    private State state;

    @Mock
    private ReadableStates clprStates;

    @Mock
    private ReadableStates entityStates;

    @Mock
    private ReadableKVState<ProtoBytes, ClprChannel> channels;

    @Mock
    private ReadableKVState<ClprMessageKey, ClprMessageValue> queue;

    @Mock
    private ReadableSingletonState<ClprLedgerConfiguration> ledgerConfig;

    @Mock
    private Runnable releaseState;

    @Mock
    private Configuration configuration;

    @Mock
    private ClprConfig config;

    @Mock
    private Supplier<ContractHandlers> handlersSupplier;

    @Mock
    private ContractHandlers handlers;

    @Mock
    private ContractCallLocalHandler localHandler;

    @Mock
    private RecordCache recordCache;

    @Mock
    private ExchangeRateManager exchangeRateManager;

    @Mock
    private FeeManager feeManager;

    @Mock
    private ClprChannelLifecycle channelLifecycle;

    private final ClprBundleValidator validator = spy(new ClprBundleValidator());
    private final ClprVerifierFactory verifierFactory = spy(new ClprVerifierFactory());
    private ClprBundlePrevalidator subject;

    @BeforeEach
    void setUp() {
        lenient()
                .when(configuration.getConfigData(JumboTransactionsConfig.class))
                .thenReturn(com.hedera.node.config.testfixtures.HederaTestConfigBuilder.createConfig()
                        .getConfigData(JumboTransactionsConfig.class));
        lenient().when(configuration.getConfigData(ClprConfig.class)).thenReturn(config);
        lenient().when(config.enabled()).thenReturn(true);
        lenient().when(config.verifierGasLimit()).thenReturn(VERIFIER_GAS);
        lenient().when(stateAccessor.get()).thenAnswer(ignored -> new AutoCloseableWrapper<>(state, releaseState));
        lenient().when(state.getReadableStates(ClprService.NAME)).thenReturn(clprStates);
        lenient().when(state.getReadableStates(EntityIdService.NAME)).thenReturn(entityStates);
        lenient()
                .when(clprStates.<ProtoBytes, ClprChannel>get(CHANNELS_STATE_ID))
                .thenReturn(channels);
        lenient()
                .when(clprStates.<ClprMessageKey, ClprMessageValue>get(MESSAGE_QUEUE_STATE_ID))
                .thenReturn(queue);
        lenient()
                .when(clprStates.<ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID))
                .thenReturn(ledgerConfig);
        lenient().when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(CHANNEL);
        lenient().when(ledgerConfig.get()).thenReturn(LEDGER_CONFIG);
        lenient().when(handlersSupplier.get()).thenReturn(handlers);
        lenient().when(handlers.contractCallLocalHandler()).thenReturn(localHandler);
        subject = new ClprBundlePrevalidator(
                stateAccessor,
                validator,
                verifierFactory,
                handlersSupplier,
                recordCache,
                exchangeRateManager,
                feeManager,
                () -> channelLifecycle);
    }

    @AfterEach
    void neverRequestsWritableStateOrFeeServices() {
        verify(state, never()).getWritableStates(anyString());
        verifyNoInteractions(recordCache, exchangeRateManager, feeManager);
    }

    @Test
    void rejectsDisabledServiceBeforeAcquiringState() {
        when(config.enabled()).thenReturn(false);

        assertRejected(PAYLOAD, CLPR_NOT_ENABLED);

        verifyNoInteractions(stateAccessor, verifierFactory, handlersSupplier, releaseState);
    }

    @Test
    void rejectsShortChannelIdBeforeAcquiringState() {
        assertRejected(PAYLOAD.copyBuilder().channelId(Bytes.fromHex("01")).build(), INVALID_TRANSACTION_BODY);

        verifyNoInteractions(stateAccessor, verifierFactory, handlersSupplier, releaseState);
    }

    @Test
    void rejectsUnknownChannelAndClosesStateBeforeProofVerification() {
        when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(null);

        assertRejected(PAYLOAD, CLPR_CHANNEL_NOT_FOUND);

        verify(releaseState).run();
        verifyNoInteractions(verifierFactory, handlersSupplier);
    }

    @ParameterizedTest
    @EnumSource(
            value = ClprChannelStatus.class,
            names = {"CLOSED", "PENDING"})
    void rejectsInadmissibleChannelBeforeProofVerification(final ClprChannelStatus status) {
        when(channels.get(new ProtoBytes(CHANNEL_ID)))
                .thenReturn(CHANNEL.copyBuilder().status(status).build());

        assertRejected(PAYLOAD, CLPR_INVALID_CHANNEL_STATUS);

        verify(releaseState).run();
        verifyNoInteractions(verifierFactory, handlersSupplier);
    }

    @Test
    void rejectsOversizedPayloadBeforeResolvingOrCallingVerifier() {
        assertRejected(
                PAYLOAD.copyBuilder().bundlePayload(Bytes.wrap(new byte[1025])).build(), CLPR_PAYLOAD_TOO_LARGE);

        verify(releaseState).run();
        verifyNoInteractions(verifierFactory, handlersSupplier);
    }

    @Test
    void prevalidationAppliesConsensusCalldataLimitToEncodedVerifierCall() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize())
                .thenReturn(Math.toIntExact(encodedVerifierCall().length()) - 1);
        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);
        verifyNoInteractions(localHandler);
    }

    @Test
    void verifiesProofLocallyAndChecksAttestedContentAgainstTheSameReadOnlyState() throws PreCheckException {
        final var expectedCall = encodedVerifierCall();
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(Math.toIntExact(expectedCall.length()));
        final var content = bundle(List.of(dataPayload()));
        givenLocalReturn(content);

        subject.validate(PAYLOAD, configuration);

        verify(validator).prevalidate(CHANNEL, content, LEDGER_CONFIG);
        // The working channel has room for a reply, so admission needs no queue scan.
        verify(validator, never()).validate(any(), any(), any());
        verify(validator, never()).validateReplies(any(), any(), any(), anyInt());
        verifyNoInteractions(queue);
        verify(channelLifecycle).recordPeerObservedManifestVersion(CHANNEL_ID, 9L);
        verify(releaseState).run();
        final var contextCaptor = ArgumentCaptor.forClass(QueryContext.class);
        verify(localHandler).findResponse(contextCaptor.capture(), any());
        final var context = contextCaptor.getValue();
        final var query = context.query().contractCallLocalOrThrow();
        assertThat(query.contractID()).isEqualTo(VERIFIER);
        assertThat(query.gas()).isEqualTo(VERIFIER_GAS);
        assertThat(query.functionParameters()).isEqualTo(expectedCall);
        assertThat(context.payer()).isEqualTo(CLPR_SERVICE_ACCOUNT_ID);
        assertThat(context.clprDispatchMetadata().senderId()).isEqualTo(CLPR_SERVICE_ACCOUNT_ID);
        assertThat(context.clprDispatchMetadata().senderAddress()).isEqualTo(CLPR_EVM_ADDRESS_BYTES);
    }

    @Test
    void fullQueueDefersDataButAllowsAnAcknowledgementThatMakesAPrefixFit() throws PreCheckException {
        when(ledgerConfig.get())
                .thenReturn(LEDGER_CONFIG
                        .copyBuilder()
                        .throttles(
                                LEDGER_CONFIG.throttlesOrThrow().copyBuilder().maxQueueDepth(1))
                        .build());
        final var content = bundle(List.of(dataPayload(), dataPayload()));
        givenLocalReturn(content);

        assertRejected(PAYLOAD, CLPR_QUEUE_FULL);

        final var receipt = content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(1))
                .build();
        givenLocalReturn(receipt);
        final var oneWay = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.DEFAULT)
                .build();
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(oneWay).build());
        subject.validate(PAYLOAD, configuration);
    }

    @Test
    void laterDataOnlyFrameWaitsForCapacityAndIsReconsideredOnTheNextSync() throws PreCheckException {
        final var content = bundle(List.of(dataPayload()));
        givenLocalReturn(content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().nextMessageId(4))
                .build());
        when(ledgerConfig.get())
                .thenReturn(
                        LEDGER_CONFIG
                                .copyBuilder()
                                .throttles(LEDGER_CONFIG
                                        .throttlesOrThrow()
                                        .copyBuilder()
                                        .maxQueueDepth(1))
                                .build(),
                        LEDGER_CONFIG);

        assertRejected(PAYLOAD, CLPR_QUEUE_FULL);
        subject.validate(PAYLOAD, configuration);
        verifyNoInteractions(queue);
    }

    @Test
    void fullQueueWithAnInconclusiveReceiptReadLeavesOrderingToConsensus() throws PreCheckException {
        when(ledgerConfig.get())
                .thenReturn(LEDGER_CONFIG
                        .copyBuilder()
                        .throttles(
                                LEDGER_CONFIG.throttlesOrThrow().copyBuilder().maxQueueDepth(1))
                        .build());
        final var content = bundle(List.of(dataPayload()));
        givenLocalReturn(content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(1))
                .build());

        subject.validate(PAYLOAD, configuration);
        // Read by the capacity check, and by the check whether the acknowledgement waits for a reply.
        verify(queue, times(2)).get(new ClprMessageKey(CHANNEL_ID, 1));
    }

    @Test
    void anchorGrowthIsDeferredUntilTheOversizedSlotIsAcknowledged() throws PreCheckException {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(64 * 1024);
        final var channel = CHANNEL.copyBuilder()
                .peerThrottles(ClprThrottles.newBuilder().maxSyncBytes(4 * 1024 * 1024))
                .build();
        when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(channel);
        final var queued = ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder().messageData(Bytes.wrap(new byte[12 * 1024])))
                .build();
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(queued).build());
        givenLocalReturn(ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.wrap(new byte[32 * 1024]))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build());

        assertRejected(PAYLOAD, CLPR_QUEUE_FULL);

        when(channels.get(new ProtoBytes(CHANNEL_ID)))
                .thenReturn(channel.copyBuilder().ackedMessageId(1).build());
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 2)))
                .thenReturn(ClprMessageValue.newBuilder().payload(dataPayload()).build());
        subject.validate(PAYLOAD, configuration);
    }

    @Test
    void rejectsAnUnsendableSuccessorAnchorBeforeGossipEvenWithAnEmptyQueue() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(64 * 1024);
        final var channel = CHANNEL.copyBuilder()
                .nextMessageId(1)
                .peerThrottles(ClprThrottles.newBuilder().maxSyncBytes(4 * 1024 * 1024))
                .endpointManifest(ClprEndpointManifest.newBuilder()
                        .endpoints(ClprEndpoint.newBuilder()
                                .tlsCertificate(Bytes.wrap(new byte[15 * 1024]))
                                .build()))
                .build();
        when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(channel);
        givenLocalReturn(ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.wrap(new byte[32 * 1024]))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build());

        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);
        verifyNoInteractions(queue);
    }

    private static Bytes encodedVerifierCall() {
        return Bytes.wrap(new Function("verifyBundle(bytes,bytes,bytes)", "()")
                .encodeCall(Tuple.of(
                        PROOF.toByteArray(),
                        CHANNEL.trustAnchor().toByteArray(),
                        CHANNEL.channelContext().toByteArray()))
                .array());
    }

    @ParameterizedTest
    @MethodSource("invalidLocalResponses")
    void rejectsFailedProofExecutionOrMalformedVerifierOutputAndClosesState(final Response response) {
        when(localHandler.findResponse(any(), any())).thenReturn(response);

        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

        verify(releaseState).run();
        verifyNoInteractions(channelLifecycle);
    }

    @Test
    void rejectsBadRunningHashBeforeSubmission() {
        final var content = bundle(List.of(dataPayload()));
        givenLocalReturn(content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().sentRunningHash(ZERO_HASH))
                .build());

        assertRejected(PAYLOAD, CLPR_RUNNING_HASH_MISMATCH);

        verify(releaseState).run();
    }

    @Test
    void rejectsNoProgressWhileRetainingPeersProvenManifestObservation() {
        givenLocalReturn(bundle(List.of()));

        assertRejected(PAYLOAD, CLPR_NO_PROGRESS);

        verify(channelLifecycle).recordPeerObservedManifestVersion(CHANNEL_ID, 9L);
        verify(releaseState).run();
    }

    @Test
    void rejectsUnsupportedControlMessageBeforeSubmission() {
        givenLocalReturn(bundle(List.of(ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.DEFAULT)
                .build())));

        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

        verify(releaseState).run();
    }

    @Test
    void rejectsUnpairedTrustAnchorBeforeRecordingPeerMetadata() {
        givenLocalReturn(bundle(List.of(dataPayload()))
                .copyBuilder()
                .newTrustAnchor(Bytes.fromHex("01"))
                .build());

        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

        verifyNoInteractions(channelLifecycle);
        verify(releaseState).run();
    }

    @Test
    void rejectsAPayloadOverTheCallDataLimitBeforeEncodingIt() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(Math.toIntExact(PROOF.length()) - 1);

        assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

        verify(releaseState).run();
        verifyNoInteractions(verifierFactory, handlersSupplier);
    }

    @Test
    void aPayloadFitsTheCallDataLimitUpToItsLastByteWithoutReadingState() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        final int length = Math.toIntExact(PROOF.length());
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(length, length - 1);

        assertThat(subject.payloadFitsCallData(PAYLOAD, configuration)).isTrue();
        assertThat(subject.payloadFitsCallData(PAYLOAD, configuration)).isFalse();

        verifyNoInteractions(stateAccessor, verifierFactory, handlersSupplier);
    }

    @Test
    void reportsTheRawPayloadsSizeWhenItIsOverTheCallDataLimit() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        final int limit = Math.toIntExact(PROOF.length()) - 1;
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(limit);
        final var logCaptor = new LogCaptor(LogManager.getLogger(ClprBundlePrevalidator.class));
        try {
            assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);
            assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

            // Each rejection at DEBUG, but one summary a minute.
            assertThat(logCaptor.debugLogs())
                    .filteredOn(line -> line.contains("too large"))
                    .hasSize(2);
            assertThat(logCaptor.infoLogs())
                    .singleElement()
                    .asString()
                    .contains(
                            "raw payload of " + PROOF.length() + " bytes",
                            "call data limit of " + limit,
                            CHANNEL_ID.toString());
        } finally {
            logCaptor.stopCapture();
        }
    }

    @Test
    void reportsTheEncodedCallDatasSizeWhenOnlyItIsOverTheLimit() {
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        final var callDataLength = encodedVerifierCall().length();
        when(jumbo.ethereumMaxCallDataSize()).thenReturn(Math.toIntExact(callDataLength) - 1);
        final var logCaptor = new LogCaptor(LogManager.getLogger(ClprBundlePrevalidator.class));
        try {
            assertRejected(PAYLOAD, CLPR_BUNDLE_VERIFICATION_FAILED);

            assertThat(logCaptor.infoLogs())
                    .singleElement()
                    .asString()
                    .contains(
                            "encoded call data of " + callDataLength + " bytes",
                            "call data limit of " + (callDataLength - 1));
        } finally {
            logCaptor.stopCapture();
        }
        verifyNoInteractions(localHandler);
    }

    @Test
    void refusesWithBusyAndRunsNoVerifierWhenThePermitsBudgetIsSpent() {
        final var permit = permit("clpr.inboundVerificationsPerSecond", "0");

        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, permit))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(BUSY));

        verify(releaseState).run();
        verifyNoInteractions(localHandler, channelLifecycle);
    }

    @Test
    void chargesEachVerifierCallToThePermit() throws PreCheckException {
        final var permit = permit("clpr.inboundVerificationsPerSecond", "1");
        givenLocalReturn(bundle(List.of(dataPayload())));

        subject.validate(PAYLOAD, configuration, permit);
        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, permit))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(BUSY));

        verify(localHandler, times(1)).findResponse(any(), any());
    }

    @Test
    void chargesNothingForABundleThatFailsBeforeItsVerifierCall() {
        final var permit = permit("clpr.inboundVerificationsPerSecond", "1");
        final var jumbo = mock(JumboTransactionsConfig.class);
        when(configuration.getConfigData(JumboTransactionsConfig.class)).thenReturn(jumbo);
        when(jumbo.ethereumMaxCallDataSize())
                .thenReturn(Math.toIntExact(encodedVerifierCall().length()) - 1);

        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, permit))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));

        // The budget's one unit is still there.
        assertThat(permit.tryStartVerification(CHANNEL_ID)).isTrue();
    }

    @Test
    void aBundleThatFailsVerificationMakesItsSourceAddressWait() {
        final var permit = permitFrom(
                "192.0.2.1",
                "clpr.inboundVerificationsPerSecond",
                "100",
                "clpr.inboundVerificationFailureBackoff",
                "60s",
                "clpr.inboundVerificationFailureMaxBackoff",
                "60s");
        when(localHandler.findResponse(any(), any())).thenReturn(localResponse(CONTRACT_REVERT_EXECUTED, Bytes.EMPTY));

        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, permit))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        // The budgets have room, but the address waits after its failure, so its next bundle is not verified.
        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, permit))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(BUSY));

        verify(localHandler, times(1)).findResponse(any(), any());
    }

    @Test
    void aListedPeersBundleIsVerifiedFromItsShareWhileTheSharedBudgetIsSpent() throws PreCheckException {
        when(channels.get(new ProtoBytes(CHANNEL_ID)))
                .thenReturn(CHANNEL.copyBuilder()
                        .endpointManifest(ClprEndpointManifest.newBuilder()
                                .version(1)
                                .endpoints(ClprEndpoint.newBuilder()
                                        .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                                .ipAddress("192.0.2.1")
                                                .port(50211))
                                        .build()))
                        .build());
        givenLocalReturn(bundle(List.of(dataPayload())));
        final var peer = permitFrom("192.0.2.1", "clpr.inboundVerificationsPerSecond", "0");
        final var stranger = permitFrom("192.0.2.2", "clpr.inboundVerificationsPerSecond", "0");

        assertThatThrownBy(() -> subject.validate(PAYLOAD, configuration, stranger))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(BUSY));
        subject.validate(PAYLOAD, configuration, peer);

        verify(localHandler, times(1)).findResponse(any(), any());
    }

    @Test
    void readsTheCurrentChannelFromTheWorkingStateAndReleasesIt() {
        assertThat(subject.currentChannel(CHANNEL_ID)).isEqualTo(CHANNEL);

        verify(stateAccessor).get();
        verify(releaseState).run();
        verifyNoInteractions(verifierFactory, handlersSupplier, configuration);
    }

    @Test
    void readsNoCurrentChannelForAnUnknownIdAndReleasesTheState() {
        when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(null);

        assertThat(subject.currentChannel(CHANNEL_ID)).isNull();

        verify(releaseState).run();
    }

    @Test
    void reportsTheChannelAndTheAlignedBundle() throws PreCheckException {
        givenLocalReturn(bundle(List.of(dataPayload())));

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.channel()).isEqualTo(CHANNEL);
        assertThat(result.aligned()).isNotNull();
        assertThat(result.aligned().newMessages()).hasSize(1);
        assertThat(result.advancesChannel()).isTrue();
    }

    @Test
    void anAcknowledgementWithoutNewMessagesWaitsForTheReplyToTheNextDataMessage() throws PreCheckException {
        givenLocalReturn(acknowledgingThrough(2));
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(dataPayload()).build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.ackWaitsForReply()).isTrue();
        assertThat(result.advancesChannel()).isFalse();
    }

    @Test
    void anAcknowledgementWithoutNewMessagesPassesAReplyMessage() throws PreCheckException {
        givenLocalReturn(acknowledgingThrough(2));
        final var oneWay = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.DEFAULT)
                .build();
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(oneWay).build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.ackWaitsForReply()).isFalse();
        assertThat(result.advancesChannel()).isTrue();
    }

    @Test
    void aMessageMissingFromTheQueueLeavesTheAcknowledgementToConsensus() throws PreCheckException {
        givenLocalReturn(acknowledgingThrough(2));

        final var result = subject.validate(PAYLOAD, configuration);

        verify(queue).get(new ClprMessageKey(CHANNEL_ID, 1));
        assertThat(result.ackWaitsForReply()).isFalse();
        assertThat(result.advancesChannel()).isTrue();
    }

    @Test
    void anAcknowledgementWhoseNewMessagesCarryNoReplyWaitsForTheReplyToTheNextDataMessage() throws PreCheckException {
        givenLocalReturn(acknowledgingThrough(2, List.of(dataPayload())));
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(dataPayload()).build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.ackWaitsForReply()).isTrue();
        assertThat(result.acknowledgedThrough()).isZero();
        assertThat(result.advancesChannel()).isTrue();
    }

    @Test
    void aReplyAmongTheNewMessagesLetsTheAcknowledgementPassTheNextDataMessage() throws PreCheckException {
        final var reply = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder().messageId(1L))
                .build();
        givenLocalReturn(acknowledgingThrough(2, List.of(reply)));
        // The DATA message the reply answers; with the reply in the bundle, it need not be read.
        lenient()
                .when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(dataPayload()).build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.ackWaitsForReply()).isFalse();
        assertThat(result.acknowledgedThrough()).isEqualTo(2);
    }

    @Test
    void reportsABundleAheadOfTheChannelWithoutCheckingCapacity() throws PreCheckException {
        givenLocalReturn(bundle(List.of(dataPayload())));
        doReturn(null).when(validator).prevalidate(any(), any(), any());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.aligned()).isNull();
        assertThat(result.advancesChannel()).isFalse();
        verify(validator, never()).prevalidateCapacity(any(), any(), any(), any(), any());
    }

    @Test
    void reportsAConfigurationNewerThanTheOneLastSentOnTheChannel() throws PreCheckException {
        givenConfigurations(EARLIER_CONFIG, LATER_CONFIG, 10);
        givenLocalReturn(bundle(List.of(dataPayload())));

        assertThat(subject.validate(PAYLOAD, configuration).pendingConfigTimestamp())
                .isEqualTo(LATER_CONFIG);
    }

    @Test
    void reportsTheConfigurationToAChannelNeverSentOne() throws PreCheckException {
        givenConfigurations(null, LATER_CONFIG, 10);
        givenLocalReturn(bundle(List.of(dataPayload())));

        assertThat(subject.validate(PAYLOAD, configuration).pendingConfigTimestamp())
                .isEqualTo(LATER_CONFIG);
    }

    @Test
    void reportsNoConfigurationTheChannelWasAlreadySent() throws PreCheckException {
        givenConfigurations(LATER_CONFIG, LATER_CONFIG, 10);
        givenLocalReturn(bundle(List.of(dataPayload())));

        assertThat(subject.validate(PAYLOAD, configuration).pendingConfigTimestamp())
                .isNull();
    }

    @ParameterizedTest
    @CsvSource({"2,false", "3,true"})
    void reportsAConfigurationOnlyWhileTheOutboundQueueHasRoomForIt(final int maxQueueDepth, final boolean reported)
            throws PreCheckException {
        // Messages 1 and 2 are queued, and the bundle acknowledges neither
        givenConfigurations(EARLIER_CONFIG, LATER_CONFIG, maxQueueDepth);
        givenLocalReturn(bundle(List.of(dataPayload())));

        assertThat(subject.validate(PAYLOAD, configuration).pendingConfigTimestamp())
                .isEqualTo(reported ? LATER_CONFIG : null);
    }

    @Test
    void theBundlesAcknowledgementMakesRoomForTheConfiguration() throws PreCheckException {
        // Messages 1 and 2 fill a queue of depth one until the bundle acknowledges them
        givenConfigurations(EARLIER_CONFIG, LATER_CONFIG, 1);
        givenLocalReturn(acknowledgingThrough(2));
        final var oneWay = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.DEFAULT)
                .build();
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(oneWay).build());

        assertThat(subject.validate(PAYLOAD, configuration).pendingConfigTimestamp())
                .isEqualTo(LATER_CONFIG);
    }

    @Test
    void anAcknowledgementThatWaitsForAReplyMakesNoRoomForTheConfiguration() throws PreCheckException {
        givenConfigurations(EARLIER_CONFIG, LATER_CONFIG, 1);
        givenLocalReturn(acknowledgingThrough(2));
        when(queue.get(new ClprMessageKey(CHANNEL_ID, 1)))
                .thenReturn(ClprMessageValue.newBuilder().payload(dataPayload()).build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.ackWaitsForReply()).isTrue();
        assertThat(result.pendingConfigTimestamp()).isNull();
    }

    @Test
    void reportsNoConfigurationForABundleWithoutQueueMetadata() throws PreCheckException {
        // Consensus stops after such a bundle's trust anchor or manifest, before sending a configuration
        givenConfigurations(EARLIER_CONFIG, LATER_CONFIG, 10);
        givenLocalReturn(ClprBundleContent.newBuilder()
                .newTrustAnchor(Bytes.fromHex("0102"))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build());

        final var result = subject.validate(PAYLOAD, configuration);

        assertThat(result.advancesChannel()).isTrue();
        assertThat(result.pendingConfigTimestamp()).isNull();
    }

    /**
     * Has this ledger's configuration of {@code current}, with outbound queues of {@code maxQueueDepth}, and the channel
     * last sent the one of {@code lastSent}, if any.
     */
    private void givenConfigurations(final Timestamp lastSent, final Timestamp current, final int maxQueueDepth) {
        final var channel = CHANNEL.copyBuilder();
        if (lastSent != null) {
            channel.lastConfigTimestamp(lastSent);
        }
        when(channels.get(new ProtoBytes(CHANNEL_ID))).thenReturn(channel.build());
        when(ledgerConfig.get())
                .thenReturn(LEDGER_CONFIG
                        .copyBuilder()
                        .timestamp(current)
                        .throttles(
                                LEDGER_CONFIG.throttlesOrThrow().copyBuilder().maxQueueDepth(maxQueueDepth))
                        .build());
    }

    /** A permit for a stream from {@code sourceAddress}, with the given configuration. */
    private static ClprInboundSyncLimits.Permit permitFrom(final String sourceAddress, final String... keysAndValues) {
        var builder = HederaTestConfigBuilder.create();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            builder = builder.withValue(keysAndValues[i], keysAndValues[i + 1]);
        }
        final var config = new VersionedConfigImpl(builder.getOrCreateConfig(), 1);
        if (new ClprInboundSyncLimits(() -> config, new NoOpMetrics()).tryAdmit(sourceAddress)
                instanceof ClprInboundSyncLimits.Admitted admitted) {
            return admitted.permit();
        }
        throw new AssertionError("the test stream was not admitted");
    }

    private static ClprInboundSyncLimits.Permit permit(final String key, final String value) {
        final var config = new VersionedConfigImpl(
                HederaTestConfigBuilder.create().withValue(key, value).getOrCreateConfig(), 1);
        if (new ClprInboundSyncLimits(() -> config, new NoOpMetrics()).tryAdmit("192.0.2.1")
                instanceof ClprInboundSyncLimits.Admitted admitted) {
            return admitted.permit();
        }
        throw new AssertionError("the test stream was not admitted");
    }

    private void assertRejected(final ClprSyncPayload payload, final ResponseCodeEnum code) {
        assertThatThrownBy(() -> subject.validate(payload, configuration))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(code));
    }

    private void givenLocalReturn(final ClprBundleContent content) {
        final var messages = content.messages().stream()
                .map(message -> ClprMessagePayload.PROTOBUF.toBytes(message).toByteArray())
                .toArray(byte[][]::new);
        final var rawResult = Bytes.wrap(ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .encode(Tuple.of(
                        content.metadata() == null
                                ? ClprVerifierAbi.absentMetadataTuple()
                                : ClprVerifierAbi.metadataTuple(content.metadataOrThrow()),
                        messages,
                        content.newTrustAnchor().toByteArray(),
                        content.newTrustAnchorId().toByteArray(),
                        ClprVerifierAbi.manifestStructTuple(
                                content.newEndpointManifestOrElse(ClprEndpointManifest.DEFAULT))))
                .array());
        when(localHandler.findResponse(any(), any())).thenReturn(localResponse(SUCCESS, rawResult));
    }

    private static Stream<Response> invalidLocalResponses() {
        return Stream.of(
                localResponse(CONTRACT_REVERT_EXECUTED, Bytes.EMPTY),
                localResponse(SUCCESS, null),
                localResponse(SUCCESS, Bytes.EMPTY),
                localResponse(SUCCESS, Bytes.fromHex("ffff")));
    }

    private static Response localResponse(final ResponseCodeEnum status, final Bytes result) {
        final var response = ContractCallLocalResponse.newBuilder()
                .header(ResponseHeader.newBuilder().nodeTransactionPrecheckCode(status));
        if (result != null) {
            response.functionResult(ContractFunctionResult.newBuilder().contractCallResult(result));
        }
        return Response.newBuilder().contractCallLocal(response).build();
    }

    private static ClprBundleContent bundle(final List<ClprMessagePayload> messages) {
        var hash = ZERO_HASH;
        for (final var message : messages) {
            hash = ClprHashUtils.computeRunningHash(hash, message);
        }
        return ClprBundleContent.newBuilder()
                .messages(messages)
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(messages.size() + 1)
                        .receivedMessageId(0)
                        .receivedRunningHash(ZERO_HASH)
                        .sentRunningHash(hash)
                        .status(ClprChannelStatus.ACTIVE)
                        .endpointManifestVersion(9))
                .build();
    }

    /** A bundle without messages that acknowledges this ledger's messages through {@code messageId}. */
    private static ClprBundleContent acknowledgingThrough(final long messageId) {
        return acknowledgingThrough(messageId, List.of());
    }

    /** A bundle of {@code messages} that acknowledges this ledger's messages through {@code messageId}. */
    private static ClprBundleContent acknowledgingThrough(
            final long messageId, final List<ClprMessagePayload> messages) {
        final var content = bundle(messages);
        return content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(messageId))
                .build();
    }

    private static ClprMessagePayload dataPayload() {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder().messageData(Bytes.fromHex("01")))
                .build();
    }
}
