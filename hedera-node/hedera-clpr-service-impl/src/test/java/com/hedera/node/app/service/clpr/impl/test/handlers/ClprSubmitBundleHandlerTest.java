// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.AUTHORIZATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_DECODE_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INTERNAL_STATE_CORRUPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_PAYLOAD_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_RUNNING_HASH_MISMATCH;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_TX_FEE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CONNECTORS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.MESSAGE_QUEUE_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.test.handlers.ChannelIndexStubs.stubChannelIndex;
import static com.hedera.node.app.spi.authorization.SystemPrivilege.AUTHORIZED;
import static com.hedera.node.app.spi.authorization.SystemPrivilege.UNAUTHORIZED;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CONTRACT_GAS_USAGE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.lenient;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.esaulpaugh.headlong.abi.Function;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.clpr.ClprSubmitBundleTransactionBody;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprConfigUpdate;
import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.hapi.node.state.clpr.ClprControlMessage;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessageKey;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageReplyStatus;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.clpr.ClprChannelLifecycle;
import com.hedera.node.app.service.clpr.ReadableLedgerConfigurationStore;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.service.clpr.impl.ClprHashUtils;
import com.hedera.node.app.service.clpr.impl.WritableChannelStore;
import com.hedera.node.app.service.clpr.impl.WritableConnectorStore;
import com.hedera.node.app.service.clpr.impl.WritableMessageQueueStore;
import com.hedera.node.app.service.clpr.impl.handlers.ClprSubmitBundleHandler;
import com.hedera.node.app.service.clpr.impl.test.verifier.PassThroughClprVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierFactory;
import com.hedera.node.app.service.clpr.impl.verifier.VerifiedConfig;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.service.entityid.WritableEntityCounters;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.service.token.api.TokenServiceApi;
import com.hedera.node.app.service.token.records.HookDispatchStreamBuilder;
import com.hedera.node.app.spi.fees.FeeCharging;
import com.hedera.node.app.spi.fees.Fees;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.StoreFactory;
import com.hedera.node.app.spi.workflows.ContractGasUsage;
import com.hedera.node.app.spi.workflows.DispatchOptions;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import org.apache.commons.lang3.RandomUtils;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprSubmitBundleHandlerTest {

    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);
    private static final long ENDPOINT_NODE_ID = 12345L;
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);
    private static final Bytes INTERMEDIATE_HASH =
            Bytes.wrap(RandomUtils.insecure().randomBytes(32));
    private static final Bytes CONNECTOR_ADDRESS = Bytes.wrap(new byte[] {10, 20, 30});
    private static final Bytes TARGET_APP = Bytes.wrap(new byte[] {40, 50});
    private static final Bytes SENDER = Bytes.wrap(new byte[] {60, 70});
    private static final Bytes MESSAGE_DATA = Bytes.wrap(new byte[] {1, 2, 3});
    private static final AccountID PAYER_ID =
            AccountID.newBuilder().shardNum(0).realmNum(0).accountNum(1001).build();
    private static final ContractID VERIFIER_CONTRACT =
            ContractID.newBuilder().shardNum(0).realmNum(0).contractNum(9999).build();
    private static final com.hedera.hapi.node.base.ContractID CONNECTOR_CONTRACT_ID =
            com.hedera.hapi.node.base.ContractID.newBuilder().contractNum(8888).build();
    private static final AccountID CONNECTOR_CONTRACT_ACCOUNT =
            AccountID.newBuilder().accountNum(8888).build();
    // Per-message gas ceiling used by the default test config; the application callbacks
    // (onClprMessage / onClprResponse) are dispatched with this budget (spec §1.1 max_gas_per_message).
    private static final long TEST_MAX_GAS_PER_MESSAGE = 1_000_000L;
    // The records a standalone contract call can create with the defaults: itself and 50 following
    private static final int MESSAGE_CHILD_RECORDS = 1 + 50;
    // The default consensus.handle.maxClprSubmitBundleFollowingRecords
    private static final int BUNDLE_CHILD_RECORDS = 890;
    // Connector execution charge, mirrored into the test config in setupHandleContext():
    //   worstCaseCharge = messageExecutionCost + messageExecutionCost * endpointMarginPercent / 100
    // (see ClprSubmitBundleHandler worstCaseCharge). Kept as named constants so the charge
    // assertions below trace back to the config values that produce them.
    private static final long MESSAGE_EXECUTION_COST = 1_000_000L;
    private static final long ENDPOINT_MARGIN_PERCENT = 10L;
    private static final long WORST_CASE_CHARGE =
            MESSAGE_EXECUTION_COST + MESSAGE_EXECUTION_COST * ENDPOINT_MARGIN_PERCENT / 100;
    private static final Timestamp CONFIG_TIMESTAMP =
            Timestamp.newBuilder().seconds(1000).nanos(0).build();
    private static final Timestamp ZERO_TIMESTAMP =
            Timestamp.newBuilder().seconds(0).nanos(0).build();

    @Mock
    private ClprVerifierFactory verifierFactory;

    @Mock
    private PureChecksContext pureChecksContext;

    @Mock
    private HandleContext handleContext;

    @Mock
    private HandleContext.SavepointStack applicationStack;

    @Mock
    private StoreFactory storeFactory;

    @Mock
    private WritableStates writableStates;

    @Mock
    private ReadableLedgerConfigurationStore configStore;

    @Mock
    private HookDispatchStreamBuilder dispatchResult;

    @Mock
    private EntityIdFactory entityIdFactory;

    @Mock
    private TokenServiceApi tokenServiceApi;

    @Mock
    private ReadableNodeStore nodeStore;

    @Mock
    private ReadableAccountStore accountStore;

    @Mock
    private ClprChannelLifecycle channelLifecycle;

    @Mock
    private NodeInfo creatorInfo;

    @Mock
    private FeeCharging.Context feeChargingContext;

    private static final AccountID STAKING_ACCOUNT =
            AccountID.newBuilder().accountNum(803).build();
    // AccountsConfig.systemAdmin default = 50; used by the handler as the synthetic dispatch payer.
    private static final AccountID SYSTEM_ADMIN_ACCOUNT =
            AccountID.newBuilder().accountNum(50).build();
    private static final AccountID ENDPOINT_ACCOUNT =
            AccountID.newBuilder().accountNum(ENDPOINT_NODE_ID).build();

    private ClprSubmitBundleHandler subject;
    private WritableChannelStore channelStore;
    private WritableConnectorStore connectorStore;
    private WritableMessageQueueStore messageQueueStore;
    private MapWritableKVState<Bytes, ClprChannel> writableChannels;
    private MapWritableKVState<ClprMessageKey, ClprMessageValue> writableMessages;
    private MapWritableKVState<ClprConnectorKey, ClprConnector> writableConnectors;

    @BeforeEach
    void setUp() {
        subject = new ClprSubmitBundleHandler(
                verifierFactory, entityIdFactory, channelLifecycle, new ClprBundleValidator());
        lenient().when(verifierFactory.getVerifier(any())).thenReturn(new PassThroughClprVerifier());

        writableChannels = MapWritableKVState.<Bytes, ClprChannel>builder(CHANNELS_STATE_ID, "ClprService:CHANNELS")
                .build();
        lenient()
                .when(writableStates.<Bytes, ClprChannel>get(CHANNELS_STATE_ID))
                .thenReturn(writableChannels);
        stubChannelIndex(writableStates);
        channelStore = new WritableChannelStore(writableStates, mock(WritableEntityCounters.class));

        writableMessages = MapWritableKVState.<ClprMessageKey, ClprMessageValue>builder(
                        MESSAGE_QUEUE_STATE_ID, "ClprService:MESSAGE_QUEUE")
                .build();
        lenient()
                .when(writableStates.<ClprMessageKey, ClprMessageValue>get(MESSAGE_QUEUE_STATE_ID))
                .thenReturn(writableMessages);
        messageQueueStore = new WritableMessageQueueStore(writableStates);

        writableConnectors = MapWritableKVState.<ClprConnectorKey, ClprConnector>builder(
                        CONNECTORS_STATE_ID, "ClprService:CONNECTORS")
                .build();
        lenient()
                .when(writableStates.<ClprConnectorKey, ClprConnector>get(CONNECTORS_STATE_ID))
                .thenReturn(writableConnectors);
        connectorStore = new WritableConnectorStore(writableStates, mock(WritableEntityCounters.class));
    }

    // ========== pureChecks tests ==========

    @Test
    @DisplayName("pureChecks rejects short channel_id")
    void pureChecksRejectsShortChannelId() {
        given(pureChecksContext.body())
                .willReturn(submitBundleTxn(Bytes.wrap(new byte[16]), Bytes.wrap(new byte[1]), ENDPOINT_NODE_ID));
        assertThatThrownBy(() -> subject.pureChecks(pureChecksContext))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(INVALID_TRANSACTION_BODY));
    }

    @Test
    @DisplayName("pureChecks accepts empty bundle_payload (pure-ack bundles are legitimate)")
    void pureChecksAcceptsEmptyPayload() throws PreCheckException {
        given(pureChecksContext.body()).willReturn(submitBundleTxn(CHANNEL_ID, Bytes.EMPTY, ENDPOINT_NODE_ID));
        subject.pureChecks(pureChecksContext); // must not throw
    }

    @Test
    @DisplayName("pureChecks accepts valid input")
    void pureChecksAcceptsValid() throws PreCheckException {
        given(pureChecksContext.body())
                .willReturn(submitBundleTxn(CHANNEL_ID, Bytes.wrap(new byte[1]), ENDPOINT_NODE_ID));
        subject.pureChecks(pureChecksContext);
    }

    // ========== handle tests ==========

    @Test
    @DisplayName("rejects when CLPR not enabled")
    void rejectsWhenNotEnabled() {
        setupHandleContext(validSingleDataBundle(), false);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NOT_ENABLED));
    }

    @Test
    @DisplayName("rejects when channel not found")
    void rejectsWhenChannelNotFound() {
        setupHandleContext(validSingleDataBundle(), true);
        // Don't put any channel in the store
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_CHANNEL_NOT_FOUND));
    }

    @Test
    @DisplayName("rejects when channel is CLOSED")
    void rejectsWhenChannelClosed() {
        putChannel(ClprChannelStatus.CLOSED, 0, 0, ZERO_HASH);
        setupHandleContext(validSingleDataBundle(), true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("accepts when channel is DRAINED (inbound must flow so peer can drain)")
    void acceptsWhenChannelDrained() {
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        putChannel(ClprChannelStatus.DRAINED, 0, 0, ZERO_HASH);
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        assertThat(updated.receivedMessageId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("PAUSED channel with valid data-only bundle auto-resumes to ACTIVE")
    void pausedWithValidBundleAutoResumes() {
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        putChannel(ClprChannelStatus.PAUSED, 0, 0, ZERO_HASH);
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        // Ordering valid — PAUSED auto-resumes, data message is processed
        assertThat(updated.receivedMessageId()).isEqualTo(1L);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    @Test
    @DisplayName("rejects malformed bundle payload")
    void rejectsMalformedPayload() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(submitBundleTxn(CHANNEL_ID, Bytes.wrap(new byte[] {0x7F, 0x7F}), ENDPOINT_NODE_ID), true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    @DisplayName("rejects a bundle entirely behind the received frontier as no progress")
    void rejectsBundleBehindReceivedFrontierAsNoProgress() {
        // Channel has receivedMessageId=5, so expects first ID=6
        // But bundle metadata says next_message_id=2 (implying messages 1..1)
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, 5, ZERO_HASH);
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(2)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(List.of(dataPayload()))
                .build();
        setupHandleContext(bundleTxn(bundle), true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS))
                .satisfies(e -> ((HandleException) e).maybeReplay(feeChargingContext, handleContext));
        // An honest bundle overtaken by a longer one looks the same, so its sender is not penalized
        verify(feeChargingContext, never()).charge(any(), any(), any());
    }

    @Test
    @DisplayName("rejects running hash mismatch")
    void rejectsRunningHashMismatch() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var payload = dataPayload();
        final var badHash = Bytes.wrap(new byte[] {
            99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99
        });
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(2)
                .sentRunningHash(badHash)
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(List.of(payload))
                .build();
        setupHandleContext(bundleTxn(bundle), true);
        final var exception = assertThrows(HandleException.class, () -> subject.handle(handleContext));
        assertThat(exception).has(responseCode(CLPR_RUNNING_HASH_MISMATCH));

        exception.maybeReplay(feeChargingContext, handleContext);
        verify(feeChargingContext).charge(PAYER_ID, new Fees(0, 5_000_000L, 0), null);
        verify(feeChargingContext, never()).charge(eq(ENDPOINT_ACCOUNT), any(Fees.class), any());
    }

    @Test
    @DisplayName("rejects running hash mismatch on intermediate message — tampered middle payload detected")
    void rejectsRunningHashMismatchOnIntermediateMessage() {
        // This is distinct from the single-message case above: here sentRunningHash is internally
        // consistent with the original payload, but the bundle delivers a different middle message.
        // A naive "calculate over the last hash" implementation that started from whatever hash the
        // sender declared would be fooled — this test ensures the receiver anchors from the
        // stored receivedRunningHash and re-derives every slot in sequence.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, INTERMEDIATE_HASH);

        final var original = dataPayload();
        var correctHash = INTERMEDIATE_HASH;
        for (int i = 0; i < 3; i++) {
            correctHash = ClprHashUtils.computeRunningHash(correctHash, original);
        }

        final var tampered = ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(CONNECTOR_ADDRESS)
                        .targetApplication(TARGET_APP)
                        .sender(SENDER)
                        .messageData(Bytes.wrap(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF}))
                        .build())
                .build();

        // Declare sentRunningHash over [original, original, original], but deliver [original, tampered, original].
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(4L)
                .sentRunningHash(correctHash)
                .receivedMessageId(0L)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(List.of(original, tampered, original))
                .build();
        setupHandleContext(bundleTxn(bundle), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_RUNNING_HASH_MISMATCH));

        // Channel state must not advance on rejection
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(0L);
    }

    @Test
    @DisplayName("successful single data message — channel updated, response enqueued")
    void successfulSingleDataMessage() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        assertThat(updated.receivedMessageId()).isEqualTo(1L);
        final var nextRunningHash = ClprHashUtils.computeRunningHash(ZERO_HASH, dataPayload());
        assertThat(updated.receivedRunningHash()).isEqualTo(nextRunningHash);
        // Response enqueued → nextMessageId incremented
        assertThat(updated.nextMessageId()).isEqualTo(1L);
        // Response at message ID 0
        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().hasMessageReply()).isTrue();
        assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(response.payload().messageReplyOrThrow().messageId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("multiple sequential bundles — running hash accumulates correctly across bundle boundaries")
    void successfulSequentialBundlesHashChain() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();

        final var msg = dataPayload();
        var runningHash = ZERO_HASH;

        for (int i = 0; i < 10; i++) {
            setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, i, 0, runningHash, List.of(msg)), true);
            subject.handle(handleContext);

            runningHash = ClprHashUtils.computeRunningHash(runningHash, msg);
            final var conn = channelStore.getChannel(CHANNEL_ID);
            assertNotNull(conn);
            assertThat(conn.receivedRunningHash()).isEqualTo(runningHash);
            assertThat(conn.receivedMessageId()).isEqualTo(i + 1);
        }
    }

    @Test
    @DisplayName("data message with connector not found — CONNECTOR_NOT_FOUND response")
    void connectorNotFoundResponse() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        // Don't register any connector
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);
    }

    @Test
    @DisplayName("given a bundle starting at our received + 1 above the sender's ack, then every message is processed")
    void givenBundleStartingAtReceivedPlusOne_thenEveryMessageIsProcessed() {
        // We hold messages 1..3; the sender's ack still reads 0, but it shaped the bundle from our
        // received_message_id + 1 (streaming sync), so the bundle carries 4 and 5 and its bundle-scoped
        // next_message_id is 6. Positionally, bundle_first_id = 6 - 2 = 4: nothing to trim.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, 3, INTERMEDIATE_HASH);
        putConnector();
        final var messages = List.of(dataPayload(), dataPayload());
        setupHandleContext(bundleTxn(bundleEndingAt(6, INTERMEDIATE_HASH, messages)), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.receivedMessageId()).isEqualTo(5L);
        assertThat(updated.receivedRunningHash()).isEqualTo(runningHashOver(INTERMEDIATE_HASH, messages));
        verify(handleContext, times(2)).dispatch(any());
    }

    @Test
    @DisplayName("given a bundle whose leading messages we already hold, then only the new tail is processed")
    void givenBundleWithReplayedPrefix_thenOnlyTheNewTailIsProcessed() {
        // We hold messages 1..3; the bundle carries 2..5 (next_message_id 6), so 2 and 3 are replays.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, 3, INTERMEDIATE_HASH);
        putConnector();
        final var newTail = List.of(dataPayload(), dataPayload());
        final var messages = List.of(dataPayload(), dataPayload(), dataPayload(), dataPayload());
        final var bundle = bundleEndingAt(6, INTERMEDIATE_HASH, newTail)
                .copyBuilder()
                .messages(messages)
                .build();
        setupHandleContext(bundleTxn(bundle), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.receivedMessageId()).isEqualTo(5L);
        assertThat(updated.receivedRunningHash()).isEqualTo(runningHashOver(INTERMEDIATE_HASH, newTail));
        verify(handleContext, times(2)).dispatch(any());
    }

    @Test
    @DisplayName("replayed ConfigUpdate is not revalidated against its already installed timestamp")
    void replayedConfigUpdateDoesNotRejectNewDataMessage() {
        final var peerTimestamp = Timestamp.newBuilder().seconds(5000).nanos(42).build();
        final var configPayload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(peerTimestamp))
                .build();
        final var receivedHash = ClprHashUtils.computeRunningHash(ZERO_HASH, configPayload);
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, 1, receivedHash);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerConfigTimestamp(peerTimestamp)
                .build());
        final var bundle = bundleEndingAt(3, receivedHash, List.of(dataPayload()))
                .copyBuilder()
                .messages(List.of(configPayload, dataPayload()))
                .build();
        setupHandleContext(bundleTxn(bundle), true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.receivedMessageId()).isEqualTo(2L);
        assertThat(updated.receivedRunningHash())
                .isEqualTo(ClprHashUtils.computeRunningHash(receivedHash, dataPayload()));
        assertThat(updated.peerConfigTimestamp()).isEqualTo(peerTimestamp);
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("given a bundle starting past our received + 1, then it is rejected as a gap")
    void givenBundleStartingPastReceivedPlusOne_thenRejected() {
        // We hold messages 1..3; the bundle carries 5 and 6 (next_message_id 7), skipping 4.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, 3, INTERMEDIATE_HASH);
        final var messages = List.of(dataPayload(), dataPayload());
        setupHandleContext(bundleTxn(bundleEndingAt(7, INTERMEDIATE_HASH, messages)), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(3L);
    }

    @Test
    @DisplayName(
            "given a pure-ACK bundle ending at our received id, when the sender's ack lags it, then it is accepted")
    void givenPureAckBundleEndingAtOurReceivedId_whenSendersAckLags_thenAccepted() {
        // We hold messages 1..5 and our outbound slot 1 is a reply. The sender has seen none of our acks, but its
        // pure-ACK bundle ends at its queue tip (next_message_id 6), so there is no replayed prefix to trim.
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, 5, INTERMEDIATE_HASH);
        putOutboundSlot(1, replyPayload(9));
        final var metadata = bundleEndingAt(6, INTERMEDIATE_HASH, List.of())
                .metadataOrThrow()
                .copyBuilder()
                .receivedMessageId(1)
                .build();
        setupHandleContext(
                bundleTxn(ClprBundleContent.newBuilder().metadata(metadata).build()), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.ackedMessageId()).isEqualTo(1L);
        assertThat(updated.receivedMessageId()).isEqualTo(5L);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
    }

    @Test
    @DisplayName("duplicate bundle — second submission is rejected as no progress without penalty")
    void duplicateBundleIsRejectedAsNoProgressWithoutPenalty() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();

        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));

        // First submission — processes the message, enqueues a reply
        setupHandleContext(bundle, true);
        subject.handle(handleContext);

        final var connAfterFirst = channelStore.getChannel(CHANNEL_ID);
        final var receivedIdAfterFirst = connAfterFirst.receivedMessageId();
        final var runningHashAfterFirst = connAfterFirst.receivedRunningHash();
        final var nextMsgIdAfterFirst = connAfterFirst.nextMessageId();

        // Second submission of the exact same bundle, e.g. by another node — it makes no progress
        setupHandleContext(bundle, true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS))
                .satisfies(e -> ((HandleException) e).maybeReplay(feeChargingContext, handleContext));
        // Losing the race to submit a bundle is not misbehavior
        verify(feeChargingContext, never()).charge(any(), any(), any());

        final var connAfterSecond = channelStore.getChannel(CHANNEL_ID);
        assertThat(connAfterSecond.receivedMessageId()).isEqualTo(receivedIdAfterFirst);
        assertThat(connAfterSecond.receivedRunningHash()).isEqualTo(runningHashAfterFirst);
        assertThat(connAfterSecond.nextMessageId()).isEqualTo(nextMsgIdAfterFirst);
        // dispatch called exactly once across both submissions — the replay added no second call
        verify(handleContext, times(1)).dispatch(any());
    }

    @Test
    @DisplayName("bundle overtaken by a longer one is rejected as no progress without penalty")
    void overtakenBundleIsRejectedAsNoProgressWithoutPenalty() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();
        // Two nodes build overlapping bundles; the longer one reaches consensus first
        final var longer =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), dataPayload()));
        final var shorter = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(longer, true);
        subject.handle(handleContext);
        final var afterLonger = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterLonger.receivedMessageId()).isEqualTo(2);

        // The shorter bundle was valid against the earlier channel, so its sender is not penalized
        setupHandleContext(shorter, true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS))
                .satisfies(e -> ((HandleException) e).maybeReplay(feeChargingContext, handleContext));
        verify(feeChargingContext, never()).charge(any(), any(), any());
        assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(afterLonger);
    }

    @Test
    @DisplayName("application that returns no data succeeds with an empty reply")
    void applicationReturningNoDataSucceedsWithEmptyReply() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(validSingleDataBundle(), true);
        putConnector();
        given(dispatchResult.getEvmCallResult()).willReturn(Bytes.EMPTY);
        given(accountStore.getContractById(argThat(id -> id != null && id.hasEvmAddress())))
                .willReturn(Account.newBuilder().smartContract(true).build());

        subject.handle(handleContext);

        final var reply =
                messageQueueStore.getMessage(CHANNEL_ID, 0).payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(reply.messageReplyData()).isEqualTo(Bytes.EMPTY);
    }

    @Test
    @DisplayName("successful call to an address without a contract is not a delivery")
    void successfulCallToNonContractIsApplicationError() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(validSingleDataBundle(), true);
        putConnector();
        given(dispatchResult.getEvmCallResult()).willReturn(Bytes.EMPTY);

        subject.handle(handleContext);

        final var reply =
                messageQueueStore.getMessage(CHANNEL_ID, 0).payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
    }

    @Test
    @DisplayName("a reply that completes a queued DATA message lowers the channel's queued DATA count")
    void replyLowersQueuedDataCount() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .queuedDataMessageCount(1)
                .build());
        putOutboundDataMessage(1);
        putConnector();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1))), true);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.queuedDataMessageCount()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
    }

    @Test
    @DisplayName("duplicate bundle does not resume a PAUSED channel")
    void duplicateBundleDoesNotResumePausedChannel() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        subject.handle(handleContext);
        // The peer then violates response ordering, which pauses the channel
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .status(ClprChannelStatus.PAUSED)
                .build());

        setupHandleContext(bundle, true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS));

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    @DisplayName("application dispatch success — SUCCESS response with dispatch call")
    void applicationDispatchSuccess() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        // dispatch returns SUCCESS (default mock behavior)
        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        // Verify dispatch was actually called
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("application dispatch failure — APPLICATION_ERROR response when dispatch returns non-SUCCESS")
    void applicationDispatchFailureStatus() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        // Override dispatch to return a failed status
        lenient().when(dispatchResult.status()).thenReturn(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED);

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
    }

    @Test
    @DisplayName("application dispatch throws HandleException — APPLICATION_ERROR response")
    void applicationDispatchThrowsException() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        // Override dispatch to throw HandleException
        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED));

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
    }

    @Test
    @DisplayName("successful dispatch captures application return data in response")
    void successfulDispatchCapturesReturnData() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        // The handler ABI-decodes the EVM result as `(bytes)`, so the mock must return the
        // ABI-encoded form of the inner payload.
        final var innerData = new byte[] {(byte) 0xCA, (byte) 0xFE};
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(abiEncodeBytes(innerData));

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(response.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.wrap(innerData));
    }

    @ParameterizedTest
    @CsvSource({
        "17, 23, 1000000, true", // exact serialized destination payload limit
        "18, 23, 1000000, false", // just over the limit, within the same ABI padding
        "2000000, 17, 1000000, false", // large untrusted EVM return
        "65526, 2000000, 4000000, true", // exact local serialized payload limit (10 framing bytes)
        "65527, 2000000, 4000000, false", // framing takes this return over the local cap
        "65537, 2000000, 4000000, false", // destination cannot override the local cap
        "17, 1000, 65559, true", // exact serialized destination sync budget after proof overhead
        "18, 1000, 65559, false", // within payload limit, but exceeds destination sync budget
        "17, 0, 1000000, true" // destination advertises no payload limit, so the local cap applies
    })
    void boundsApplicationReply(
            final int returnSize, final int peerMaxPayload, final long peerMaxSync, final boolean fits) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles()
                        .copyBuilder()
                        .maxMessagePayloadBytes(peerMaxPayload)
                        .maxSyncBytes(peerMaxSync)
                        .build())
                .build());
        setupHandleContext(validSingleDataBundle(), true);
        putConnector();
        final var returnData = new byte[returnSize];
        returnData[returnSize - 1] = 42;
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(returnData));

        subject.handle(handleContext);

        final var queued = messageQueueStore.getMessage(CHANNEL_ID, 1);
        final var reply = queued.payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.messageId()).isEqualTo(1);
        assertThat(reply.status())
                .isEqualTo(fits ? ClprMessageReplyStatus.SUCCESS : ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(reply.messageReplyData()).isEqualTo(fits ? Bytes.wrap(returnData) : Bytes.EMPTY);
        assertThat(queued.runningHashAfterProcessing())
                .isEqualTo(ClprHashUtils.computeRunningHash(ZERO_HASH, queued.payloadOrThrow()));
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({
        "1,17,SUCCESS,0,true",
        "1,17,SUCCESS,-1,false",
        "127,127,SUCCESS,0,true",
        "128,128,SUCCESS,0,true",
        "128,128,SUCCESS,-1,false",
        "16384,16384,SUCCESS,0,true",
        "72057594037927936,17,SUCCESS,0,true",
        "72057594037927936,17,SUCCESS,-1,false",
        "1,17,CONTRACT_REVERT_EXECUTED,0,true",
        "1,17,CONTRACT_REVERT_EXECUTED,-1,false",
        "128,128,CONTRACT_REVERT_EXECUTED,0,true",
        "128,128,CONTRACT_REVERT_EXECUTED,-1,false"
    })
    void boundsCompleteSerializedReplyAtMetadataBoundaries(
            final long inboundMessageId,
            final int returnSize,
            final ResponseCodeEnum dispatchStatus,
            final int limitOffset,
            final boolean fits) {
        final var expectedStatus = dispatchStatus == ResponseCodeEnum.SUCCESS
                ? ClprMessageReplyStatus.SUCCESS
                : ClprMessageReplyStatus.APPLICATION_ERROR;
        final var returned = new byte[returnSize];
        final var expectedPayload = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(inboundMessageId)
                        .status(expectedStatus)
                        .messageReplyData(Bytes.wrap(returned)))
                .build();
        final int limit = Math.toIntExact(
                        ClprMessagePayload.PROTOBUF.toBytes(expectedPayload).length())
                + limitOffset;
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, inboundMessageId - 1, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(limit))
                .build());
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, inboundMessageId - 1, 0, ZERO_HASH, List.of(dataPayload())),
                true);
        putConnector();
        given(dispatchResult.status()).willReturn(dispatchStatus);
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(returned));

        subject.handle(handleContext);

        final var payload = messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow();
        final var reply = payload.messageReplyOrThrow();
        assertThat(reply.messageId()).isEqualTo(inboundMessageId);
        assertThat(reply.status()).isEqualTo(fits ? expectedStatus : ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(reply.messageReplyData()).isEqualTo(fits ? Bytes.wrap(returned) : Bytes.EMPTY);
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(payload).length()).isLessThanOrEqualTo(limit);
    }

    @ParameterizedTest
    @CsvSource({"1,5,1000000", "128,6,1000000", "1,0,65541", "1,1024,33792", "1,1024,65536", "1,1024,65541"})
    void impossibleReplyBudgetQueuesMinimumErrorWithoutApplicationWork(
            final long inboundMessageId, final int peerPayloadLimit, final long peerSyncLimit) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, inboundMessageId - 1, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles()
                        .copyBuilder()
                        .maxMessagePayloadBytes(peerPayloadLimit)
                        .maxSyncBytes(peerSyncLimit))
                .build());
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, inboundMessageId - 1, 0, ZERO_HASH, List.of(dataPayload())),
                true);
        putConnector();

        subject.handle(handleContext);

        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
        assertThat(writableMessages.size()).isEqualTo(1);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(inboundMessageId, ClprMessageReplyStatus.APPLICATION_ERROR));
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(inboundMessageId);
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedRunningHash())
                .isEqualTo(runningHashOver(ZERO_HASH, List.of(dataPayload())));
    }

    @Test
    void minimumReplyWarningsAreRateLimitedAcrossBundlesAndResumeWithSuppressedCount() {
        final var time = mock(Time.class);
        final var initialTime = Instant.parse("2026-01-01T00:00:00Z");
        subject = new ClprSubmitBundleHandler(
                verifierFactory, entityIdFactory, channelLifecycle, new ClprBundleValidator(), time);
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        putConnector();
        final var captured = new LogCaptor(LogManager.getLogger(ClprSubmitBundleHandler.class));
        try {
            final int[] messagesPerBundle = {3, 2, 1, 1};
            final long[] elapsedSeconds = {0, 0, 59, 60};
            int totalMessages = 0;
            for (int bundle = 0; bundle < messagesPerBundle.length; bundle++) {
                given(time.now()).willReturn(initialTime.plusSeconds(elapsedSeconds[bundle]));
                final var before = channelStore.getChannel(CHANNEL_ID);
                final var messages = Collections.nCopies(messagesPerBundle[bundle], dataPayload());
                setupHandleContext(
                        buildBundle(
                                ClprChannelStatus.ACTIVE,
                                before.receivedMessageId(),
                                0,
                                before.receivedRunningHash(),
                                messages),
                        true);

                subject.handle(handleContext);

                totalMessages += messages.size();
                assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId())
                        .isEqualTo(totalMessages);
                assertThat(captured.warnLogs()).hasSize(bundle == 3 ? 2 : 1);
            }
            assertThat(captured.warnLogs().getFirst())
                    .contains(
                            "minimum error reply exceeds conservative allowance",
                            "minimumReplyBytes=6",
                            "maxSerializedReplyBytes=1",
                            "skipping application dispatch")
                    .doesNotContain("Due to rate limiting");
            assertThat(captured.warnLogs().getLast()).contains("receivedMsgId=7", "5 times without being reported");
            assertThat(writableMessages.size()).isEqualTo(totalMessages);
            for (int id = 1; id <= totalMessages; id++) {
                assertThat(messageQueueStore.getMessage(CHANNEL_ID, id).payloadOrThrow())
                        .isEqualTo(replyPayloadWithStatus(id, ClprMessageReplyStatus.APPLICATION_ERROR));
            }
            verify(handleContext, never()).dispatch(any(DispatchOptions.class));
            verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
        } finally {
            captured.stopCapture();
        }
    }

    @Test
    void impossibleReplyBudgetPreservesAckAnchorManifestAndDataProgress() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundSlot(1, replyPayload(1));
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        final var manifest = buildManifest(1, "10.0.0.1");
        final var content = buildBundleWithManifest(manifest, List.of(dataPayload()));
        final var bundle = content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(1))
                .newTrustAnchor(Bytes.fromHex("01"))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build();
        setupHandleContext(bundleTxn(bundle), true);
        putConnector();

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, List.of(dataPayload())));
        assertThat(channel.trustAnchor()).isEqualTo(bundle.newTrustAnchor());
        assertThat(channel.trustAnchorId()).isEqualTo(bundle.newTrustAnchorId());
        assertThat(channel.endpointManifest()).isEqualTo(manifest);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(1, ClprMessageReplyStatus.APPLICATION_ERROR));
        assertThat(writableMessages.size()).isEqualTo(1);
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
    }

    @Test
    void tinyPeerReplyBudgetStillAllowsAckAndStateProgress() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundSlot(1, replyPayload(1));
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        final var content = buildBundleWithManifest(null, List.of());
        final var updated = content.copyBuilder()
                .metadata(content.metadataOrThrow().copyBuilder().receivedMessageId(1))
                .newTrustAnchor(Bytes.fromHex("01"))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build();
        setupHandleContext(bundleTxn(updated), true);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.trustAnchor()).isEqualTo(updated.newTrustAnchor());
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void peerCanRaiseAnImpossibleReplyBudgetBeforeDataInTheSameBundle() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        final var repairedThrottles =
                defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(23).build();
        final var configUpdate = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(
                                        createLedgerConfig().copyBuilder().throttles(repairedThrottles))))
                .build();
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(configUpdate, dataPayload())), true);
        putConnector();
        final var returned = new byte[17];
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(returned));

        subject.handle(handleContext);

        final var payload = messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow();
        assertThat(payload.messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(payload.messageReplyOrThrow().messageId()).isEqualTo(2);
        assertThat(payload.messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.wrap(returned));
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(payload).length()).isEqualTo(23);
        assertThat(channelStore.getChannel(CHANNEL_ID).peerThrottles()).isEqualTo(repairedThrottles);
    }

    @Test
    void configBehindDataRepairsImpossibleReplyBudgetForLaterData() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        final var repairedThrottles =
                defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(23).build();
        final var configUpdate = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(
                                        createLedgerConfig().copyBuilder().throttles(repairedThrottles))))
                .build();
        final var messages = List.of(dataPayload(), configUpdate, dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, messages), true);
        putConnector();
        final var returned = new byte[17];
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(returned));

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(3);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, messages));
        assertThat(channel.peerThrottles()).isEqualTo(repairedThrottles);
        assertThat(writableMessages.size()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(1, ClprMessageReplyStatus.APPLICATION_ERROR));
        final var success = messageQueueStore.getMessage(CHANNEL_ID, 2).payloadOrThrow();
        assertThat(success.messageReplyOrThrow().messageId()).isEqualTo(3);
        assertThat(success.messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(success.messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.wrap(returned));
        assertThat(ClprMessagePayload.PROTOBUF.measureRecord(success)).isEqualTo(23);
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    void configWithoutThrottlesPreservesImpossibleReplyBudgetAndLaterConfigProgress() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var reducedThrottles =
                defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1).build();
        final var lowered = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(
                                        createLedgerConfig().copyBuilder().throttles(reducedThrottles))))
                .build();
        final var withoutThrottles = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(createLedgerConfig()
                                        .copyBuilder()
                                        .throttles((ClprThrottles) null)
                                        .timestamp(CONFIG_TIMESTAMP
                                                .copyBuilder()
                                                .seconds(CONFIG_TIMESTAMP.seconds() + 1)))))
                .build();
        final var restored = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(createLedgerConfig()
                                        .copyBuilder()
                                        .timestamp(CONFIG_TIMESTAMP
                                                .copyBuilder()
                                                .seconds(CONFIG_TIMESTAMP.seconds() + 2)))))
                .build();
        // The final budget fits a reply, but the DATA still sees the earlier one-byte cap.
        // A configuration without throttles must not reset that cap to the local fallback.
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE,
                        0,
                        0,
                        ZERO_HASH,
                        List.of(lowered, withoutThrottles, dataPayload(), restored)),
                true);

        subject.handle(handleContext);

        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        assertThat(writableMessages.size()).isEqualTo(1);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(3, ClprMessageReplyStatus.CONNECTOR_NOT_FOUND));
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(4);
        assertThat(channelStore.getChannel(CHANNEL_ID).peerThrottles())
                .isEqualTo(createLedgerConfig().throttles());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 9})
    void earlierReplyHonorsFirstPeerAdvertisementLaterInBundle(final int peerPayloadLimit) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var reducedThrottles = defaultTestThrottles()
                .copyBuilder()
                .maxMessagePayloadBytes(peerPayloadLimit)
                .build();
        final var configUpdate = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(createLedgerConfig()
                                        .copyBuilder()
                                        .throttles(reducedThrottles)
                                        .build())
                                .build())
                        .build())
                .build();
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), configUpdate)), true);
        putConnector();
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(abiEncodeBytes(new byte[4]));

        subject.handle(handleContext);

        final var reply =
                messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(reply.messageReplyData()).isEqualTo(Bytes.EMPTY);
        assertThat(channelStore.getChannel(CHANNEL_ID).peerThrottles()).isEqualTo(reducedThrottles);
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(2);
        verify(handleContext, times(peerPayloadLimit == 1 ? 0 : 1)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void replyUsesLastPeerLimitWhenBundleCarriesSeveralConfigUpdates() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var reducedThrottles =
                defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(9).build();
        final var lowered = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(createLedgerConfig()
                                        .copyBuilder()
                                        .throttles(reducedThrottles)
                                        .build())
                                .build())
                        .build())
                .build();
        final var restoredConfig = createLedgerConfig()
                .copyBuilder()
                .timestamp(CONFIG_TIMESTAMP
                        .copyBuilder()
                        .seconds(CONFIG_TIMESTAMP.seconds() + 1)
                        .build())
                .build();
        final var restored = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(restoredConfig)
                                .build())
                        .build())
                .build();
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), lowered, restored)),
                true);
        putConnector();
        final var returned = new byte[] {1, 2, 3, 4};
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(returned));

        subject.handle(handleContext);

        final var reply =
                messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        assertThat(reply.messageReplyData()).isEqualTo(Bytes.wrap(returned));
        assertThat(channelStore.getChannel(CHANNEL_ID).peerThrottles()).isEqualTo(restoredConfig.throttles());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 9})
    void acceptedReplyHonorsFirstPeerAdvertisementInDeferredTail(final int peerPayloadLimit) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var reducedThrottles = defaultTestThrottles()
                .copyBuilder()
                .maxMessagePayloadBytes(peerPayloadLimit)
                .build();
        final var configUpdate = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(createLedgerConfig()
                                        .copyBuilder()
                                        .throttles(reducedThrottles)
                                        .build())
                                .build())
                        .build())
                .build();
        // With max_queue_depth 1, only the first DATA has reply capacity; the second DATA and the
        // configuration update are deferred, but the reply is proved after the peer's update applies.
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), dataPayload(), configUpdate)),
                true);
        setQueueDepth(1);
        putConnector();
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(abiEncodeBytes(new byte[4]));

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        assertThat(channel.peerThrottles()).isNull();
        final var reply =
                messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow().messageReplyOrThrow();
        assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(reply.messageReplyData()).isEqualTo(Bytes.EMPTY);
        verify(handleContext, times(peerPayloadLimit == 1 ? 0 : 1)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void fullOrdinaryQueueCanSendRepliesAndDefersConfigurationUpdate() {
        putChannelWithConfigTimestamp(ClprChannelStatus.ACTIVE, 3, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        final var inbound = List.of(dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.nextMessageId()).isEqualTo(5);
        assertThat(channel.lastConfigTimestamp()).isEqualTo(ZERO_TIMESTAMP);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3).payloadOrThrow().hasMessageReply())
                .isTrue();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 4).payloadOrThrow().hasMessageReply())
                .isTrue();
    }

    @Test
    void acceptsFittingPrefixAndDispatchesDeferredDataOnRetry() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var afterPrefix = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterPrefix.receivedMessageId()).isEqualTo(2);
        assertThat(afterPrefix.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound.subList(0, 2)));
        assertThat(afterPrefix.nextMessageId()).isEqualTo(3);
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));

        // The peer can prove the original messages again with a fresh ACK. Only the unseen third DATA is dispatched.
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        setQueueDepth(2);
        subject.handle(handleContext);

        final var afterRetry = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterRetry.receivedMessageId()).isEqualTo(3);
        assertThat(afterRetry.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound));
        assertThat(afterRetry.ackedMessageId()).isEqualTo(2);
        assertThat(writableMessages.size()).isEqualTo(1);
        assertThat(messageQueueStore
                        .getMessage(CHANNEL_ID, 3)
                        .payloadOrThrow()
                        .messageReplyOrThrow()
                        .messageId())
                .isEqualTo(3);
        verify(handleContext, times(3)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void fullQueueCommitsAnchorAndManifestWithoutAcceptingData() {
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, Bytes.EMPTY);
        for (int id = 1; id <= 4; id++) {
            putOutboundSlot(id, replyPayload(id));
        }
        final var manifest = buildManifest(1, "10.0.0.1");
        final var bundle = buildBundleWithManifest(manifest, List.of(dataPayload()))
                .copyBuilder()
                .newTrustAnchor(Bytes.wrap(new byte[] {1}))
                .newTrustAnchorId(Bytes.wrap(new byte[] {2}))
                .build();
        setupHandleContext(bundleTxn(bundle), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.trustAnchor()).isEqualTo(bundle.newTrustAnchor());
        assertThat(channel.trustAnchorId()).isEqualTo(bundle.newTrustAnchorId());
        assertThat(channel.endpointManifest()).isEqualTo(manifest);
        assertThat(channel.receivedMessageId()).isZero();
        assertThat(channel.receivedRunningHash()).isEqualTo(Bytes.EMPTY);
        assertThat(channel.nextMessageId()).isEqualTo(5);
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void queueAboveReducedLimitAcceptsOneWayAckWithoutData() {
        putChannel(ClprChannelStatus.ACTIVE, 6, 0, ZERO_HASH);
        for (int id = 1; id <= 5; id++) {
            putOutboundSlot(id, replyPayload(id));
        }
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(dataPayload())), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.receivedMessageId()).isZero();
        assertThat(channel.nextMessageId()).isEqualTo(6);
        assertThat(writableMessages.size()).isEqualTo(4);
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void rejectsDataBeforeDispatchWhenReplyCapacityIsExhausted() {
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        for (int id = 1; id <= 4; id++) {
            putOutboundSlot(id, replyPayload(id));
        }
        final var originalChannel = channelStore.getChannel(CHANNEL_ID);
        setupHandleContext(validSingleDataBundle(), true);
        setQueueDepth(2);
        putConnector();

        assertThatThrownBy(() -> subject.handle(handleContext)).has(responseCode(CLPR_QUEUE_FULL));

        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
        assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(originalChannel);
        assertThat(writableMessages.size()).isEqualTo(4L);
    }

    @Test
    void fullReplyQueueCanUseSpaceFreedByAckInSameBundle() {
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        for (int id = 1; id <= 4; id++) {
            putOutboundSlot(id, replyPayload(id));
        }
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(dataPayload())), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.nextMessageId()).isEqualTo(6);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 5).payloadOrThrow().hasMessageReply())
                .isTrue();
        assertThat(writableMessages.size()).isEqualTo(4L);
    }

    @Test
    void replyToUnacknowledgedOneWaySlotDoesNotRemoveIt() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundSlot(1, replyPayload(9));
        final var queued = messageQueueStore.getMessage(CHANNEL_ID, 1);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(1))), true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isEqualTo(queued);
    }

    @ParameterizedTest
    @CsvSource({"1", "2", "3", "4", "5", "6", "7"})
    void expandOnlyQueueLimitDrainsPeerDataAheadOfReplies(final int bundleSize) {
        // A keeps its advertised credit of 5 even after its growth ceiling falls to 2.
        // B legitimately queues three DATA ahead of replies R1..R4.
        putChannelWithConfigTimestamp(ClprChannelStatus.ACTIVE, 5, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        for (int id = 1; id <= 4; id++) {
            putOutboundDataMessage(id);
        }
        final var currentConfig = createLedgerConfig()
                .copyBuilder()
                .throttles(defaultTestThrottles().copyBuilder().maxQueueDepth(5))
                .build();
        final var peerMessages = List.of(
                dataPayload(),
                dataPayload(),
                dataPayload(),
                replyPayload(1),
                replyPayload(2),
                replyPayload(3),
                replyPayload(4));
        final var lowerCeiling = HederaTestConfigBuilder.create()
                .withValue("clpr.maxQueueDepthCeiling", 2)
                .getOrCreateConfig();
        int received = 0;
        while (received < peerMessages.size()) {
            final var channel = channelStore.getChannel(CHANNEL_ID);
            final int end = Math.min(received + bundleSize, peerMessages.size());
            setupHandleContext(
                    buildBundle(
                            ClprChannelStatus.ACTIVE,
                            received,
                            4,
                            channel.receivedRunningHash(),
                            peerMessages.subList(received, end)),
                    true);
            given(configStore.getConfiguration()).willReturn(currentConfig);
            given(handleContext.configuration()).willReturn(lowerCeiling);

            subject.handle(handleContext);

            final var updated = channelStore.getChannel(CHANNEL_ID);
            assertThat(updated.receivedMessageId()).isEqualTo(end);
            assertThat(updated.nextMessageId() - updated.ackedMessageId() - 1).isLessThanOrEqualTo(10);
            assertThat(updated.lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
            received = end;
        }
        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(4);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, peerMessages));
        final var advertised = messageQueueStore
                .getMessage(CHANNEL_ID, 5)
                .payloadOrThrow()
                .controlOrThrow()
                .configUpdateOrThrow()
                .configurationOrThrow();
        assertThat(advertised.throttlesOrThrow().maxQueueDepth()).isEqualTo(5);
        assertThat(advertised).isEqualTo(currentConfig);

        // B can now receive and ACK A's config and replies, so both queues drain.
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE,
                        received,
                        channel.nextMessageId() - 1,
                        channel.receivedRunningHash(),
                        List.of()),
                true);
        given(configStore.getConfiguration()).willReturn(currentConfig);
        given(handleContext.configuration()).willReturn(lowerCeiling);
        subject.handle(handleContext);
        assertThat(writableMessages.size()).isZero();
    }

    @Test
    void replyCreditRemainsFiniteForPeerExceedingItsAdvertisedCredit() {
        putChannelWithConfigTimestamp(ClprChannelStatus.ACTIVE, 5, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        for (int id = 1; id <= 4; id++) {
            putOutboundDataMessage(id);
        }
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE,
                        0,
                        4,
                        ZERO_HASH,
                        List.of(
                                dataPayload(),
                                dataPayload(),
                                dataPayload(),
                                dataPayload(),
                                dataPayload(),
                                dataPayload())),
                true);
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(defaultTestThrottles().copyBuilder().maxQueueDepth(5))
                        .build());

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.receivedMessageId()).isEqualTo(5);
        assertThat(updated.nextMessageId() - updated.ackedMessageId() - 1).isEqualTo(10);
        assertThat(writableMessages.size()).isEqualTo(10);
    }

    @Test
    void queueAboveTwiceReducedLimitStillAcceptsOneWayAck() {
        // Five outstanding slots after the ACK exceed the reduced total capacity of four.
        putChannel(ClprChannelStatus.ACTIVE, 7, 0, ZERO_HASH);
        for (int id = 1; id <= 6; id++) {
            putOutboundSlot(id, replyPayload(id));
        }
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(dataPayload())), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.receivedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(writableMessages.size()).isEqualTo(5);
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void deferredReplyKeepsOneWaySlotsPastTheAcceptedAck() {
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putOutboundSlot(2, replyPayload(9));
        putConnector();
        // The peer has received both slots, but its reply to DATA 1 is deferred behind a third DATA.
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE,
                        0,
                        2,
                        ZERO_HASH,
                        List.of(dataPayload(), dataPayload(), dataPayload(), replyPayload(1))),
                true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(2);
        assertThat(channel.ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
    }

    @ParameterizedTest
    @CsvSource({"125,2", "126,1"})
    void emptyErrorReplyBudgetUsesEachInboundMessageId(final long receivedBefore, final int dispatched) {
        // A six-byte budget fits an empty APPLICATION_ERROR reply for ids below 128, but not for id 128.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, receivedBefore, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxSyncBytes(65_536L + 6))
                .build());
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE, receivedBefore, 0, ZERO_HASH, List.of(dataPayload(), dataPayload())),
                true);
        putConnector();
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[0]));

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(receivedBefore + 2);
        assertThat(writableMessages.size()).isEqualTo(2);
        verify(handleContext, times(dispatched)).dispatch(any(DispatchOptions.class));
        for (int slot = 1; slot <= 2; slot++) {
            assertThat(messageQueueStore.getMessage(CHANNEL_ID, slot).payloadOrThrow())
                    .isEqualTo(replyPayloadWithStatus(
                            receivedBefore + slot,
                            slot <= dispatched
                                    ? ClprMessageReplyStatus.SUCCESS
                                    : ClprMessageReplyStatus.APPLICATION_ERROR));
        }
    }

    @Test
    void incomingReplyIsBoundedByLocalLimitNotPeerLimit() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(3))
                .build());
        final var reply = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(1)
                        .status(ClprMessageReplyStatus.SUCCESS)
                        .messageReplyData(Bytes.wrap(new byte[] {1, 2, 3, 4})))
                .build();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply)), true);

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext).dispatch(captor.capture());
        final var calldata = captor.getValue().body().contractCallOrThrow().functionParameters();
        assertThat(calldata.getByte(4 + 3 * 32 - 1)).isEqualTo((byte) ClprMessageReplyStatus.SUCCESS.protoOrdinal());
        assertThat(calldata.getByte(4 + 5 * 32 - 1)).isEqualTo((byte) 4);
    }

    private void setQueueDepth(final int maxQueueDepth) {
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(defaultTestThrottles()
                                .copyBuilder()
                                .maxQueueDepth(maxQueueDepth)
                                .build())
                        .build());
    }

    @Test
    @DisplayName("failed dispatch captures revert data in response")
    void failedDispatchCapturesRevertData() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        final var innerRevert = new byte[] {(byte) 0xDE, (byte) 0xAD};
        lenient().when(dispatchResult.status()).thenReturn(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED);
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(abiEncodeBytes(innerRevert));

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(response.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.wrap(innerRevert));
    }

    @Test
    @DisplayName("null successful EVM result rolls back before reporting application failure")
    void nullSuccessfulEvmResultRollsBack() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(null);

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(response.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.EMPTY);
        verify(applicationStack).rollbackPreservingThrottleUsage();
        verify(applicationStack, never()).commit();
    }

    @Test
    @DisplayName("HandleException dispatch — response data stays empty")
    void handleExceptionDispatchEmptyResponseData() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED));

        subject.handle(handleContext);

        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
        assertThat(response.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.EMPTY);
        verify(applicationStack).rollback();
        verify(applicationStack, never()).commit();
    }

    @Test
    void validAbiEmptyResponseCommitsSuccessfulApplication() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);
        putConnector();
        given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[0]));

        subject.handle(handleContext);

        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow()).isEqualTo(replyPayload(1));
        verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        verify(applicationStack).commit();
        verify(applicationStack, never()).rollbackPreservingThrottleUsage();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "oversized",
                "malformed",
                "truncated",
                "missing",
                "unalignedOffset",
                "gapBeforeTail",
                "trailingWord"
            })
    void invalidSuccessfulResponseRollsBackBeforeSettlingExecutedGas(final String kind) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(128))
                .build());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);
        putConnector();
        pricedGasContext();
        final var result = switch (kind) {
            case "oversized" -> abiEncodeBytes(new byte[256]);
            case "malformed" -> Bytes.fromHex("ff");
            case "truncated" -> Bytes.wrap(new byte[32]);
            case "unalignedOffset", "gapBeforeTail" -> {
                final int offset = kind.equals("unalignedOffset") ? 33 : 64;
                final byte[] encoded = new byte[offset + 32];
                encoded[31] = (byte) offset;
                yield Bytes.wrap(encoded);
            }
            case "trailingWord" -> abiEncodeBytes(new byte[0]).append(Bytes.wrap(new byte[32]));
            default -> Bytes.EMPTY;
        };
        given(dispatchResult.getEvmCallResult()).willReturn(result);

        subject.handle(handleContext);

        final var order = inOrder(tokenServiceApi, applicationStack, handleContext, dispatchResult);
        order.verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE + 800);
        order.verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        order.verify(handleContext).dispatch(any(DispatchOptions.class));
        order.verify(applicationStack).rollbackPreservingThrottleUsage();
        // The 100 gas reported during dispatch is still billed after rollback: 800 reserved, 600 returned.
        order.verify(tokenServiceApi).transferFromTo(PAYER_ID, CONNECTOR_CONTRACT_ACCOUNT, 600L);
        verify(applicationStack, never()).commit();
        verify(handleContext).refundHandlerCharge(PAYER_ID, 1800L);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(1, ClprMessageReplyStatus.APPLICATION_ERROR));
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(1);
    }

    @Nested
    @DisplayName("reply size limit")
    class ReplySizeLimit {

        private static final int PEER_MAX_PAYLOAD_BYTES = 8;
        // The channel starts with receivedMessageId 0, so the bundle's single data message has id 1
        private static final long INBOUND_DATA_MESSAGE_ID = 1L;

        @ParameterizedTest
        @ValueSource(strings = {"SUCCESS", "CONTRACT_REVERT_EXECUTED"})
        @DisplayName(
                "given a reply over the peer's payload limit, then it is enqueued as APPLICATION_ERROR with no data")
        void givenReplyOverPeerLimit_thenEnqueuedAsApplicationErrorWithNoData(final ResponseCodeEnum dispatchStatus) {
            givenChannelWithPeerPayloadLimit(PEER_MAX_PAYLOAD_BYTES);
            setupHandleContext(validSingleDataBundle(), true);
            putConnector();
            given(dispatchResult.status()).willReturn(dispatchStatus);
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[PEER_MAX_PAYLOAD_BYTES + 1]));

            subject.handle(handleContext);

            assertApplicationErrorResponse();
        }

        @Test
        @DisplayName("given no peer throttles, when the reply exceeds the local payload limit, "
                + "then it is enqueued as APPLICATION_ERROR with no data")
        void givenNoPeerThrottles_whenReplyExceedsLocalLimit_thenEnqueuedAsApplicationErrorWithNoData() {
            // Smallest local limit that still accepts the inbound data message, which is measured serialized
            final int localMaxPayloadBytes = ClprMessagePayload.PROTOBUF.measureRecord(dataPayload());
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            setupHandleContext(validSingleDataBundle(), true, 100, localMaxPayloadBytes, 1_048_576L);
            putConnector();
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[localMaxPayloadBytes + 1]));

            subject.handle(handleContext);

            assertApplicationErrorResponse();
        }

        @Test
        void legacyLedgerLimitsCannotQueueAnUnsendableReply() {
            givenChannelWithPeerPayloadLimit(1_048_576);
            setupHandleContext(validSingleDataBundle(), true, 100, 1_048_576, 8_388_608L);
            putConnector();
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[65_536]));
            subject.handle(handleContext);
            assertApplicationErrorResponse();
        }

        @ParameterizedTest
        @CsvSource({"64,0", "64,1", "32768,0", "32768,1"})
        void reducedCalldataLimitBoundsTheSerializedApplicationReply(final int anchorSize, final int extraByte) {
            givenChannelWithPeerPayloadLimit(65_536);
            final var channel = channelStore
                    .getChannel(CHANNEL_ID)
                    .copyBuilder()
                    .trustAnchor(Bytes.wrap(new byte[anchorSize]))
                    .build();
            channelStore.put(channel);
            setupHandleContext(validSingleDataBundle(), true, 100, 65_536, 1_048_576L);
            given(handleContext.configuration())
                    .willReturn(HederaTestConfigBuilder.create()
                            .withValue("clpr.enabled", true)
                            .withValue("jumboTransactions.ethereumMaxCallDataSize", 64 * 1024)
                            .getOrCreateConfig());
            putConnector();
            final int budget = anchorSize == 64 ? 22 * 1024 : (62 - 23) * 1024 - channel.protobufSize();
            final int overhead = serializedReplySize(Bytes.wrap(new byte[budget])) - budget;
            final var replyData = Bytes.wrap(new byte[budget - overhead + extraByte]);
            assertThat(serializedReplySize(replyData)).isEqualTo(budget + extraByte);
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(replyData.toByteArray()));

            subject.handle(handleContext);

            if (extraByte == 0) {
                final var reply =
                        messageQueueStore.getMessage(CHANNEL_ID, 0).payload().messageReplyOrThrow();
                assertThat(reply.status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
                assertThat(reply.messageReplyData()).isEqualTo(replyData);
                verify(applicationStack).commit();
            } else {
                assertApplicationErrorResponse();
                verify(applicationStack).rollbackPreservingThrottleUsage();
            }
        }

        @Test
        @DisplayName("given a reply with size of the peer's payload limit then enqueue with SUCCESS")
        void givenReplySerializedAtPeerLimit_thenEnqueuedWithSuccessAndData() {
            final var replyData = Bytes.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
            givenChannelWithPeerPayloadLimit(serializedReplySize(replyData));
            setupHandleContext(validSingleDataBundle(), true);
            putConnector();
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(replyData.toByteArray()));

            subject.handle(handleContext);

            final var reply = messageQueueStore.getMessage(CHANNEL_ID, 0);
            assertThat(reply).isNotNull();
            assertThat(reply.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
            assertThat(reply.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(replyData);
        }

        @Test
        @DisplayName(
                "given reply fits the peer's payload limit but framing exceeds it, then it enqueue as APPLICATION_ERROR")
        void givenReplyDataAtPeerLimit_whenFramingExceedsIt_thenEnqueuedAsApplicationErrorWithNoData() {
            givenChannelWithPeerPayloadLimit(PEER_MAX_PAYLOAD_BYTES);
            setupHandleContext(validSingleDataBundle(), true);
            putConnector();
            given(dispatchResult.getEvmCallResult()).willReturn(abiEncodeBytes(new byte[PEER_MAX_PAYLOAD_BYTES]));

            subject.handle(handleContext);

            assertApplicationErrorResponse();
        }

        /**
         * Serialized size of the SUCCESS reply the handler builds for the bundle's single data message.
         */
        private int serializedReplySize(@NonNull final Bytes replyData) {
            return ClprMessagePayload.PROTOBUF.measureRecord(ClprMessagePayload.newBuilder()
                    .messageReply(ClprMessageReply.newBuilder()
                            .messageId(INBOUND_DATA_MESSAGE_ID)
                            .status(ClprMessageReplyStatus.SUCCESS)
                            .messageReplyData(replyData)
                            .build())
                    .build());
        }

        private void givenChannelWithPeerPayloadLimit(final int peerMaxPayloadBytes) {
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            channelStore.put(channelStore
                    .getChannel(CHANNEL_ID)
                    .copyBuilder()
                    .peerThrottles(peerThrottlesWithPayloadLimit(peerMaxPayloadBytes))
                    .build());
        }

        private ClprThrottles peerThrottlesWithPayloadLimit(final int peerMaxPayloadBytes) {
            return defaultTestThrottles()
                    .copyBuilder()
                    .maxMessagePayloadBytes(peerMaxPayloadBytes)
                    .build();
        }

        private void assertApplicationErrorResponse() {
            final var reply = messageQueueStore.getMessage(CHANNEL_ID, 0);
            assertThat(reply).isNotNull();
            assertThat(reply.payload()).isNotNull();
            assertThat(reply.payload().messageReplyOrThrow().status())
                    .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
            assertThat(reply.payload().messageReplyOrThrow().messageReplyData()).isEqualTo(Bytes.EMPTY);
        }
    }

    @Test
    @DisplayName("connector charged on successful dispatch — balance decremented")
    void connectorChargedOnSuccess() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnectorWithStakeAndBalance(100_000_000L, 0, 10_000_000L);

        subject.handle(handleContext);

        // The connector contract's hbar balance is charged via TokenServiceApi, not
        // an internal balance field. Just verify the transaction succeeded.
        final var updatedConnector = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(updatedConnector).isNotNull();
    }

    @Test
    @DisplayName("endpoint reimbursed on successful dispatch")
    void endpointReimbursedOnSuccess() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        // Verify transfer from connector contract to endpoint (payer)
        verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void minimumReplyPreservesConnectorFault(final boolean missing) {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(1))
                .build());
        setupHandleContext(validSingleDataBundle(), true);
        if (!missing) putConnectorWithStakeAndBalance(100_000_000L, 0, 0L);
        subject.handle(handleContext);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(
                        1,
                        missing
                                ? ClprMessageReplyStatus.CONNECTOR_NOT_FOUND
                                : ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED));
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("connector underfunded when balance insufficient — no dispatch, slashing triggered")
    void connectorUnderfundedWhenBalanceInsufficient() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnectorWithStakeAndBalance(100_000_000L, 0, 0L);
        // Balance 0 < worstCaseCharge (1_100_000) triggers the pre-check underfunded path; no dispatch

        subject.handle(handleContext);

        // No app dispatch should have happened
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        // Response should be CONNECTOR_UNDERFUNDED
        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response).isNotNull();
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED);
    }

    @ParameterizedTest
    @CsvSource({"false, SUCCESS", "true, SUCCESS", "false, CONTRACT_REVERT_EXECUTED", "true, CONTRACT_REVERT_EXECUTED"})
    void dataAndResponseExecutionPayActualNetworkGas(final boolean response, final ResponseCodeEnum status) {
        putChannel(ClprChannelStatus.ACTIVE, response ? 2 : 0, 0, ZERO_HASH);
        if (response) putOutboundDataMessage(1);
        final var messages = response ? List.of(replyPayload(1)) : List.of(dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, response ? 1 : 0, ZERO_HASH, messages), true);
        putConnector();
        pricedGasContext();
        // Response delivery is best-effort and consumes its gas report without inspecting status.
        lenient().when(dispatchResult.status()).thenReturn(status);

        subject.handle(handleContext);

        verify(handleContext).tryToCharge(PAYER_ID, 2000L);
        verify(handleContext).refundHandlerCharge(PAYER_ID, 1800L);
        verify(tokenServiceApi)
                .transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, (response ? 0 : WORST_CASE_CHARGE) + 800);
        verify(tokenServiceApi).transferFromTo(PAYER_ID, CONNECTOR_CONTRACT_ACCOUNT, 600L);
        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext).dispatch(captor.capture());
        assertThat(captor.getValue().payerId()).isEqualTo(CONNECTOR_CONTRACT_ACCOUNT);
        assertThat(captor.getValue().throttling()).isEqualTo(HandleContext.ConsensusThrottling.ON);
    }

    @ParameterizedTest
    @CsvSource({
        "false, THROTTLED_AT_CONSENSUS",
        "true, THROTTLED_AT_CONSENSUS",
        "false, CONSENSUS_GAS_EXHAUSTED",
        "true, CONSENSUS_GAS_EXHAUSTED"
    })
    void preExecutionThrottleRefundsAllCallbackGas(final boolean response, final ResponseCodeEnum status) {
        putChannel(ClprChannelStatus.ACTIVE, response ? 2 : 0, 0, ZERO_HASH);
        if (response) putOutboundDataMessage(1);
        final var messages = response ? List.of(replyPayload(1)) : List.of(dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, response ? 1 : 0, ZERO_HASH, messages), true);
        putConnector();
        pricedGasContext();
        // Response delivery is best-effort and consumes its gas report without inspecting status.
        lenient().when(dispatchResult.status()).thenReturn(status);
        given(dispatchResult.hasContractResult()).willReturn(false);

        final long initialBalance = 10_000_000L;
        final var balances = new HashMap<AccountID, Long>();
        balances.put(PAYER_ID, initialBalance);
        balances.put(CONNECTOR_CONTRACT_ACCOUNT, initialBalance);
        given(handleContext.tryToCharge(any(), anyLong())).willAnswer(invocation -> {
            balances.merge(invocation.getArgument(0), -invocation.getArgument(1, Long.class), Long::sum);
            return true;
        });
        doAnswer(invocation -> {
                    balances.merge(invocation.getArgument(0), invocation.getArgument(1), Long::sum);
                    return null;
                })
                .when(handleContext)
                .refundHandlerCharge(any(), anyLong());
        doAnswer(invocation -> {
                    final long amount = invocation.getArgument(2);
                    balances.merge(invocation.getArgument(0), -amount, Long::sum);
                    balances.merge(invocation.getArgument(1), amount, Long::sum);
                    return null;
                })
                .when(tokenServiceApi)
                .transferFromTo(any(), any(), anyLong());

        subject.handle(handleContext);

        verify(handleContext).dispatch(any(DispatchOptions.class));
        verify(handleContext).tryToCharge(PAYER_ID, 2000L);
        verify(handleContext).refundHandlerCharge(PAYER_ID, 2000L);
        final long nonGasCharge = response ? 0 : WORST_CASE_CHARGE;
        verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, nonGasCharge + 800);
        verify(tokenServiceApi).transferFromTo(PAYER_ID, CONNECTOR_CONTRACT_ACCOUNT, 800L);
        // DATA keeps its flat endpoint compensation; neither party has any net gas charge.
        assertThat(balances.get(PAYER_ID)).isEqualTo(initialBalance + nonGasCharge);
        assertThat(balances.get(CONNECTOR_CONTRACT_ACCOUNT)).isEqualTo(initialBalance - nonGasCharge);
    }

    @Test
    void sharesTotalGasAcrossBothCallbacksEvenWhenBilledGasIsRefunded() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), dataPayload())), true);
        putConnector();
        pricedGasContext();
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(createLedgerConfig()
                                .throttlesOrThrow()
                                .copyBuilder()
                                .maxGasPerMessage(1000))
                        .build());

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext, times(2)).dispatch(captor.capture());
        assertThat(captor.getAllValues().stream()
                        .mapToLong(o -> o.body().contractCallOrThrow().gas())
                        .toArray())
                .containsExactly(450, 450);
        verify(handleContext).refundHandlerCharge(PAYER_ID, 1600L);
    }

    @Test
    void sharesGasOnlyAcrossMessagesHandledInThisBundle() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(
                        ClprChannelStatus.ACTIVE,
                        0,
                        0,
                        ZERO_HASH,
                        List.of(dataPayload(), dataPayload(), dataPayload())),
                true);
        putConnector();
        pricedGasContext();
        // The third message is past max_messages_per_bundle, so it does not take a share of the gas
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(createLedgerConfig()
                                .throttlesOrThrow()
                                .copyBuilder()
                                .maxGasPerMessage(1000)
                                .maxMessagesPerBundle(2))
                        .build());

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext, times(2)).dispatch(captor.capture());
        assertThat(captor.getAllValues().stream()
                        .mapToLong(o -> o.body().contractCallOrThrow().gas())
                        .toArray())
                .containsExactly(450, 450);
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(2);
    }

    @Test
    void sharesGasOnlyAcrossCallbacksThatFitInTheRecordsAndResumesTheRest() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var inbound = List.of(dataPayload(), dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        putConnector();
        pricedGasContext();
        givenMaxGasPerMessage(1000);
        // max_messages_per_bundle allows all three, but the records left after verification fit two callbacks
        given(applicationStack.childRecordCapacity()).willReturn(2 * MESSAGE_CHILD_RECORDS);

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext, times(2)).dispatch(captor.capture());
        assertThat(captor.getAllValues().stream()
                        .mapToLong(o -> o.body().contractCallOrThrow().gas())
                        .toArray())
                .containsExactly(450, 450);
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(2);

        // The next bundle resumes from the third message, which gets that bundle's gas
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        pricedGasContext();
        givenMaxGasPerMessage(1000);

        subject.handle(handleContext);

        final var resumed = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext, times(3)).dispatch(resumed.capture());
        assertThat(resumed.getValue().body().contractCallOrThrow().gas()).isEqualTo(900);
        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(3);
    }

    private void givenMaxGasPerMessage(final long maxGasPerMessage) {
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(createLedgerConfig()
                                .throttlesOrThrow()
                                .copyBuilder()
                                .maxGasPerMessage(maxGasPerMessage))
                        .build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fundedConnectorCannotFinanceAnUnderfundedParentsGasEscrow(final boolean response) {
        putChannel(ClprChannelStatus.ACTIVE, response ? 2 : 0, 0, ZERO_HASH);
        if (response) putOutboundDataMessage(1);
        final var messages = response ? List.of(replyPayload(1)) : List.of(dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, response ? 1 : 0, ZERO_HASH, messages), true);
        putConnector();
        pricedGasContext();
        given(handleContext.tryToCharge(PAYER_ID, 2000L)).willReturn(false);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(INSUFFICIENT_PAYER_BALANCE));

        verify(handleContext).tryToCharge(PAYER_ID, 2000L);
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(handleContext, never()).refundHandlerCharge(any(), anyLong());
    }

    private void pricedGasContext() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", true)
                .withValue("contracts.maxGasPerTransaction", 1000L)
                .withValue("clpr.verifierGasLimit", 100L)
                .withValue("clpr.messageExecutionCost", MESSAGE_EXECUTION_COST)
                .withValue("clpr.endpointMarginPercent", ENDPOINT_MARGIN_PERCENT)
                .getOrCreateConfig();
        given(handleContext.configuration()).willReturn(config);
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(createLedgerConfig()
                                .throttlesOrThrow()
                                .copyBuilder()
                                .maxGasPerMessage(400))
                        .build());
        given(handleContext.getGasPriceInTinycents()).willReturn(2L);
        given(handleContext.tryToCharge(any(), anyLong())).willReturn(true);
        final var prices = org.mockito.Mockito.mock(com.hedera.node.app.spi.fees.ResourcePriceCalculator.class);
        given(handleContext.resourcePriceCalculator()).willReturn(prices);
        given(prices.resourcePricesFor(any(), any()))
                .willReturn(new com.hedera.node.app.spi.workflows.FunctionalityResourcePrices(
                        com.hedera.hapi.node.base.FeeData.DEFAULT, 1));
        final var rates = org.mockito.Mockito.mock(com.hedera.node.app.spi.fees.ExchangeRateInfo.class);
        given(handleContext.exchangeRateInfo()).willReturn(rates);
        given(rates.activeRate(any()))
                .willReturn(com.hedera.hapi.node.transaction.ExchangeRate.newBuilder()
                        .hbarEquiv(1)
                        .centEquiv(1)
                        .build());
        lenient().when(dispatchResult.getGasUsedForContractTxn()).thenReturn(100L);
        lenient().when(handleContext.dispatch(any(DispatchOptions.class))).thenAnswer(invocation -> {
            final DispatchOptions<?> options = invocation.getArgument(0);
            if (dispatchResult.hasContractResult()) {
                options.dispatchMetadata()
                        .getMetadata(CONTRACT_GAS_USAGE, ContractGasUsage.class)
                        .orElseThrow()
                        .recordGasUsed(dispatchResult.getGasUsedForContractTxn());
            }
            return dispatchResult;
        });
    }

    @Nested
    @DisplayName("max_gas_per_message ceiling (#129 — spec §1.1 / §6.0, test plan §3.10.3 / §5.6.2)")
    class MaxGasPerMessageCeiling {

        /**
         * Common arrangement: an ACTIVE channel at message id 0, a single data-message bundle,
         * the handle context, and a funded connector. Shared by every test below except the
         * response-delivery and multi-message cases, which build their own bundle.
         */
        private void setUpSingleDataDispatch() {
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
            setupHandleContext(bundle, true);
            putConnector();
        }

        @Test
        @DisplayName("3.10.3 — onClprMessage is dispatched with gas == throttles.maxGasPerMessage")
        void dataMessageDispatchUsesMaxGasPerMessage() {
            setUpSingleDataDispatch();

            subject.handle(handleContext);

            final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
            verify(handleContext).dispatch(captor.capture());
            final var dispatched = captor.getValue();
            // Asserting the exact throttle value (15_000_000) also guards against regressing to the
            // removed appDispatchGasLimit default (300_000L).
            assertThat(dispatched.body().contractCallOrThrow().gas()).isEqualTo(TEST_MAX_GAS_PER_MESSAGE);
        }

        @Test
        @DisplayName("6.0 — onClprResponse delivery is dispatched with gas == throttles.maxGasPerMessage")
        void responseDeliveryDispatchUsesMaxGasPerMessage() {
            // Bespoke arrangement: a response bundle acknowledging an outbound message, not a data bundle.
            putOutboundDataMessage(1);
            putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
            final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
            setupHandleContext(bundle, true);
            putConnector();

            subject.handle(handleContext);

            final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
            verify(handleContext).dispatch(captor.capture());
            assertThat(captor.getValue().body().contractCallOrThrow().gas()).isEqualTo(TEST_MAX_GAS_PER_MESSAGE);
        }

        @Test
        @DisplayName("onClprMessage is dispatched with no key treated as signed")
        void dataMessageDispatchTreatsNoKeyAsSigned() {
            setUpSingleDataDispatch();

            subject.handle(handleContext);

            final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
            verify(handleContext).dispatch(captor.capture());
            assertNoKeyTreatedAsSigned(captor.getValue());
        }

        @Test
        @DisplayName("onClprResponse delivery is dispatched with no key treated as signed")
        void responseDeliveryDispatchTreatsNoKeyAsSigned() {
            putOutboundDataMessage(1);
            putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
            final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
            setupHandleContext(bundle, true);
            putConnector();

            subject.handle(handleContext);

            final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
            verify(handleContext).dispatch(captor.capture());
            assertNoKeyTreatedAsSigned(captor.getValue());
        }

        private static void assertNoKeyTreatedAsSigned(final DispatchOptions<?> options) {
            final var keyVerifier = options.effectiveKeyVerifier();
            assertThat(keyVerifier).isNotNull();
            assertThat(keyVerifier.test(
                            Key.newBuilder().ed25519(Bytes.wrap(new byte[32])).build()))
                    .isFalse();
        }

        @Test
        @DisplayName("3.10.3 — dispatched gas tracks the configured throttle value (not hard-coded)")
        void dispatchGasTracksConfiguredThrottle() {
            final long customGas = 6_777_777L;
            setUpSingleDataDispatch();
            // An updateLedgerConfiguration change is honored on the next dispatch: throttles are
            // re-read from LEDGER_CONFIGURATION each handle.
            overrideMaxGasPerMessage(customGas);

            subject.handle(handleContext);

            final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
            verify(handleContext).dispatch(captor.capture());
            assertThat(captor.getValue().body().contractCallOrThrow().gas()).isEqualTo(customGas);
        }

        @Test
        @DisplayName("5.6.2 — over-budget callback yields APPLICATION_ERROR without corrupting channel state")
        void overBudgetCallbackYieldsApplicationErrorWithoutStateCorruption() {
            setUpSingleDataDispatch();

            // A callback that exhausts its gas budget surfaces as a non-SUCCESS dispatch status.
            lenient().when(dispatchResult.status()).thenReturn(ResponseCodeEnum.INSUFFICIENT_GAS);

            // Must not throw — gas overrun is a deterministic failure response, not a node crash.
            subject.handle(handleContext);

            // Deterministic APPLICATION_ERROR response with empty data.
            final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
            assertThat(response).isNotNull();
            assertThat(response.payload().messageReplyOrThrow().status())
                    .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
            assertThat(response.payload().messageReplyOrThrow().messageReplyData())
                    .isEqualTo(Bytes.EMPTY);

            // No peer penalty: a gas overrun is application misbehavior, not Connector misbehavior (spec §4.6).
            final var connector = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
            assertThat(connector).isNotNull();
            assertThat(connector.slashCount()).isZero();
            assertThat(connector.lockedStake()).isEqualTo(100_000_000L);

            // Channel state intact: message consumed in order, still ACTIVE, hash advanced.
            final var conn = channelStore.getChannel(CHANNEL_ID);
            assertThat(conn.receivedMessageId()).isEqualTo(1L);
            assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
            assertThat(conn.receivedRunningHash()).isNotEqualTo(ZERO_HASH);
        }

        @Test
        @DisplayName("5.6.2 — over-budget message in a multi-message bundle does not taint its siblings")
        void overBudgetMessageDoesNotTaintSiblingsInBundle() {
            // A gas overrun is a per-message APPLICATION_ERROR (it produces a Response), NOT a
            // bundle-tainting condition like a bad hash/size/ID. So a failure on the middle message
            // must not abort the first or third, and the running-hash chain must stay unbroken.
            // Bespoke arrangement: a 3-message bundle rather than the shared single-message one.
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            final var messages = List.of(dataPayload(), dataPayload(), dataPayload());
            final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, messages);
            setupHandleContext(bundle, true);
            putConnector();

            // Each message gets its own gas budget: message 2 exhausts it (INSUFFICIENT_GAS), 1 and 3 succeed.
            // The status is keyed to the dispatch index (0-based) rather than a positional thenReturn
            // sequence, because the handler reads result.status() several times per message (the if-check
            // plus a couple of log statements) — a per-call sequence would desync on the very first message.
            final var dispatchIndex = new java.util.concurrent.atomic.AtomicInteger(-1);
            lenient().when(handleContext.dispatch(any(DispatchOptions.class))).thenAnswer(inv -> {
                dispatchIndex.incrementAndGet();
                return dispatchResult;
            });
            lenient()
                    .when(dispatchResult.status())
                    .thenAnswer(inv ->
                            dispatchIndex.get() == 1 ? ResponseCodeEnum.INSUFFICIENT_GAS : ResponseCodeEnum.SUCCESS);

            subject.handle(handleContext);

            // All three messages dispatched and produced ordered replies (outbound slots 0, 1, 2).
            verify(handleContext, times(3)).dispatch(any(DispatchOptions.class));
            final var reply1 =
                    messageQueueStore.getMessage(CHANNEL_ID, 0).payload().messageReplyOrThrow();
            final var reply2 =
                    messageQueueStore.getMessage(CHANNEL_ID, 1).payload().messageReplyOrThrow();
            final var reply3 =
                    messageQueueStore.getMessage(CHANNEL_ID, 2).payload().messageReplyOrThrow();
            assertThat(reply1.messageId()).isEqualTo(1L);
            assertThat(reply1.status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
            assertThat(reply2.messageId()).isEqualTo(2L);
            assertThat(reply2.status()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
            assertThat(reply3.messageId()).isEqualTo(3L);
            assertThat(reply3.status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);

            // Channel advanced past all three and stayed ACTIVE, with the hash chain folded over
            // every message regardless of per-message dispatch outcome.
            var expectedHash = ZERO_HASH;
            for (final var m : messages) {
                expectedHash = ClprHashUtils.computeRunningHash(expectedHash, m);
            }
            final var conn = channelStore.getChannel(CHANNEL_ID);
            assertThat(conn.receivedMessageId()).isEqualTo(3L);
            assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
            assertThat(conn.receivedRunningHash()).isEqualTo(expectedHash);
        }

        @Test
        @DisplayName("5.6.2 — connector pays the execution charge on an over-budget message; not slashed")
        void overBudgetMessageStillChargesConnectorWithoutSlash() {
            // CEI debits the connector before dispatch, so the connector pays for the attempted
            // execution even when the callback runs out of gas. APPLICATION_ERROR carries no slash
            // (spec §4.6), so the connector's stake is untouched and no endpoint reimbursement fires.
            setUpSingleDataDispatch();
            lenient().when(dispatchResult.status()).thenReturn(ResponseCodeEnum.INSUFFICIENT_GAS);

            subject.handle(handleContext);

            // Sanity: the message failed with an application error.
            assertThat(messageQueueStore
                            .getMessage(CHANNEL_ID, 0)
                            .payload()
                            .messageReplyOrThrow()
                            .status())
                    .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);

            // The connector was charged the flat worst-case execution cost (WORST_CASE_CHARGE)
            // exactly once — the pre-dispatch CEI debit — despite the gas overrun.
            verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE);

            // No slash: stake and offence count are untouched (gas overrun is not Connector misbehavior).
            final var connector = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
            assertThat(connector).isNotNull();
            assertThat(connector.slashCount()).isZero();
            assertThat(connector.lockedStake()).isEqualTo(100_000_000L);
            // And no endpoint reimbursement transfer from the staking account (that only happens on slash).
            verify(tokenServiceApi, never()).transferFromTo(eq(STAKING_ACCOUNT), any(), anyLong());
        }

        @Test
        @DisplayName("within-budget dispatch succeeds; connector charge is independent of the gas limit")
        void withinBudgetDispatchChargesFlatExecutionCost() {
            setUpSingleDataDispatch();
            // Even with a very large gas ceiling, the charge stays the flat messageExecutionCost + margin.
            overrideMaxGasPerMessage(30_000_000L);

            subject.handle(handleContext);

            final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
            assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
            // WORST_CASE_CHARGE = messageExecutionCost + 10% margin, gas-limit-independent.
            verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE);
        }
    }

    @Test
    @DisplayName("ack update deletes outbound response messages")
    void ackUpdateDeletesOutboundResponses() {
        // Pre-populate outbound queue with responses at IDs 1, 2, 3
        for (int id = 1; id <= 3; id++) {
            messageQueueStore.put(
                    CHANNEL_ID,
                    id,
                    ClprMessageValue.newBuilder()
                            .payload(ClprMessagePayload.newBuilder()
                                    .messageReply(ClprMessageReply.newBuilder()
                                            .messageId(id)
                                            .status(ClprMessageReplyStatus.SUCCESS)
                                            .build())
                                    .build())
                            .runningHashAfterProcessing(ZERO_HASH)
                            .build());
        }

        // nextMessageId=4, ackedMessageId=0 → messages 1–3 are all un-acked
        putChannel(ClprChannelStatus.ACTIVE, 4, 0, ZERO_HASH);
        // Bundle acks all three outbound messages (metadata.receivedMessageId = 3)
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 3, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        // Every acked slot must be deleted
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3)).isNull();
        assertThat(channelStore.getChannel(CHANNEL_ID).ackedMessageId()).isEqualTo(3L);
    }

    @Test
    @DisplayName("rejects a bundle acknowledging outbound slots missing from the queue as local corruption")
    void rejectsAckOfMissingOutboundSlotsAsLocalCorruption() {
        // nextMessageId=4, ackedMessageId=0 → slots 1–3 must still be queued, but the queue is empty
        putChannel(ClprChannelStatus.ACTIVE, 4, 0, ZERO_HASH);
        // Bundle claims the peer received all three outbound messages
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 3, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INTERNAL_STATE_CORRUPTION));
        // The channel is left unchanged
        assertThat(channelStore.getChannel(CHANNEL_ID).ackedMessageId()).isZero();
    }

    @Test
    @DisplayName("peer CLOSING transitions local ACTIVE to CLOSING; inbound Data Message is dispatched normally")
    void peerClosingTransitionsLocalToClosing() {
        // putOutboundDataMessage(1) places a Data Message at slot 1; with ackedMessageId=0 the peer
        // has not acked it, so the step-11 scan finds it and dataMessagesDrained=false → stays CLOSING.
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        // Bundle with peer newly in CLOSING state
        final var bundle = buildBundle(ClprChannelStatus.CLOSING, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
        // Data Message while CLOSING is dispatched normally — a real SUCCESS response is enqueued at nextMessageId=2
        final var response = messageQueueStore.getMessage(CHANNEL_ID, 2);
        assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        verify(handleContext).dispatch(notNull(DispatchOptions.class));
    }

    @Test
    @DisplayName("DRAINED + peer DRAINED transitions to CLOSED and notifies channel lifecycle")
    void closedTransitionNotifiesChannelLifecycle() {
        // Pre-populate an outbound one-way (control) message at slot 0; the peer's ack of it in
        // this bundle is what carries the bundle past the EmptyBundle check (spec §4.2 Step 1a).
        final var controlMsg = ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .control(buildControlMessage(CONFIG_TIMESTAMP))
                        .build())
                .runningHashAfterProcessing(ZERO_HASH)
                .build();
        messageQueueStore.put(CHANNEL_ID, 1L, controlMsg);
        // Local DRAINED with one outbound control awaiting ack (nextMessageId=2, ackedMessageId=0).
        putChannel(ClprChannelStatus.DRAINED, 2, 0, ZERO_HASH);
        // Peer DRAINED, acks our slot 1 (peerReceivedMessageId=1) → outbound drains, both sides
        // converge to CLOSED.
        final var bundle = buildBundle(ClprChannelStatus.DRAINED, 0, 1, ZERO_HASH, List.of());
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertNotNull(updated);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSED);
    }

    @Test
    @DisplayName("DRAINED->CLOSED does not transition before all reply messages are acknowledged (Step 5b sub-check 2)")
    void drainedToClosedRequiresOutboundDrained() {
        // local=DRAINED, peer=CLOSING; peer has acked 3 of the local ledger's outbound messages
        putChannel(ClprChannelStatus.DRAINED, 4, 3, 3, ZERO_HASH);
        // Local ledger enqueues a fourth outbound message (reply)
        final var bundle = buildBundle(ClprChannelStatus.DRAINED, 3, 3, ZERO_HASH, List.of(replyPayload(4)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        // Spec says local channel only transitions if all outbound replies are also acknowledged
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.DRAINED);
    }

    @Test
    @DisplayName("peer CLOSED triggers CLOSING on local ACTIVE channel; inbound Data Message is dispatched normally")
    void closedPeerTriggersClosingOnActive() {
        // putOutboundDataMessage(1) places a Data Message at slot 1; with ackedMessageId=0 the peer
        // has not acked it, so the step-11 scan finds it and the channel remains CLOSING.
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        // Bundle with peer in CLOSED state should trigger ACTIVE→CLOSING just like CLOSING
        final var bundle = buildBundle(ClprChannelStatus.CLOSED, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
        // Peer's Data Message while (local) CLOSING is dispatched normally — a real SUCCESS response is enqueued at
        // nextMessageId=2
        final var response = messageQueueStore.getMessage(CHANNEL_ID, 2);
        assertThat(response.payload().messageReplyOrThrow().status()).isEqualTo(ClprMessageReplyStatus.SUCCESS);
        verify(handleContext).dispatch(notNull(DispatchOptions.class));
    }

    @Test
    @DisplayName(
            "CLOSING channel with all outbound acked and peer CLOSED cascades CLOSING→DRAINED→CLOSED in one bundle")
    void closingChannelDrainsAndClosesInOneBundle() {
        // Pre-populate an outbound control message at slot 1; the peer's ack of it in this bundle provides the progress
        // anchor
        final var controlMsg = ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .control(buildControlMessage(CONFIG_TIMESTAMP))
                        .build())
                .runningHashAfterProcessing(ZERO_HASH)
                .build();
        messageQueueStore.put(CHANNEL_ID, 1L, controlMsg);
        // Local CLOSING with one outbound control awaiting ack (nextMessageId=2, ackedMessageId=0).
        // When peer acks slot, ackedMessageId becomes 1 == nextMessageId-1 → outboundDrained=true.
        putChannel(ClprChannelStatus.CLOSING, 2, 0, ZERO_HASH);
        // Peer CLOSED, acks our slot 1 (peerReceivedMessageId=1) → outboundDrained fires.
        // Handler should cascade: CLOSING (now drained) → DRAINED → CLOSED in one handle call.
        final var bundle = buildBundle(ClprChannelStatus.CLOSED, 0, 1, ZERO_HASH, List.of());
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertNotNull(updated);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSED);
    }

    @Test
    @DisplayName("CLOSED channel rejects any bundle with CLPR_INVALID_CHANNEL_STATUS")
    void closedChannelRejectsBundle() {
        // Regression guard: a CLOSED channel must reject incoming bundles with
        // CLPR_INVALID_CHANNEL_STATUS, not CLPR_NO_PROGRESS (spec §4.2 step 0).
        putChannel(ClprChannelStatus.CLOSED, 0, 0, ZERO_HASH);
        setupHandleContext(validSingleDataBundle(), true);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("DRAINED channel transitions to CLOSED when peer is CLOSED")
    void drainedChannelTransitionsToClosedWhenPeerIsClosed() {
        // Pre-populate an outbound one-way (control) message at slot 0; the peer's ack of it in
        // this bundle is what carries the bundle past the EmptyBundle check
        final var controlMsg = ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .control(buildControlMessage(CONFIG_TIMESTAMP))
                        .build())
                .runningHashAfterProcessing(ZERO_HASH)
                .build();
        messageQueueStore.put(CHANNEL_ID, 1L, controlMsg);
        // Local DRAINED with one outbound control awaiting ack (nextMessageId=2, ackedMessageId=0).
        putChannel(ClprChannelStatus.DRAINED, 2, 0, ZERO_HASH);
        // Peer CLOSED, acks our slot 1 (peerReceivedMessageId=1) → outbound drains, channel
        // should converge to CLOSED (peer CLOSED is equivalent to DRAINED).
        final var bundle = buildBundle(ClprChannelStatus.CLOSED, 0, 1, ZERO_HASH, List.of());
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertNotNull(updated);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSED);
    }

    @Test
    @DisplayName("in-order response deletes matched data message, channel stays ACTIVE")
    void inOrderResponseDeletesDataMessage() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    @Test
    @DisplayName("response delivered to source application via onClprResponse callback")
    void responseDeliveredToSourceApplication() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);
        putConnector();

        given(handleContext.dispatch(any(DispatchOptions.class))).willAnswer(invocation -> {
            // A send from this callback scans this same queue for peer DATA credit.
            assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
            return dispatchResult;
        });

        subject.handle(handleContext);

        // Verify dispatch was called (once for the response delivery callback)
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("response delivery failure does not stop bundle processing")
    void responseDeliveryFailureDoesNotStopProcessing() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);
        putConnector();

        // Make dispatch throw — callback is best-effort
        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED));

        // Should not throw — bundle processing continues
        subject.handle(handleContext);

        // Data message should still be deleted (ordering was correct)
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    @Test
    @DisplayName("out-of-order response transitions ACTIVE to PAUSED")
    void outOfOrderResponsePausesChannel() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(3); // ID 2 was a response/control, already deleted
        putChannel(ClprChannelStatus.ACTIVE, 4, 0, ZERO_HASH);
        // Response for 3, but oldest data message is 1
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(3)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        verify(handleContext).tryToCharge(PAYER_ID, 5_000_000L);
        verify(handleContext, never()).tryToCharge(eq(ENDPOINT_ACCOUNT), anyLong());
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
        // Neither data message should be deleted
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3)).isNotNull();
    }

    @Test
    void insufficientPenaltyHeadroomRejectsTheBundleBeforeVerifierExecution() {
        final long alreadyCharged = 300;
        final long penalty = 5_000_000;
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        setupHandleContext(
                validSingleDataBundle()
                        .copyBuilder()
                        .transactionFee(alreadyCharged + penalty - 1)
                        .build(),
                true);
        final var builder = handleContext.savepointStack().getBaseBuilder(StreamBuilder.class);
        given(builder.isUserDispatch()).willReturn(true);
        given(builder.transactionFee()).willReturn(alreadyCharged);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(INSUFFICIENT_TX_FEE));

        verify(verifierFactory, never()).getVerifier(any());
        verify(handleContext, never()).tryToCharge(any(), anyLong());
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
    }

    @Test
    void orderingViolationChargesTheFullPenaltyWithinTheSignedOffer() {
        final long alreadyCharged = 300;
        final long penalty = 5_000_000;
        final long offered = alreadyCharged + penalty;
        putOutboundDataMessage(1);
        putOutboundDataMessage(3);
        putChannel(ClprChannelStatus.ACTIVE, 4, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(3)))
                        .copyBuilder()
                        .transactionFee(offered)
                        .build(),
                true);
        final var recordedFee = new java.util.concurrent.atomic.AtomicLong(alreadyCharged);
        final var builder = handleContext.savepointStack().getBaseBuilder(StreamBuilder.class);
        given(builder.isUserDispatch()).willReturn(true);
        given(builder.transactionFee()).willAnswer(_ -> recordedFee.get());
        given(handleContext.tryToCharge(PAYER_ID, penalty)).willAnswer(_ -> {
            recordedFee.addAndGet(penalty);
            return true;
        });

        subject.handle(handleContext);

        assertThat(recordedFee).hasValue(offered);
        verify(handleContext).tryToCharge(PAYER_ID, penalty);
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    @DisplayName("given a bundle acking more messages than it carries replies for, then the ack stops before the first"
            + " unanswered data message and the channel stays ACTIVE")
    void givenBundleAckingMoreThanItsReplies_thenAckStopsBeforeFirstUnansweredDataMessage() {
        // The peer received all 4 of our data messages, but its bundle was truncated after the first two replies.
        for (long id = 1; id <= 4; id++) {
            putOutboundDataMessage(id);
        }
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 4, ZERO_HASH, List.of(replyPayload(1), replyPayload(2))),
                true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(updated.ackedMessageId()).isEqualTo(2L);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 4)).isNotNull();
    }

    @Test
    @DisplayName("given the remaining replies arrive in a later bundle, when it is handled, then the ack completes")
    void givenRemainingRepliesInLaterBundle_whenHandled_thenAckCompletes() {
        for (long id = 1; id <= 4; id++) {
            putOutboundDataMessage(id);
        }
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        final var firstReplies = List.of(replyPayload(1), replyPayload(2));
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 4, ZERO_HASH, firstReplies), true);
        subject.handle(handleContext);
        var hashAfterFirst = ZERO_HASH;
        for (final var reply : firstReplies) {
            hashAfterFirst = ClprHashUtils.computeRunningHash(hashAfterFirst, reply);
        }

        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 2, 4, hashAfterFirst, List.of(replyPayload(3), replyPayload(4))),
                true);
        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(updated.ackedMessageId()).isEqualTo(4L);
        assertThat(updated.receivedMessageId()).isEqualTo(4L);
        for (long id = 1; id <= 4; id++) {
            assertThat(messageQueueStore.getMessage(CHANNEL_ID, id)).isNull();
        }
    }

    @Test
    @DisplayName(
            "given a bundle claiming the ack of a data message it carries no reply for, then it is rejected as no progress")
    void givenBundleClaimingAckOfUnansweredDataMessage_thenRejectedAsNoProgressWithoutPenalty() {
        // The peer reports it received our data message 1 but ships neither its reply nor anything else, so the ack
        // cannot move and the bundle is rejected. The peer may legitimately be deferring that reply, so the
        // submitting endpoint pays only the transaction fee, never the misbehavior penalty.
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of()), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS))
                .satisfies(e -> ((HandleException) e).maybeReplay(feeChargingContext, handleContext));
        verify(feeChargingContext, never()).charge(any(), any(), any());
        assertThat(channelStore.getChannel(CHANNEL_ID).ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
    }

    @Test
    @DisplayName("given a reply for the wrong data message after a matching one, then the channel is PAUSED and"
            + " nothing is acked")
    void givenReplyForWrongDataMessageAfterMatchingOne_thenChannelIsPausedAndNothingIsAcked() {
        for (long id = 1; id <= 3; id++) {
            putOutboundDataMessage(id);
        }
        putChannel(ClprChannelStatus.ACTIVE, 4, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 3, ZERO_HASH, List.of(replyPayload(1), replyPayload(3))),
                true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.PAUSED);
        assertThat(updated.ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
    }

    @Test
    @DisplayName("given a bundle acking data messages with a reply for the wrong one, then the channel is PAUSED")
    void givenBundleWithReplyForWrongDataMessage_thenChannelIsPaused() {
        for (long id = 1; id <= 4; id++) {
            putOutboundDataMessage(id);
        }
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 4, ZERO_HASH, List.of(replyPayload(2))), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.PAUSED);
        assertThat(updated.ackedMessageId()).isZero();
    }

    @Test
    @DisplayName("PAUSED auto-resumes on correct response")
    void pausedAutoResumesOnCorrectResponse() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.PAUSED, 2, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
    }

    @Test
    @DisplayName("PAUSED stays PAUSED on incorrect response")
    void pausedStaysPausedOnIncorrectResponse() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(3);
        putChannel(ClprChannelStatus.PAUSED, 4, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(3)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    @DisplayName("response for out-of-range message ID transitions to PAUSED")
    void outOfRangeResponsePauses() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        // Response for ID 5, which is beyond nextMessageId=2
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(5)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    @DisplayName("response when no data messages exist transitions to PAUSED")
    void responseWithNoDataMessagesPauses() {
        // Queue has no data messages (only control/responses that were deleted during ack)
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    @DisplayName("multiple in-order responses in one bundle all succeed")
    void multipleInOrderResponsesSucceed() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        final var bundle =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(replyPayload(1), replyPayload(2)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
    }

    @Test
    @DisplayName("responses succeed when remote also acks the messages it responds to")
    void responsesWithAckSucceed() {
        // Remote received our Data messages 1 and 2, and in this bundle it both
        // acks them (peerReceivedMessageId=2) AND sends responses for them.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        final var bundle =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(replyPayload(1), replyPayload(2)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
    }

    @Test
    @DisplayName("out-of-order responses in same bundle transitions to PAUSED")
    void outOfOrderResponsesInBundlePauses() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        // First response for 2 (wrong order), then response for 1 — entire bundle fails ordering pre-scan
        final var bundle =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(2), replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
        // Bundle rejected — no messages deleted
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
    }

    @Test
    @DisplayName("CLOSING channel does not transition to PAUSED on mismatch")
    void closingDoesNotTransitionToPaused() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.CLOSING, 2, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(replyPayload(5)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.CLOSING);
    }

    @Test
    @DisplayName("response for already-acked message transitions to PAUSED")
    void responseForAckedMessagePauses() {
        putOutboundDataMessage(7);
        putChannel(ClprChannelStatus.ACTIVE, 8, 5, ZERO_HASH);
        // Response for ID 3, which is <= ackedMessageId=5; peerReceivedMessageId=5 to match existing ack
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 5, ZERO_HASH, List.of(replyPayload(3)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
    }

    // ========== Lazy config propagation tests ==========

    @Test
    @DisplayName("lazy config propagation enqueues ConfigUpdate when config is stale")
    void lazyConfigPropagationEnqueuesConfigUpdate() {
        // Channel has stale config (ZERO_TIMESTAMP < CONFIG_TIMESTAMP). Use a single
        // inbound data slot so the bundle clears the EmptyBundle reject (spec §4.2 Step 1a);
        // the lazy-config behaviour under test is independent of the inbound payload type.
        putChannelWithConfigTimestamp(ClprChannelStatus.ACTIVE, 1, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        setupHandleContext(validSingleDataBundle(), true);

        subject.handle(handleContext);

        // ConfigUpdate control message is enqueued at slot 1 (before the CONNECTOR_NOT_FOUND
        // reply for the inbound slot, which lands at slot 2).
        final var enqueuedMsg = messageQueueStore.getMessage(CHANNEL_ID, 1);
        assertThat(enqueuedMsg).isNotNull();
        assertThat(enqueuedMsg.payload().hasControl()).isTrue();
        assertThat(enqueuedMsg.payload().controlOrThrow().hasConfigUpdate()).isTrue();

        // Channel should have updated lastConfigTimestamp and nextMessageId
        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
        // 1 (original) + 1 (config update) + 1 (CONNECTOR_NOT_FOUND reply for the inbound slot)
        assertThat(updated.nextMessageId()).isEqualTo(3);
    }

    @Test
    @DisplayName("no config propagation when timestamp is current")
    void noConfigPropagationWhenTimestampCurrent() {
        // Channel already has current config (CONFIG_TIMESTAMP == CONFIG_TIMESTAMP). A single
        // inbound data slot makes the bundle non-empty per spec §4.2 Step 1a.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        setupHandleContext(validSingleDataBundle(), true);

        subject.handle(handleContext);

        // No ConfigUpdate is enqueued; only the CONNECTOR_NOT_FOUND reply for the inbound slot at slot 1.
        final var slot1 = messageQueueStore.getMessage(CHANNEL_ID, 1);
        assertThat(slot1).isNotNull();
        assertThat(slot1.payload().hasMessageReply()).isTrue();
        assertThat(slot1.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);

        // nextMessageId advances only for the CONNECTOR_NOT_FOUND reply (1 → 2)
        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.nextMessageId()).isEqualTo(2);
    }

    @Test
    @DisplayName("config propagation runs even when channel is CLOSING")
    void configPropagationFiresInClosing() {
        // Spec §4.2 Step 5c imposes no status restriction on lazy config propagation: as long as
        // the channel can still emit outbound messages, a stale config must be flushed so the
        // peer sees the latest ledger config before we drain. The handler enqueues the
        // ConfigUpdate first, then the CONNECTOR_NOT_FOUND reply for the inbound slot.
        putChannelWithConfigTimestamp(ClprChannelStatus.CLOSING, 1, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        setupHandleContext(validSingleDataBundle(), true);

        subject.handle(handleContext);

        // Slot 1 = ConfigUpdate control message (lazy propagation)
        final var slot1 = messageQueueStore.getMessage(CHANNEL_ID, 1);
        assertThat(slot1).isNotNull();
        assertThat(slot1.payload().hasControl()).isTrue();
        assertThat(slot1.payload().controlOrThrow().hasConfigUpdate()).isTrue();

        // Slot 2 = CONNECTOR_NOT_FOUND reply for the inbound slot
        final var slot2 = messageQueueStore.getMessage(CHANNEL_ID, 2);
        assertThat(slot2).isNotNull();
        assertThat(slot2.payload().hasMessageReply()).isTrue();
        assertThat(slot2.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);
    }

    @Test
    @DisplayName("empty bundle (no messages, no anchor advance, no ack progress) is rejected")
    void emptyBundleIsRejected() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var emptyBundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of());
        setupHandleContext(emptyBundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS));
    }

    @Test
    @DisplayName("bundle with no messages but non-empty trust anchor advancement is accepted")
    void acceptsBundleWithTrustAnchorOnly() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        // Build a ClprBundleContent with a non-empty newTrustAnchor and newTrustAnchorId but no messages.
        // PassThroughClprVerifier deserializes the payload bytes directly as ClprBundleContent.
        // The trust anchor advancement alone satisfies the NoProgress check.
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(1)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .newTrustAnchor(Bytes.wrap(new byte[] {1, 2, 3, 4}))
                .newTrustAnchorId(Bytes.wrap(new byte[] {5, 6, 7, 8}))
                .build();
        setupHandleContext(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.trustAnchor()).isEqualTo(Bytes.wrap(new byte[] {1, 2, 3, 4}));
        assertThat(updated.trustAnchorId()).isEqualTo(Bytes.wrap(new byte[] {5, 6, 7, 8}));
    }

    @ParameterizedTest
    @CsvSource({"1024, 0, true", "12288, 0, false", "12288, 1, true"})
    void largerAnchorMustFitTheUnreceivedQueue(final int replyBytes, final long received, final boolean fits) {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        final var previous = channelStore.getChannel(CHANNEL_ID);
        final var queued = ClprMessagePayload.newBuilder()
                .messageReply(
                        ClprMessageReply.newBuilder().messageId(1).messageReplyData(Bytes.wrap(new byte[replyBytes])))
                .build();
        putOutboundSlot(1, queued);
        final var rotation = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1)
                        .sentRunningHash(ZERO_HASH)
                        .receivedMessageId(received)
                        .status(ClprChannelStatus.ACTIVE))
                .newTrustAnchor(Bytes.wrap(new byte[32 * 1024]))
                .newTrustAnchorId(Bytes.fromHex("02"))
                .build();
        setupHandleContext(bundleTxn(rotation), true);
        given(handleContext.configuration())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("clpr.enabled", true)
                        .withValue("jumboTransactions.ethereumMaxCallDataSize", 64 * 1024)
                        .getOrCreateConfig());

        if (fits) {
            subject.handle(handleContext);
            final var updated = channelStore.getChannel(CHANNEL_ID);
            assertThat(updated.trustAnchor()).isEqualTo(rotation.newTrustAnchor());
            assertThat(updated.ackedMessageId()).isEqualTo(received);
        } else {
            assertThatThrownBy(() -> subject.handle(handleContext)).has(responseCode(CLPR_QUEUE_FULL));
            assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(previous);
            assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payload()).isEqualTo(queued);
        }
    }

    @Test
    @DisplayName("rejects bundle when verifier returns same trust_anchor_id as stored (spec §2.1.2 Criterion 2)")
    void rejectsBundleWithSameTrustAnchorIdAsStored() {
        // Spec §2.1.2 Criterion 2: trust anchor advancement requires the verifier's returned
        // new_trust_anchor_id to differ from the pre-bundle Channel.trust_anchor_id. A bundle
        // that carries a non-empty successor anchor with the SAME id as stored does not advance
        // the trust anchor — with no other progress signals, the bundle MUST be rejected.
        final var storedTrustAnchorId = Bytes.wrap(new byte[] {5, 6, 7, 8});
        channelStore.put(ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .verifierContract(VERIFIER_CONTRACT)
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(1)
                .ackedMessageId(0)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .receivedRunningHash(ZERO_HASH)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerConfigTimestamp(ZERO_TIMESTAMP)
                .trustAnchor(Bytes.wrap(new byte[] {1, 2, 3, 4}))
                .trustAnchorId(storedTrustAnchorId)
                .build());

        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(1)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .newTrustAnchor(Bytes.wrap(new byte[] {9, 9, 9, 9}))
                .newTrustAnchorId(storedTrustAnchorId)
                .build();
        setupHandleContext(bundleTxn(bundleContent), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS));
    }

    // ---- #333: Step 1b — apply new_endpoint_manifest / #334: Criterion 5 ----

    @Test
    @DisplayName("#333: manifest replaced when version advances")
    void manifestReplacedWhenVersionAdvances() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var newManifest = buildManifest(3L, "10.0.0.5");
        // Bundle carries a message (Criterion 1) so progress isn't in question; we're
        // asserting only that the manifest write lands.
        final var bundleContent = buildBundleWithManifest(newManifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(3L);
        assertThat(updated.endpointManifestOrThrow()).isEqualTo(newManifest);
    }

    @Test
    @DisplayName("manifest with outbound-only endpoints alongside dialable ones is stored as a whole")
    void manifestWithOutboundOnlyEndpointsIsStored() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 1L);
        final var dialable = buildManifest(3L, "10.0.0.5").endpoints().getFirst();
        final var newManifest = buildManifest(3L, "10.0.0.5")
                .copyBuilder()
                .endpoints(
                        dialable.copyBuilder()
                                .serviceEndpoint((ClprServiceEndpoint) null)
                                .build(),
                        dialable.copyBuilder()
                                .serviceEndpoint(dialable.serviceEndpointOrThrow()
                                        .copyBuilder()
                                        .ipAddress(""))
                                .build(),
                        dialable)
                .build();
        final var bundleContent = buildBundleWithManifest(newManifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(3L);
        assertThat(updated.endpointManifestOrThrow()).isEqualTo(newManifest);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "10.0.0.5\u0000", "peer\u0000.example.com"})
    @DisplayName("malformed endpoint host is dropped from the manifest and the bundle's messages are processed")
    void malformedEndpointHostIsDroppedAndBundleProcessed(final String host) {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 1L);
        final var before = channelStore.getChannel(CHANNEL_ID);
        final var dialable = buildManifest(3L, "10.0.0.6").endpoints().getFirst();
        final var manifest = buildManifest(3L, host)
                .copyBuilder()
                .endpoints(buildManifest(3L, host).endpoints().getFirst(), dialable)
                .build();
        final var bundleContent = buildBundleWithManifest(manifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(3L);
        assertThat(updated.endpointManifestOrThrow().endpoints()).containsExactly(dialable);
        assertThat(updated.receivedMessageId()).isEqualTo(before.receivedMessageId() + 1);
    }

    @Test
    @DisplayName("#333: stale manifest silently skipped, bundle still processes")
    void staleManifestSilentlySkipped() {
        // Cache is at v=5; bundle carries v=3 (stale) — silent skip, bundle still succeeds
        // via Criterion 1 (message).
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        final var staleManifest = buildManifest(3L, "10.0.0.3");
        final var bundleContent = buildBundleWithManifest(staleManifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(5L);
    }

    @Test
    @DisplayName("#333: absent manifest silently skipped, bundle still processes")
    void absentManifestSilentlySkipped() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        // Bundle carries no new_endpoint_manifest.
        final var bundleContent = buildBundleWithManifest(null, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(5L);
    }

    @Test
    @DisplayName("#333: manifest update applied on DRAINED channel")
    void manifestUpdateAppliedOnDrainedChannel() {
        putChannelWithManifestVersion(ClprChannelStatus.DRAINED, 0, 0, ZERO_HASH, 1L);
        final var newManifest = buildManifest(2L, "10.0.0.7");
        // Peer bundle metadata declares ACTIVE (peer's own channel state); local receiver
        // stays DRAINED. Manifest advancement is Criterion 5, satisfying NoProgress on its own.
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1)
                        .sentRunningHash(ZERO_HASH)
                        .receivedMessageId(0)
                        .status(ClprChannelStatus.ACTIVE)
                        .build())
                .newEndpointManifest(newManifest)
                .build();
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(2L);
        assertThat(updated.endpointManifestOrThrow()).isEqualTo(newManifest);
    }

    @Test
    @DisplayName("#334: bundle with only advancing manifest satisfies NoProgress via Criterion 5")
    void bundleWithOnlyAdvancingManifestSatisfiesProgress() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var newManifest = buildManifest(1L, "10.0.0.11");
        // No messages, no trust anchor, no ack advance, no state transition — only Criterion 5.
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1)
                        .sentRunningHash(ZERO_HASH)
                        .receivedMessageId(0)
                        .status(ClprChannelStatus.ACTIVE)
                        .build())
                .newEndpointManifest(newManifest)
                .build();
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.endpointManifestVersion()).isEqualTo(1L);
    }

    @Test
    @DisplayName("#334: stale-only manifest fails NoProgress (Criterion 5 requires advance)")
    void bundleWithStaleManifestOnlyIsNoProgress() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        final var staleManifest = buildManifest(3L, "10.0.0.13");
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1)
                        .sentRunningHash(ZERO_HASH)
                        .receivedMessageId(0)
                        .status(ClprChannelStatus.ACTIVE)
                        .build())
                .newEndpointManifest(staleManifest)
                .build();
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS));
    }

    @Test
    @DisplayName("no-progress pure ack still records the peer's view of our manifest version")
    void noProgressBundleStillRecordsPeerObservedManifestVersion() {
        // On an idle channel the peer's pure acks are the only bundles carrying its view of our manifest; they are
        // rejected as no-progress, so the version must be recorded before that check or the push loop never ends.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var bundleContent = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1)
                        .sentRunningHash(ZERO_HASH)
                        .receivedMessageId(0)
                        .status(ClprChannelStatus.ACTIVE)
                        .endpointManifestVersion(7L)
                        .build())
                .build();
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NO_PROGRESS));
        verify(channelLifecycle).recordPeerObservedManifestVersion(CHANNEL_ID, 7L);
    }

    @Test
    void recoveryReplacesExpectedManifestWithoutAdvancingQueue() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        final var replacement = buildManifest(3L, "10.0.0.5");
        final var proofTimestamp = new Timestamp(100L, 0);
        final var content = ClprBundleContent.newBuilder()
                .newEndpointManifest(replacement)
                .manifestProofTimestamp(proofTimestamp)
                .build();
        final var txn = bundleTxn(content);
        setupHandleContext(
                txn.copyBuilder()
                        .clprSubmitBundle(
                                txn.clprSubmitBundleOrThrow().copyBuilder().expectedCachedManifestVersion(5L))
                        .build(),
                true);

        given(handleContext.hasPrivilegedAuthorization()).willReturn(AUTHORIZED);
        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.endpointManifestOrThrow()).isEqualTo(replacement);
        assertThat(channel.endpointManifestVersion()).isEqualTo(3L);
        assertThat(channel.endpointManifestProofTimestamp()).isEqualTo(proofTimestamp);
        assertThat(channel.peerManifestRecovered()).isTrue();
        assertThat(channel.receivedMessageId()).isZero();
        assertThat(channel.ackedMessageId()).isZero();
    }

    @Test
    void recoveredManifestAcceptsOnlyHigherVersionsFromLaterSourceBlocks() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var historical = ClprBundleContent.newBuilder()
                .newEndpointManifest(buildManifest(5L, "10.0.0.5"))
                .manifestProofTimestamp(new Timestamp(99L, 999_999_999))
                .build();
        setupHandleContext(bundleTxn(historical), true);
        subject.handle(handleContext);
        assertThat(channelStore.getChannel(CHANNEL_ID).endpointManifestVersion())
                .isEqualTo(5L);

        final var cutoff = new Timestamp(100L, 50);
        final var recovery = bundleTxn(ClprBundleContent.newBuilder()
                .newEndpointManifest(buildManifest(3L, "10.0.0.6"))
                .manifestProofTimestamp(cutoff)
                .build());
        setupHandleContext(
                recovery.copyBuilder()
                        .clprSubmitBundle(
                                recovery.clprSubmitBundleOrThrow().copyBuilder().expectedCachedManifestVersion(5L))
                        .build(),
                true);
        given(handleContext.hasPrivilegedAuthorization()).willReturn(AUTHORIZED);
        subject.handle(handleContext);
        final var recovered = channelStore.getChannel(CHANNEL_ID);
        assertThat(recovered.endpointManifestVersion()).isEqualTo(3L);

        final var ordinaryUpdate = ClprBundleContent.newBuilder()
                .newEndpointManifest(buildManifest(4L, "10.0.0.8"))
                .build();
        for (final var content : List.of(
                historical,
                ordinaryUpdate,
                ordinaryUpdate.copyBuilder().manifestProofTimestamp(cutoff).build())) {
            setupHandleContext(bundleTxn(content), true);
            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOf(HandleException.class)
                    .has(responseCode(CLPR_NO_PROGRESS));
            assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(recovered);
        }

        final var later = new Timestamp(100L, 51);
        setupHandleContext(
                bundleTxn(ordinaryUpdate
                        .copyBuilder()
                        .manifestProofTimestamp(later)
                        .build()),
                true);
        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.endpointManifestOrThrow()).isEqualTo(ordinaryUpdate.newEndpointManifestOrThrow());
        assertThat(channel.endpointManifestProofTimestamp()).isEqualTo(later);
    }

    @Test
    void recoveryRequiresProofNewerThanPreviouslyInstalledManifest() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        final var cutoff = new Timestamp(100L, 50);
        final var before = channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .endpointManifestProofTimestamp(cutoff)
                .build();
        channelStore.put(before);
        final var txn = bundleTxn(ClprBundleContent.newBuilder()
                .newEndpointManifest(buildManifest(3L, "10.0.0.5"))
                .manifestProofTimestamp(cutoff)
                .build());
        setupHandleContext(
                txn.copyBuilder()
                        .clprSubmitBundle(
                                txn.clprSubmitBundleOrThrow().copyBuilder().expectedCachedManifestVersion(5L))
                        .build(),
                true);
        given(handleContext.hasPrivilegedAuthorization()).willReturn(AUTHORIZED);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(before);
    }

    @Test
    void recoveryRejectsAChangedCachedVersion() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 6L);
        final var before = channelStore.getChannel(CHANNEL_ID);
        final var content = ClprBundleContent.newBuilder()
                .newEndpointManifest(buildManifest(3L, "10.0.0.5"))
                .build();
        final var txn = bundleTxn(content);
        setupHandleContext(
                txn.copyBuilder()
                        .clprSubmitBundle(
                                txn.clprSubmitBundleOrThrow().copyBuilder().expectedCachedManifestVersion(5L))
                        .build(),
                true);

        given(handleContext.hasPrivilegedAuthorization()).willReturn(AUTHORIZED);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(before);
    }

    @Test
    void recoveryRequiresAdminEvenWhenSubmittedByANode() {
        final var txn = validSingleDataBundle();
        setupHandleContext(
                txn.copyBuilder()
                        .clprSubmitBundle(
                                txn.clprSubmitBundleOrThrow().copyBuilder().expectedCachedManifestVersion(5L))
                        .build(),
                true);
        given(handleContext.hasPrivilegedAuthorization()).willReturn(UNAUTHORIZED);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(AUTHORIZATION_FAILED));
        verifyNoInteractions(verifierFactory, channelLifecycle);
    }

    @Test
    @DisplayName("manifest advance in a bundle rejected by a later check does not reseed peer endpoint cache")
    void rejectedBundleDoesNotReseedPeerEndpointCache() {
        // The Step 1b channel write is rolled back with the failed transaction, so the node-local cache must not pick
        // up the unapplied manifest's endpoints either.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var newManifest = buildManifest(3L, "10.0.0.5");
        final var valid = buildBundleWithManifest(newManifest, List.of(dataPayload()));
        final var badHash = valid.copyBuilder()
                .metadata(valid.metadataOrThrow()
                        .copyBuilder()
                        .sentRunningHash(ZERO_HASH)
                        .build())
                .build();
        setupHandleContextWithFlags(bundleTxn(badHash), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_RUNNING_HASH_MISMATCH));
    }

    @Test
    @DisplayName("manifest advancement stores the new peer manifest")
    void manifestAdvancementStoresNewPeerManifest() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var newManifest = buildManifest(3L, "10.0.0.5");
        final var bundleContent = buildBundleWithManifest(newManifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        final var stored = requireNonNull(channelStore.getChannel(CHANNEL_ID));
        assertThat(stored.endpointManifestOrThrow().endpoints()).isEqualTo(newManifest.endpoints());
        assertThat(stored.endpointManifestVersion()).isEqualTo(3L);
    }

    @Test
    @DisplayName("stale manifest does not replace the stored peer manifest")
    void staleManifestDoesNotReplaceStoredPeerManifest() {
        putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
        final var staleManifest = buildManifest(3L, "10.0.0.3");
        final var bundleContent = buildBundleWithManifest(staleManifest, List.of(dataPayload()));
        setupHandleContextWithFlags(bundleTxn(bundleContent), true);

        subject.handle(handleContext);

        assertThat(requireNonNull(channelStore.getChannel(CHANNEL_ID)).endpointManifestVersion())
                .isEqualTo(5L);
    }

    @Test
    @DisplayName("received ConfigUpdate control message updates peerConfigTimestamp")
    void receivedConfigUpdateUpdatesPeerTimestamp() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);

        // Build a bundle containing a ConfigUpdate control message
        final var peerTimestamp = Timestamp.newBuilder().seconds(5000).nanos(42).build();
        final var configUpdatePayload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(peerTimestamp))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(configUpdatePayload));
        // Control messages are exempt from the Data-message payload ceiling.
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(configUpdatePayload).length())
                .isGreaterThan(1);
        setupHandleContext(bundle, true, 1000, 1, 1_048_576L);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.peerConfigTimestamp()).isEqualTo(peerTimestamp);
    }

    @Test
    @DisplayName("ConfigUpdate without a configuration is consumed and leaves peerConfigTimestamp unchanged")
    void configUpdateWithoutConfigurationLeavesPeerTimestampUnchanged() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var before = channelStore.getChannel(CHANNEL_ID);

        final var emptyConfigUpdatePayload = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder().build())
                        .build())
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(emptyConfigUpdatePayload));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.receivedMessageId()).isEqualTo(1L);
        assertThat(updated.peerConfigTimestamp()).isEqualTo(before.peerConfigTimestamp());
        assertThat(updated.peerThrottles()).isEqualTo(before.peerThrottles());
    }

    @Test
    @DisplayName("rejects bundle containing a ClprControlMessage with no known variant (spec §1.3)")
    void rejectsControlMessageUnknownVariant() {
        // Spec §1.3: unknown control-message variants MUST reject the entire bundle. Silently
        // skipping them would cause state divergence — Step 6's running-hash check does not catch
        // this because both sides serialize the same bytes.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);

        final var emptyControlPayload = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder().build())
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(emptyControlPayload));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    @DisplayName("rejects ConfigUpdate with mismatched protocol_version (spec §1.1)")
    void rejectsConfigUpdateProtocolVersionMismatch() {
        // Spec §1.1: both sides MUST agree on the protocol version; cross-version messaging is
        // not supported. Local ledger defaults to protocolVersion=0 in tests; peer sends 42.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);

        final var peerTimestamp = Timestamp.newBuilder().seconds(5000).nanos(42).build();
        final var mismatchedConfig = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(ClprLedgerConfiguration.newBuilder()
                                        .protocolVersion(42)
                                        .timestamp(peerTimestamp)
                                        .build())
                                .build())
                        .build())
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(mismatchedConfig));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    void reducedPeerSyncLimitRejectsTheWholeBundleBeforeCallbacksOrQueueChanges() {
        final var reduced =
                defaultTestThrottles().copyBuilder().maxSyncBytes(512 * 1024).build();
        final var control = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(
                                        createLedgerConfig().copyBuilder().throttles(reduced))))
                .build();
        assertLaterInvalidControlRejectsBeforeDispatchOrStateChanges(control);
    }

    @Test
    @DisplayName("invalid ConfigUpdate after data rejects before dispatch or state changes")
    void invalidConfigUpdateAfterDataRejectsBeforeDispatchOrStateChanges() {
        final var invalidConfig = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder()
                                .configuration(ClprLedgerConfiguration.newBuilder()
                                        .protocolVersion(42)
                                        .timestamp(CONFIG_TIMESTAMP)
                                        .build())
                                .build())
                        .build())
                .build();

        assertLaterInvalidControlRejectsBeforeDispatchOrStateChanges(invalidConfig);
    }

    @Test
    @DisplayName("unknown control after data rejects before dispatch or state changes")
    void unknownControlAfterDataRejectsBeforeDispatchOrStateChanges() {
        final var unknownControl = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder().build())
                .build();

        assertLaterInvalidControlRejectsBeforeDispatchOrStateChanges(unknownControl);
    }

    private void assertLaterInvalidControlRejectsBeforeDispatchOrStateChanges(
            @NonNull final ClprMessagePayload invalidControl) {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        channelStore.put(channelStore
                .getChannel(CHANNEL_ID)
                .copyBuilder()
                .peerThrottles(defaultTestThrottles())
                .build());
        putOutboundSlot(1, replyPayload(9));
        putConnector();
        final var originalChannel = channelStore.getChannel(CHANNEL_ID);
        final var connectorKey = new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS);
        final var originalConnector = connectorStore.getConnector(connectorKey);
        final var originalOutbound = messageQueueStore.getMessage(CHANNEL_ID, 1);
        final var messages = List.of(dataPayload(), invalidControl);
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(3)
                .sentRunningHash(runningHashOver(ZERO_HASH, messages))
                .receivedMessageId(1)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(messages)
                .newEndpointManifest(buildManifest(1, "10.0.0.1"))
                .newTrustAnchor(Bytes.wrap(new byte[] {1}))
                .newTrustAnchorId(Bytes.wrap(new byte[] {2}))
                .build();
        setupHandleContext(bundleTxn(bundle), true);

        final var exception = assertThrows(HandleException.class, () -> subject.handle(handleContext));

        assertThat(exception).has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
        assertThat(channelStore.getChannel(CHANNEL_ID)).isEqualTo(originalChannel);
        assertThat(connectorStore.getConnector(connectorKey)).isEqualTo(originalConnector);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isEqualTo(originalOutbound);
        assertThat(writableMessages.size()).isEqualTo(1L);

        exception.maybeReplay(feeChargingContext, handleContext);
        verify(feeChargingContext).charge(PAYER_ID, new Fees(0, 5_000_000L, 0), null);
    }

    @Test
    @DisplayName("rejects ConfigUpdate whose timestamp violates spec §1.1 range (nanos > 999_999_999)")
    void rejectsConfigUpdateTimestampOutOfRange() {
        // Spec §1.1: Timestamp.nanos MUST be in [0, 999_999_999]. Peer sends nanos = 1_000_000_000.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);

        final var badTimestamp =
                Timestamp.newBuilder().seconds(5000).nanos(1_000_000_000).build();
        final var configPayload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(badTimestamp))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(configPayload));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    @DisplayName("rejects ConfigUpdate whose timestamp is not strictly greater than stored (spec §1.3)")
    void rejectsConfigUpdateStaleTimestamp() {
        // Spec §1.3: the enclosed configuration's timestamp MUST be strictly greater than the
        // stored peer_config_timestamp. Seed the channel with a peerConfigTimestamp of
        // {seconds=5000, nanos=42}, then submit a ConfigUpdate with the same timestamp.
        final var storedTimestamp =
                Timestamp.newBuilder().seconds(5000).nanos(42).build();
        channelStore.put(ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .verifierContract(VERIFIER_CONTRACT)
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(1)
                .ackedMessageId(0)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .receivedRunningHash(ZERO_HASH)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerConfigTimestamp(storedTimestamp)
                .build());

        final var configPayload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(storedTimestamp))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(configPayload));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    @DisplayName("ConfigUpdate with negative timestamp seconds is rejected with CLPR_BUNDLE_VERIFICATION_FAILED")
    void configUpdateWithNegativeTimestampRejected() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var invalidTimestamp = Timestamp.newBuilder().seconds(-1).nanos(0).build();
        final var payload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(invalidTimestamp))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(payload));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @Test
    @DisplayName("ConfigUpdate with nanos > 999_999_999 is rejected with CLPR_BUNDLE_VERIFICATION_FAILED")
    void configUpdateWithNanosOutOfRangeRejected() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var invalidTimestamp =
                Timestamp.newBuilder().seconds(1000).nanos(1_000_000_000).build();
        final var payload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(invalidTimestamp))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(payload));
        setupHandleContext(bundle, true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    // ========== Slashing tests ==========

    @Test
    @DisplayName("source-side: CONNECTOR_NOT_FOUND response slashes source connector")
    void sourceSlashOnConnectorNotFound() {
        // Set up outbound data message at slot 1 (next=2, acked=0)
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);

        // Peer sends a CONNECTOR_NOT_FOUND reply targeting message 1 and acks it (peerReceivedMessageId=1)
        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        // Connector should be slashed: 100M - 10M = 90M, slashCount 0→1
        final var slashed = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(slashed).isNotNull();
        assertThat(slashed.lockedStake()).isEqualTo(90_000_000L);
        assertThat(slashed.slashCount()).isEqualTo(1);

        // Payer should be reimbursed 10M
        verify(tokenServiceApi).transferFromTo(STAKING_ACCOUNT, PAYER_ID, 10_000_000L);
    }

    @Test
    @DisplayName("source-side: CONNECTOR_UNDERFUNDED response slashes source connector")
    void sourceSlashOnConnectorUnderfunded() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 2); // slash_count=2 → penalty = 10M * 2^2 = 40M

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var slashed = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(slashed).isNotNull();
        assertThat(slashed.lockedStake()).isEqualTo(60_000_000L); // 100M - 40M
        assertThat(slashed.slashCount()).isEqualTo(3);

        verify(tokenServiceApi).transferFromTo(STAKING_ACCOUNT, PAYER_ID, 40_000_000L);
    }

    @Test
    @DisplayName("source-side: CONNECTOR_UNDERFUNDED with unbacked stake slashes state but pays no hbar")
    void sourceSlashUnbackedStakeReimbursesNothing() {
        // Reproduces the production incident: the connector carries locked_stake in state, but the
        // staking account holds no hbar backing it (a well-known connector that never posted
        // stake; 0.0.803 was never funded). Reimbursing the penalty as hbar here would credit the
        // payer with no surviving debit, yielding a non-zero net hbar change -> FAIL_INVALID. The
        // slash must still decrement locked_stake, but no hbar may be paid out.
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0); // penalty = 10M

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);
        // Override the default well-funded staking account: here it holds nothing for this connector.
        // (Applied after setupHandleContext, which installs the default funded stub.)
        given(accountStore.getAccountById(STAKING_ACCOUNT)).willReturn(null);

        subject.handle(handleContext);

        // State slash still applies: 100M - 10M = 90M, slashCount 0->1
        final var slashed = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(slashed).isNotNull();
        assertThat(slashed.lockedStake()).isEqualTo(90_000_000L);
        assertThat(slashed.slashCount()).isEqualTo(1);

        // But no hbar is moved out of the (empty) staking account.
        verify(tokenServiceApi, never()).transferFromTo(eq(STAKING_ACCOUNT), eq(PAYER_ID), anyLong());
    }

    @Test
    @DisplayName("source-side: SUCCESS response does not slash")
    void sourceNoSlashOnSuccess() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.SUCCESS);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        // Connector unchanged
        final var conn = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(conn).isNotNull();
        assertThat(conn.lockedStake()).isEqualTo(100_000_000L);
        assertThat(conn.slashCount()).isEqualTo(0);

        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
    }

    @Test
    @DisplayName("source-side: APPLICATION_ERROR response does not slash")
    void sourceNoSlashOnApplicationError() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.APPLICATION_ERROR);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var conn = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(conn).isNotNull();
        assertThat(conn.lockedStake()).isEqualTo(100_000_000L);

        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oversizedInFlightReplyUsesUnavailableHookWithAttestedOutcomeAndSlashing(final boolean pricedGas) {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);
        final var connectorKey = new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS);
        connectorStore.put(connectorStore
                .getConnector(connectorKey)
                .copyBuilder()
                .inFlightMessageCount(1)
                .build());
        final var reply = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(1)
                        .status(ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED)
                        .messageReplyData(Bytes.wrap(new byte[32])))
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);
        if (pricedGas) {
            pricedGasContext();
        }
        final var ledgerConfig = configStore.getConfiguration();
        given(configStore.getConfiguration())
                .willReturn(ledgerConfig
                        .copyBuilder()
                        .throttles(ledgerConfig.throttlesOrThrow().copyBuilder().maxMessagePayloadBytes(15))
                        .build());

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(updated.ackedMessageId()).isEqualTo(1);
        assertThat(updated.receivedMessageId()).isEqualTo(1);
        assertThat(updated.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, List.of(reply)));
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        final var connector = connectorStore.getConnector(connectorKey);
        assertThat(connector.inFlightMessageCount()).isZero();
        assertThat(connector.lockedStake()).isEqualTo(90_000_000L);
        assertThat(connector.slashCount()).isEqualTo(1);
        if (pricedGas) {
            verify(handleContext).tryToCharge(PAYER_ID, 2000L);
            verify(handleContext).refundHandlerCharge(PAYER_ID, 1800L);
            verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, 800L);
            verify(tokenServiceApi).transferFromTo(PAYER_ID, CONNECTOR_CONTRACT_ACCOUNT, 600L);

        } else {
            verify(handleContext, never()).tryToCharge(any(), anyLong());
        }

        verify(tokenServiceApi).transferFromTo(STAKING_ACCOUNT, PAYER_ID, 10_000_000L);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext).dispatch(captor.capture());
        assertThat(captor.getValue().payerId()).isEqualTo(CONNECTOR_CONTRACT_ACCOUNT);
        assertThat(captor.getValue().throttling()).isEqualTo(HandleContext.ConsensusThrottling.ON);
        final var calldata = captor.getValue().body().contractCallOrThrow().functionParameters();
        assertThat(calldata.slice(0, 4))
                .isEqualTo(Bytes.wrap(new Function("onClprResponseUnavailable(bytes32,uint64,uint8)").selector()));
        assertThat(calldata.getByte(4 + 3 * 32 - 1))
                .isEqualTo((byte) ClprMessageReplyStatus.CONNECTOR_UNDERFUNDED.protoOrdinal());
        assertThat(calldata.length()).isEqualTo(4 + 3 * 32);
    }

    @ParameterizedTest
    @CsvSource({"0,true", "-1,false"})
    void inFlightReplyHonorsSerializedLocalPayloadBoundary(final int limitOffset, final boolean fits) {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 0);
        final var reply = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(1)
                        .status(ClprMessageReplyStatus.SUCCESS)
                        .messageReplyData(Bytes.wrap(new byte[32])))
                .build();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply)), true);
        final var ledgerConfig = configStore.getConfiguration();
        given(configStore.getConfiguration())
                .willReturn(ledgerConfig
                        .copyBuilder()
                        .throttles(ledgerConfig
                                .throttlesOrThrow()
                                .copyBuilder()
                                .maxMessagePayloadBytes(ClprMessagePayload.PROTOBUF.measureRecord(reply) + limitOffset))
                        .build());

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext).dispatch(captor.capture());
        final var calldata = captor.getValue().body().contractCallOrThrow().functionParameters();
        assertThat(calldata.getByte(4 + 3 * 32 - 1)).isEqualTo((byte) ClprMessageReplyStatus.SUCCESS.protoOrdinal());
        assertThat(calldata.length()).isEqualTo(4 + (fits ? 6 : 3) * 32);
        assertThat(calldata.slice(0, 4))
                .isEqualTo(Bytes.wrap(new Function(
                                fits
                                        ? "onClprResponse(bytes32,uint64,uint8,bytes)"
                                        : "onClprResponseUnavailable(bytes32,uint64,uint8)")
                        .selector()));
        if (fits) {
            assertThat(calldata.getByte(4 + 5 * 32 - 1)).isEqualTo((byte) 32);
            assertThat(calldata.slice(4 + 5 * 32, 32)).isEqualTo(Bytes.wrap(new byte[32]));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableHookFailureIsTerminalWithoutOrdinaryCallbackFallback(final boolean throwsException) {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnector();
        final var reply = ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(1)
                        .status(ClprMessageReplyStatus.SUCCESS)
                        .messageReplyData(Bytes.wrap(new byte[32])))
                .build();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply)), true);
        given(configStore.getConfiguration())
                .willReturn(createLedgerConfig()
                        .copyBuilder()
                        .throttles(defaultTestThrottles().copyBuilder().maxMessagePayloadBytes(15))
                        .build());
        if (throwsException) {
            given(handleContext.dispatch(any(DispatchOptions.class)))
                    .willThrow(new HandleException(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED));
        } else {
            given(dispatchResult.status()).willReturn(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED);
        }

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(handleContext, times(1)).dispatch(captor.capture());
        final var callData = captor.getValue().body().contractCallOrThrow().functionParameters();
        assertThat(callData.slice(0, 4))
                .isEqualTo(Bytes.wrap(new Function("onClprResponseUnavailable(bytes32,uint64,uint8)").selector()));
        assertThat(callData.length()).isEqualTo(100);
        assertThat(callData.getByte(99)).isEqualTo((byte) ClprMessageReplyStatus.SUCCESS.protoOrdinal());
        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, List.of(reply)));
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
    }

    @Test
    @DisplayName("source-side: ban after threshold slashes removes connector")
    void sourceSlashBanRemovesConnector() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putConnectorWithStake(100_000_000L, 4); // threshold=5, so 4+1=5 → ban

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        // Connector should be removed (banned)
        final var conn = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(conn).isNull();

        // Full stake forfeited and reimbursed
        verify(tokenServiceApi).transferFromTo(STAKING_ACCOUNT, PAYER_ID, 100_000_000L);
    }

    @Test
    @DisplayName("source-side: slashing with already-removed connector is safe")
    void sourceSlashMissingConnectorIsSafe() {
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        // Don't put any connector — simulates already-banned/removed

        final var reply = replyPayloadWithStatus(1, ClprMessageReplyStatus.CONNECTOR_NOT_FOUND);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        // Should not throw
        subject.handle(handleContext);

        verify(tokenServiceApi, never()).transferFromTo(any(), any(), anyLong());
    }

    @Test
    @DisplayName(
            "given two DATA messages in flight, when a reply for one arrives, then the in-flight counter drops to 1")
    void givenTwoDataMessagesInFlight_whenReplyArrives_thenInFlightCounterIsDecremented() {
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);

        // Put connector with in-flight count = 2
        connectorStore.put(ClprConnector.newBuilder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ADDRESS)
                .connectorContract(CONNECTOR_CONTRACT_ID)
                .lockedStake(100_000_000L)
                .slashCount(0)
                .inFlightMessageCount(2)
                .build());
        final var connectorAccount = Account.newBuilder()
                .accountId(CONNECTOR_CONTRACT_ACCOUNT)
                .tinybarBalance(DEFAULT_CONNECTOR_BALANCE)
                .build();
        lenient().when(accountStore.getContractById(CONNECTOR_CONTRACT_ID)).thenReturn(connectorAccount);

        // Bundle acks message 1 with a reply
        final var reply = replyPayload(1);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(reply));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        // In-flight counter should decrease from 2 → 1
        final var updatedConnector = connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_ADDRESS));
        assertThat(updatedConnector).isNotNull();
        assertThat(updatedConnector.inFlightMessageCount()).isEqualTo(1L);
    }

    // ========== C-2: CEI ordering — connector debit before dispatch ==========

    @Test
    @DisplayName("CEI: connector is debited before dispatch — funds escrowed before app call")
    void connectorDebitedBeforeDispatch() {
        // Verify that the transfer call happens before (or independent of) the dispatch.
        // The easiest observable: if the dispatch is never called because connector is null,
        // the transfer also never happens. Conversely, if connector has sufficient balance,
        // transferFromTo is invoked.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        subject.handle(handleContext);

        // Transfer was called — debit happened during processing
        verify(tokenServiceApi).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE);
    }

    @Test
    @DisplayName("CEI: dispatch exception does not prevent debit — charge was already applied")
    void dispatchExceptionAfterDebitDoesNotRevertCharge() {
        // When dispatch throws, the debit has already occurred.
        // The prior behavior would do: validate balance → dispatch (throws) → charge fails.
        // New behavior: charge first → dispatch (throws) → charge already done, no transfer attempt.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);
        putConnector();

        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED));

        subject.handle(handleContext);

        // Transfer still called — debit is pre-dispatch (no second transfer after exception)
        verify(tokenServiceApi, times(1)).transferFromTo(CONNECTOR_CONTRACT_ACCOUNT, PAYER_ID, WORST_CASE_CHARGE);
        // Reply is APPLICATION_ERROR
        final var response = messageQueueStore.getMessage(CHANNEL_ID, 0);
        assertThat(response.payload().messageReplyOrThrow().status())
                .isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR);
    }

    // ========== C?-9: M1 → C2 → M3 config ordering ==========

    @Test
    @DisplayName("C2 config update applies before M3 — subsequent messages see updated peerConfigTimestamp")
    void configUpdateAppliesBeforeSubsequentMessages() {
        // Bundle: [M1(data), C2(configUpdate), M3(data)]
        // C2 carries a new peer config timestamp. After processing, the channel should
        // store the timestamp from C2, not the old one.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();

        final var newTimestamp = Timestamp.newBuilder().seconds(9999).nanos(0).build();
        final var configPayload = ClprMessagePayload.newBuilder()
                .control(buildControlMessage(newTimestamp))
                .build();

        final var bundle = buildBundle(
                ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), configPayload, dataPayload()));
        setupHandleContext(bundle, true);
        final var callbackConfigTimestamps = new java.util.ArrayList<Timestamp>();
        given(handleContext.dispatch(any(DispatchOptions.class))).willAnswer(ignored -> {
            callbackConfigTimestamps.add(channelStore.getChannel(CHANNEL_ID).peerConfigTimestamp());
            return dispatchResult;
        });

        subject.handle(handleContext);

        assertThat(callbackConfigTimestamps.get(1)).isEqualTo(newTimestamp);
        // After the bundle, peerConfigTimestamp must reflect C2's timestamp
        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.peerConfigTimestamp()).isEqualTo(newTimestamp);
        // All three messages processed
        assertThat(updated.receivedMessageId()).isEqualTo(3L);
    }

    // ========== C?-10: Cross-bundle response ordering ==========

    @Test
    @DisplayName("bundle acking DATA #1+#2 with out-of-order replies transitions to PAUSED")
    void crossBundleOutOfOrderReplyPausesChannel() {
        // Bundle acks DATA #1 and #2 (peerReceivedMessageId=2) but provides replies in wrong
        // order (#2 first, then #1). The prescan expects reply for #1 before reply for #2.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        // Channel: nextMessageId=3, ackedMessageId=0 (nothing acked yet)
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);

        // Bundle acks both DATA messages (peerReceivedMessageId=2) with replies in WRONG order
        final var bundle =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(replyPayload(2), replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        // Prescan detects reply #2 before reply #1 → channel PAUSED
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.PAUSED);
        // Neither DATA message deleted (prescan exits before mutation pass)
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
    }

    @Test
    @DisplayName("bundle acking DATA #1+#2 with in-order replies succeeds and channel stays ACTIVE")
    void crossBundleInOrderRepliesSucceed() {
        // Bundle acks DATA #1 and #2 (peerReceivedMessageId=2) with replies in correct order.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        // Channel: nextMessageId=3, ackedMessageId=0 (nothing acked yet)
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);

        // Bundle acks both DATA messages with in-order replies: #1 then #2
        final var replies = List.of(replyPayload(1), replyPayload(2));
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, replies);
        // Replies are exempt from the Data-message payload ceiling.
        replies.forEach(reply ->
                assertThat(ClprMessagePayload.PROTOBUF.toBytes(reply).length()).isGreaterThan(1));
        setupHandleContext(bundle, true, 1000, 1, 1_048_576L);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
        // Both DATA messages removed from queue after their replies are processed
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
    }

    // ========== Step 5a peer-state mirror (spec §4.2 step 5a) ==========

    @Test
    @DisplayName("PAUSED + peer CLOSING + in-order reply → channel transitions to CLOSING")
    void pausedChannelPeerClosingTransitionsToClosing() {
        // Source is PAUSED (e.g. from an earlier ordering violation). Peer admin closes the
        // channel; peer's next bundle ships state=CLOSING along with a correctly-ordered
        // reply that lets us advance our ack. Spec §4.2 step 5a says ACTIVE or PAUSED →
        // CLOSING. Channel has two outbound DATA messages so peer's ack of #1 leaves
        // #2 un-acked — outboundDrained stays false so we don't transition past CLOSING.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.PAUSED, 3, 0, ZERO_HASH);

        final var bundle = buildBundle(ClprChannelStatus.CLOSING, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
        assertThat(updated.ackedMessageId()).isEqualTo(1L);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        // Slot 2 still in queue (un-acked) — keeps drain check from firing
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
    }

    @Test
    @DisplayName("PAUSED + peer DRAINED + in-order reply → channel transitions to CLOSING")
    void pausedChannelPeerDrainedTransitionsToClosing() {
        // Same drain-close handshake but peer is further along (DRAINED). Source still mirrors
        // to CLOSING per spec §4.2 step 5a. Same two-slot trick to keep outboundDrained false.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.PAUSED, 3, 0, ZERO_HASH);

        final var bundle = buildBundle(ClprChannelStatus.DRAINED, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
        assertThat(updated.ackedMessageId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("ACTIVE + peer CLOSING transitions to CLOSING")
    void activeChannelPeerClosingStillTransitionsToClosing() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);

        final var bundle = buildBundle(ClprChannelStatus.CLOSING, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
    }

    @Test
    @DisplayName("CLOSED peer state on ACTIVE local channel triggers CLOSING transition (Step 5a)")
    void closedPeerStateTriggersClosingTransition() {
        // local=ACTIVE, peer=CLOSED — close-notification bundle arriving at an otherwise active conn.
        // Put two outbound messages; peer acks only #1, so #2 remains un-acked — keeps outboundDrained false
        // so we stay in CLOSING without cascading to CLOSED.
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        final var bundle = buildBundle(ClprChannelStatus.CLOSED, 0, 1, ZERO_HASH, List.of(replyPayload(1)));
        setupHandleContext(bundle, true);

        subject.handle(handleContext);

        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.CLOSING);
        assertThat(updated.ackedMessageId()).isEqualTo(1L);
        // Slot 2 still in queue (un-acked) — keeps drain check from firing
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
    }

    // ========== C?-11: Per-message decode failure fails the whole bundle ==========

    @Test
    @DisplayName("runtime exception during per-message dispatch fails the bundle without a partial write")
    void runtimeExceptionInDispatchLoopFailsBundleWithoutPartialWrite() {
        // Simulate a RuntimeException thrown inside the per-message dispatch loop by making
        // the tokenServiceApi.transferFromTo throw unexpectedly on the first call.
        // The handler fails with CLPR_BUNDLE_DECODE_FAILED, and the dispatcher rolls back every change
        // the bundle made, so the handler must not write a paused or partially advanced channel.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();

        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true);

        // Cause a RuntimeException inside the dispatch loop (pre-dispatch transfer throws).
        // transferFromTo is void, so use doThrow rather than given(...).willThrow().
        org.mockito.Mockito.doThrow(new RuntimeException("simulated decode/state corruption"))
                .when(tokenServiceApi)
                .transferFromTo(any(), any(), anyLong());

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_DECODE_FAILED));

        final var after = channelStore.getChannel(CHANNEL_ID);
        assertThat(after.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(after.receivedMessageId()).isZero();
        assertThat(after.receivedRunningHash()).isEqualTo(ZERO_HASH);
    }

    @Test
    @DisplayName("runtime exception stops processing remaining messages in bundle")
    void runtimeExceptionStopsRemainingMessages() {
        // Two data messages in bundle; the first triggers a RuntimeException.
        // The bundle fails at once: the second message is not processed and nothing is recorded as received.
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();

        final var bundle =
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload(), dataPayload()));
        setupHandleContext(bundle, true);

        // transferFromTo is void, so use doThrow rather than given(...).willThrow().
        org.mockito.Mockito.doThrow(new RuntimeException("simulated decode/state corruption"))
                .when(tokenServiceApi)
                .transferFromTo(any(), any(), anyLong());

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_DECODE_FAILED));

        // No reply messages enqueued for either message (stopped at first exception)
        // dispatch was called at most once (for the first message before the exception)
        final var after = channelStore.getChannel(CHANNEL_ID);
        assertThat(after.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(after.receivedMessageId()).isZero();
    }

    // ========== Section 7 / bundle-level limit tests ==========

    /**
     * Spec 3.10.1: a bundle with more new messages than max_messages_per_bundle is not rejected. A peer that has not
     * yet received a lowered limit can send one, so the first max_messages_per_bundle new messages are handled and the
     * rest are left for a later bundle.
     */
    @Test
    @DisplayName("3.10.1 — bundle exceeding max_messages_per_bundle handles that many messages and leaves the rest")
    void spec3_10_1_maxMessagesPerBundleExceeded() {
        // Config allows max 2 messages; bundle has 3.
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        final var messages = List.of(dataPayload(), dataPayload(), dataPayload());
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, messages), true, 2, 65536, 1_048_576L);

        subject.handle(handleContext);

        final var afterPrefix = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterPrefix.receivedMessageId()).isEqualTo(2L);
        assertThat(afterPrefix.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, messages.subList(0, 2)));
        assertThat(afterPrefix.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));

        // The peer's next bundle proves the same messages; only the third is new, and it is delivered
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, messages), true, 2, 65536, 1_048_576L);
        subject.handle(handleContext);

        final var afterRetry = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterRetry.receivedMessageId()).isEqualTo(3L);
        assertThat(afterRetry.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, messages));
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3).payloadOrThrow()).isEqualTo(replyPayload(3));
        verify(handleContext, times(3)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void replyPastMaxMessagesPerBundleKeepsItsDataSlotUnacknowledged() {
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putOutboundSlot(1, replyPayload(9));
        putOutboundDataMessage(2);
        putConnector();
        // The peer received both slots and replies to DATA 2 after a DATA of its own, but we allow one message
        final var messages = List.of(dataPayload(), replyPayload(2));
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, messages), true, 1, 65536, 1_048_576L);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        // The one-way slot before the unanswered DATA is acknowledged and deleted; the DATA slot is not
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
        verify(handleContext).dispatch(any(DispatchOptions.class));

        // The next bundle delivers the reply and acknowledges the DATA slot
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, messages), true, 1, 65536, 1_048_576L);
        subject.handle(handleContext);

        final var afterRetry = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterRetry.receivedMessageId()).isEqualTo(2);
        assertThat(afterRetry.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));
    }

    /**
     * After an upgrade lowers max_messages_per_bundle, a peer that still has the old limit sends an oversize bundle.
     * Handling it must enqueue our config update with the lower limit, because that update is what makes the peer
     * shrink its later bundles and ends the backlog.
     */
    @Test
    void oversizeBundleOnStaleChannelEnqueuesConfigUpdateWithLowerLimit() {
        putChannelWithConfigTimestamp(ClprChannelStatus.ACTIVE, 1, 0, 0, ZERO_HASH, ZERO_TIMESTAMP);
        putConnector();
        final var messages = List.of(dataPayload(), dataPayload(), dataPayload());
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, messages), true, 2, 65536, 1_048_576L);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(2L);
        assertThat(channel.lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
        final var configUpdate = messageQueueStore.getMessage(CHANNEL_ID, 1);
        assertThat(configUpdate).isNotNull();
        final var configuration = configUpdate
                .payloadOrThrow()
                .controlOrThrow()
                .configUpdateOrThrow()
                .configurationOrThrow();
        assertThat(configuration.timestamp()).isEqualTo(CONFIG_TIMESTAMP);
        assertThat(configuration.throttlesOrThrow().maxMessagesPerBundle()).isEqualTo(2);
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));
    }

    /**
     * Spec 3.10.2: bundle whose serialized size exceeds max_sync_bytes is rejected.
     * Channel state must not advance on rejection.
     */
    @Test
    @DisplayName("3.10.2 — bundle payload exceeding max_sync_bytes is rejected with CLPR_PAYLOAD_TOO_LARGE")
    void spec3_10_2_maxSyncBytesExceeded() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        // Build a bundle with a large payload, then set max_sync_bytes to 1 byte to force rejection.
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
        setupHandleContext(bundle, true, 1000, 65536, 1L /* max_sync_bytes = 1 forces rejection */);

        final var exception = assertThrows(HandleException.class, () -> subject.handle(handleContext));
        assertThat(exception).has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        exception.maybeReplay(feeChargingContext, handleContext);
        verify(feeChargingContext).charge(PAYER_ID, new Fees(0, 5_000_000L, 0), null);
        verify(feeChargingContext, never()).charge(eq(ENDPOINT_ACCOUNT), any(Fees.class), any());

        // Channel state must not advance
        final var conn = channelStore.getChannel(CHANNEL_ID);
        assertThat(conn.receivedMessageId()).isEqualTo(0L);
        assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    /**
     * Spec 3.5.4: a Data message whose payload exceeds max_message_payload_bytes causes the
     * entire bundle to be rejected. Channel state must not advance.
     */
    @Test
    @DisplayName(
            "3.5.4 — individual message exceeding max_message_payload_bytes rejects bundle with CLPR_PAYLOAD_TOO_LARGE")
    void spec3_5_4_perMessagePayloadSizeExceeded() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        // Build a payload whose message_data is 10 bytes; limit is 5 bytes.
        final var oversizedPayload = ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(CONNECTOR_ADDRESS)
                        .targetApplication(TARGET_APP)
                        .sender(SENDER)
                        .messageData(Bytes.wrap(new byte[10]))
                        .build())
                .build();
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(oversizedPayload));
        setupHandleContext(bundle, true, 1000, 5 /* max_message_payload_bytes = 5 */, 1_048_576L);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        // Channel state must not advance
        final var conn = channelStore.getChannel(CHANNEL_ID);
        assertThat(conn.receivedMessageId()).isEqualTo(0L);
        assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    @ParameterizedTest
    @CsvSource({
        "targetApplication, 0",
        "targetApplication, 1",
        "sender, 0",
        "sender, 1",
        "connectorId, 0",
        "connectorId, 1"
    })
    @DisplayName("message metadata counts toward the serialized payload limit even with empty or small data")
    void oversizedMessageMetadataRejectsBundle(final String field, final int dataBytes) {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var oversized = Bytes.wrap(new byte[128]);
        final var message = ClprMessage.newBuilder()
                .connectorId(CONNECTOR_ADDRESS)
                .targetApplication(TARGET_APP)
                .sender(SENDER)
                .messageData(Bytes.wrap(new byte[dataBytes]));
        switch (field) {
            case "targetApplication" -> message.targetApplication(oversized);
            case "sender" -> message.sender(oversized);
            case "connectorId" -> message.connectorId(oversized);
            default -> throw new IllegalArgumentException(field);
        }
        final var payload =
                ClprMessagePayload.newBuilder().message(message.build()).build();
        assertThat(payload.messageOrThrow().messageData().length()).isLessThan(64);
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(payload).length()).isGreaterThan(64);
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(payload));
        setupHandleContext(bundle, true, 1000, 64, 1_048_576L);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isZero();
        assertThat(channelStore.getChannel(CHANNEL_ID).status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 0)).isNull();
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("a Data message exactly at the serialized payload limit is accepted")
    void exactSerializedPayloadBoundaryIsAccepted() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        putConnector();
        final var payload = dataPayload();
        final int serializedSize =
                Math.toIntExact(ClprMessagePayload.PROTOBUF.toBytes(payload).length());
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(payload));
        setupHandleContext(bundle, true, 1000, serializedSize, 1_048_576L);

        subject.handle(handleContext);

        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isEqualTo(1);
        assertThat(messageQueueStore
                        .getMessage(CHANNEL_ID, 0)
                        .payload()
                        .messageReplyOrThrow()
                        .status())
                .isEqualTo(ClprMessageReplyStatus.SUCCESS);
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    @DisplayName("a Data message one serialized byte over the payload limit is rejected")
    void serializedPayloadBoundaryMinusOneIsRejected() {
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
        final var payload = dataPayload();
        final int serializedSize =
                Math.toIntExact(ClprMessagePayload.PROTOBUF.toBytes(payload).length());
        final var bundle = buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(payload));
        setupHandleContext(bundle, true, 1000, serializedSize - 1, 1_048_576L);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        assertThat(channelStore.getChannel(CHANNEL_ID).receivedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 0)).isNull();
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    /**
     * Spec 5.2.6: bundle whose metadata claims more message IDs than messages present
     * (i.e., non-contiguous / gap) is rejected. Channel state must not advance.
     */
    @Test
    @DisplayName(
            "5.2.6 — bundle with non-contiguous message IDs (gap in sequence) is rejected with CLPR_BUNDLE_VERIFICATION_FAILED")
    void spec5_2_6_nonContiguousMessageIds() {
        // Channel has receivedMessageId=0, so expects IDs 1, 2, 3 for a 3-message bundle.
        // We build metadata claiming nextMessageId=5 (IDs 1..4, count=4) but only supply 3
        // messages — creating a gap (simulating IDs 1, 2, 4 with 3 missing).
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);

        final var msgs = List.of(dataPayload(), dataPayload(), dataPayload());
        var hash = ZERO_HASH;
        for (final var m : msgs) {
            hash = ClprHashUtils.computeRunningHash(hash, m);
        }
        // nextMessageId=5 implies 4 messages expected (5-1=4), but we only provide 3 → gap detected
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(5L)
                .sentRunningHash(hash)
                .receivedMessageId(0L)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var bundleContent =
                ClprBundleContent.newBuilder().metadata(metadata).messages(msgs).build();
        setupHandleContext(bundleTxn(bundleContent), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));

        // Channel state must not advance
        final var conn = channelStore.getChannel(CHANNEL_ID);
        assertThat(conn.receivedMessageId()).isEqualTo(0L);
        assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
    }

    @Test
    @DisplayName("a peer-reported endpoint_manifest_version is accepted and the bundle is handled cleanly")
    void peerEndpointManifestVersionAccepted() {
        // Spec §4.5: metadata.endpoint_manifest_version carries the sender's cache of THIS ledger's
        // manifest version. The handler records it via the lifecycle SPI (node-local, in-memory) and
        // the observable channel contract is unchanged: the bundle is handled normally and this
        // ledger's own cache of the PEER's manifest is untouched (the bundle carries no
        // new_endpoint_manifest to apply via Step 1b).
        putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);

        final var msg = dataPayload();
        final var runningHash = ClprHashUtils.computeRunningHash(ZERO_HASH, msg);
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(2L)
                .sentRunningHash(runningHash)
                .receivedMessageId(0L)
                .status(ClprChannelStatus.ACTIVE)
                .endpointManifestVersion(42L)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(List.of(msg))
                .build();
        setupHandleContextWithFlags(bundleTxn(bundle), true);
        putConnector();

        subject.handle(handleContext);

        // Bundle processed normally; channel advanced.
        final var updated = channelStore.getChannel(CHANNEL_ID);
        assertThat(updated).isNotNull();
        assertThat(updated.receivedMessageId()).isEqualTo(1L);
        // No new_endpoint_manifest in the bundle → Step 1b is a no-op; our cache stays at 0.
        assertThat(updated.endpointManifestVersion()).isEqualTo(0L);
        verify(channelLifecycle).recordPeerObservedManifestVersion(CHANNEL_ID, 42L);
    }

    // ========== Verifier outcomes ==========

    /**
     * Tests that require controlling what the {@link ClprVerifier} returns or throws.
     * Each test overrides the factory stub set in the outer {@code setUp()} with a Mockito
     * mock so individual tests can configure any verifier outcome without touching the
     * pass-through verifier used by the rest of the suite.
     */
    @Nested
    @DisplayName("Verifier outcomes")
    class VerifierOutcomes {

        @Mock
        private ClprVerifier mockVerifier;

        @BeforeEach
        void overrideVerifier() {
            lenient().when(verifierFactory.getVerifier(any())).thenReturn(mockVerifier);
        }

        @Test
        void internalFailureBeforeEvmWorkKeepsItsOriginalExceptionAndDoesNotChargeGas() {
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);
            final var failure = new IllegalStateException("Before verifier execution");
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willThrow(failure);

            assertThatThrownBy(() -> subject.handle(handleContext)).isSameAs(failure);

            verify(handleContext, never()).tryToCharge(any(), anyLong());
            verify(handleContext, never()).refundHandlerCharge(any(), anyLong());
        }

        @Test
        @DisplayName("verifyBundle() reverts — bundle rejected, channel state unchanged")
        void verifyBundleRevertsRejectsBundle() {
            putChannel(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH);
            putConnector();
            given(mockVerifier.verifyBundle(any(), any(), any(), any()))
                    .willThrow(new HandleException(CLPR_BUNDLE_VERIFICATION_FAILED));

            setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);

            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOf(HandleException.class)
                    .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));

            final var conn = channelStore.getChannel(CHANNEL_ID);
            assertThat(conn.receivedMessageId()).isEqualTo(0L);
            assertThat(conn.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        }

        @Test
        @DisplayName("metadata-free trust-update-only result installs anchor and returns")
        void metadataFreeTrustUpdateOnlyResultInstallsAnchor() {
            final var newTrustAnchor = Bytes.wrap(new byte[] {1, 2, 3, 4});
            final var newTrustAnchorId = Bytes.wrap(new byte[] {5, 6, 7, 8});
            final var trustOnlyContent = ClprBundleContent.newBuilder()
                    .newTrustAnchor(newTrustAnchor)
                    .newTrustAnchorId(newTrustAnchorId)
                    .build();
            putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
            setupHandleContext(validSingleDataBundle(), true);
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willReturn(trustOnlyContent);

            subject.handle(handleContext);

            final var updated = channelStore.getChannel(CHANNEL_ID);
            assertThat(updated.trustAnchor()).isEqualTo(newTrustAnchor);
            assertThat(updated.trustAnchorId()).isEqualTo(newTrustAnchorId);
            assertThat(updated.nextMessageId()).isEqualTo(1L);
            assertThat(updated.receivedMessageId()).isZero();
            verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        }

        @Test
        void anchorUpdatePreservesDataEnqueuedByVerifier() {
            putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
            setupHandleContext(validSingleDataBundle(), true);
            final var anchorUpdate = ClprBundleContent.newBuilder()
                    .newTrustAnchor(Bytes.wrap(new byte[] {1}))
                    .newTrustAnchorId(Bytes.wrap(new byte[] {2}))
                    .build();
            final var sentHash = ClprHashUtils.computeRunningHash(ZERO_HASH, dataPayload());
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willAnswer(ignored -> {
                messageQueueStore.put(
                        CHANNEL_ID,
                        1,
                        ClprMessageValue.newBuilder()
                                .payload(dataPayload())
                                .runningHashAfterProcessing(sentHash)
                                .build());
                channelStore.put(channelStore
                        .getChannel(CHANNEL_ID)
                        .copyBuilder()
                        .nextMessageId(2)
                        .sentRunningHash(sentHash)
                        .build());
                return anchorUpdate;
            });

            subject.handle(handleContext);

            final var channel = channelStore.getChannel(CHANNEL_ID);
            assertThat(channel.trustAnchor()).isEqualTo(anchorUpdate.newTrustAnchor());
            assertThat(channel.nextMessageId()).isEqualTo(2);
            assertThat(channel.sentRunningHash()).isEqualTo(sentHash);
        }

        @Test
        @DisplayName("metadata-free manifest-only recovery replaces the peer manifest and returns (spec §8.1.4)")
        void metadataFreeManifestOnlyRecoveryReplacesManifest() {
            final var newManifest = ClprEndpointManifest.newBuilder()
                    .version(5L)
                    .serviceAddress(Bytes.wrap(new byte[] {9, 8, 7}))
                    .build();
            // Manifest-only recovery: no metadata, no messages, no trust anchor — only the manifest advance.
            final var manifestOnlyContent = ClprBundleContent.newBuilder()
                    .newEndpointManifest(newManifest)
                    .build();
            putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 1L);
            setupHandleContextWithFlags(validSingleDataBundle(), true);
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willReturn(manifestOnlyContent);

            subject.handle(handleContext);

            final var updated = channelStore.getChannel(CHANNEL_ID);
            assertThat(updated.endpointManifestVersion()).isEqualTo(5L);
            assertThat(updated.endpointManifestOrThrow()).isEqualTo(newManifest);
            // Queue state untouched; no application dispatch (no messages).
            assertThat(updated.nextMessageId()).isEqualTo(1L);
            assertThat(updated.receivedMessageId()).isZero();
            verify(handleContext, never()).dispatch(any(DispatchOptions.class));
        }

        @Test
        @DisplayName("metadata-free manifest-only recovery with a stale manifest is rejected (no progress)")
        void metadataFreeManifestOnlyStaleIsRejected() {
            final var staleManifest = ClprEndpointManifest.newBuilder()
                    .version(3L)
                    .serviceAddress(Bytes.wrap(new byte[] {9, 8, 7}))
                    .build();
            final var manifestOnlyContent = ClprBundleContent.newBuilder()
                    .newEndpointManifest(staleManifest)
                    .build();
            putChannelWithManifestVersion(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH, 5L);
            setupHandleContextWithFlags(validSingleDataBundle(), true);
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willReturn(manifestOnlyContent);

            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOf(HandleException.class)
                    .has(responseCode(CLPR_NO_PROGRESS));
        }

        @Test
        @DisplayName("metadata-free verifier result without anchor is rejected")
        void metadataFreeResultWithoutAnchorIsRejected() {
            putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
            setupHandleContext(validSingleDataBundle(), true);
            given(mockVerifier.verifyBundle(any(), any(), any(), any())).willReturn(ClprBundleContent.DEFAULT);

            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOf(HandleException.class)
                    .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        }

        @Test
        @DisplayName("oversized wire payload is rejected before verifier invocation")
        void oversizedPayloadIsRejectedBeforeVerifierInvocation() {
            putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
            setupHandleContext(validSingleDataBundle(), true, 100, 65_536, 1L);

            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOf(HandleException.class)
                    .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
            verify(mockVerifier, never()).verifyBundle(any(), any(), any(), any());
        }
    }

    @Test
    void stopsBeforeMessageWithoutEnoughChildRecordsAndResumesFromIt() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        // The records left before dispatch fit three callbacks, but when their turns come, the second message still
        // has a standalone contract call's records and the third does not
        given(applicationStack.childRecordCapacity())
                .willReturn(3 * MESSAGE_CHILD_RECORDS, MESSAGE_CHILD_RECORDS, MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        final var afterPrefix = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterPrefix.receivedMessageId()).isEqualTo(2);
        assertThat(afterPrefix.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound.subList(0, 2)));
        assertThat(afterPrefix.nextMessageId()).isEqualTo(3);
        assertThat(writableMessages.size()).isEqualTo(2);
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));

        // The next bundle proves the same messages; only the third is new, and it is delivered, not failed
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        subject.handle(handleContext);

        final var afterRetry = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterRetry.receivedMessageId()).isEqualTo(3);
        assertThat(afterRetry.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound));
        assertThat(afterRetry.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 3).payloadOrThrow()).isEqualTo(replyPayload(3));
        verify(handleContext, times(3)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void handlesFirstMessageEvenWithoutEnoughChildRecords() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        given(applicationStack.childRecordCapacity()).willReturn(0);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound.subList(0, 1)));
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    void controlMessageDoesNotWaitForChildRecords() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        final var peerConfig = createLedgerConfig();
        final var control = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(ClprConfigUpdate.newBuilder().configuration(peerConfig)))
                .build();
        final var inbound = List.of(dataPayload(), control);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        lenient().when(applicationStack.childRecordCapacity()).thenReturn(0);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(2);
        assertThat(channel.peerThrottles()).isEqualTo(peerConfig.throttles());
    }

    @Test
    void replyLeftForLaterBundleKeepsItsDataSlotUnacknowledged() {
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putOutboundSlot(1, replyPayload(9));
        putOutboundDataMessage(2);
        putConnector();
        // The peer received both slots and replies to DATA 2 after a DATA of its own
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(dataPayload(), replyPayload(2))), true);
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        // The one-way slot before the unanswered DATA is acknowledged and deleted; the DATA slot is not
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();
        verify(handleContext).dispatch(any(DispatchOptions.class));

        // The next bundle delivers the reply and acknowledges the DATA slot
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(dataPayload(), replyPayload(2))), true);
        subject.handle(handleContext);

        final var afterRetry = channelStore.getChannel(CHANNEL_ID);
        assertThat(afterRetry.receivedMessageId()).isEqualTo(2);
        assertThat(afterRetry.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
        verify(handleContext, times(2)).dispatch(any(DispatchOptions.class));
    }

    @Test
    void depthOverTheLimitAfterLeavingAFreeingReplyRecoversWhenTheReplyIsHandled() {
        // The queue is full at max_queue_depth 2: a DATA slot awaiting its reply, then three one-way replies
        putOutboundDataMessage(1);
        putOutboundSlot(2, replyPayload(7));
        putOutboundSlot(3, replyPayload(8));
        putOutboundSlot(4, replyPayload(9));
        putChannel(ClprChannelStatus.ACTIVE, 5, 0, ZERO_HASH);
        putConnector();
        // The peer received every slot, and sends a DATA message before the reply that frees the queue
        final var inbound = List.of(dataPayload(), replyPayload(1));
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 4, ZERO_HASH, inbound), true);
        setQueueDepth(2);
        // The records fit one callback, so the reply is left for the next bundle
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        final var stopped = channelStore.getChannel(CHANNEL_ID);
        assertThat(stopped.receivedMessageId()).isEqualTo(1);
        assertThat(stopped.ackedMessageId()).isZero();
        // Dispatch checked depth with the reply's acknowledgement, so the stored depth exceeds 2 * max_queue_depth,
        // by no more than the four slots the reply would have acknowledged
        assertThat(stopped.nextMessageId() - stopped.ackedMessageId() - 1)
                .isGreaterThan(4)
                .isLessThanOrEqualTo(4 + 4);

        // The next bundle resumes at the reply, which acknowledges those slots
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 4, ZERO_HASH, inbound), true);
        setQueueDepth(2);

        subject.handle(handleContext);

        final var resumed = channelStore.getChannel(CHANNEL_ID);
        assertThat(resumed.receivedMessageId()).isEqualTo(2);
        assertThat(resumed.ackedMessageId()).isEqualTo(4);
        assertThat(resumed.nextMessageId() - resumed.ackedMessageId() - 1).isLessThanOrEqualTo(4);
    }

    @Test
    void oneWaySlotAboveTheLoweredAckSurvivesAnEarlyStopAndIsDeletedOnResume() {
        putOutboundDataMessage(1);
        putOutboundSlot(2, replyPayload(9));
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), replyPayload(1));
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        // The records fit one callback, so the reply to DATA 1 is left for the next bundle
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        // The acknowledgement stops before DATA 1, so the one-way reply in slot 2 is not deleted yet
        final var first = channelStore.getChannel(CHANNEL_ID);
        assertThat(first.receivedMessageId()).isEqualTo(1);
        assertThat(first.ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNotNull();

        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        subject.handle(handleContext);

        final var resumed = channelStore.getChannel(CHANNEL_ID);
        assertThat(resumed.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(resumed.receivedMessageId()).isEqualTo(2);
        assertThat(resumed.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
    }

    @Test
    void ackStopsBeforeTheFirstOfTwoUnhandledRepliesAndResumes() {
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), replyPayload(1), replyPayload(2));
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        // Both replies are left for the next bundle, so the acknowledgement stops before the first unanswered DATA
        final var first = channelStore.getChannel(CHANNEL_ID);
        assertThat(first.receivedMessageId()).isEqualTo(1);
        assertThat(first.ackedMessageId()).isZero();

        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, inbound), true);
        subject.handle(handleContext);

        // The resumed bundle answers both DATA slots in order, with no ordering violation
        final var resumed = channelStore.getChannel(CHANNEL_ID);
        assertThat(resumed.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(resumed.receivedMessageId()).isEqualTo(3);
        assertThat(resumed.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
    }

    @Test
    void closingChannelWithAnUnhandledReplyStaysClosing() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.CLOSING, 2, 0, ZERO_HASH);
        putConnector();
        final var inbound = List.of(dataPayload(), replyPayload(1));
        setupHandleContext(buildBundle(ClprChannelStatus.CLOSING, 0, 1, ZERO_HASH, inbound), true);
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        // DATA 1 is still unacknowledged, so the drain check does not move the channel past CLOSING
        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        assertThat(channel.ackedMessageId()).isZero();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNotNull();
        assertThat(channel.status()).isEqualTo(ClprChannelStatus.CLOSING);
    }

    @Test
    void drainedChannelDoesNotCloseWhenItsBundleStoppedEarly() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.DRAINED, 2, 0, ZERO_HASH);
        putConnector();
        // The peer answers our only DATA message, which drains our queue, then sends a DATA message of its own
        final var inbound = List.of(replyPayload(1), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.DRAINED, 0, 1, ZERO_HASH, inbound), true);
        given(applicationStack.childRecordCapacity()).willReturn(MESSAGE_CHILD_RECORDS - 1);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.ackedMessageId()).isEqualTo(1);
        assertThat(channel.nextMessageId()).isEqualTo(2);
        assertThat(channel.receivedMessageId()).isEqualTo(1);
        // Closing now would strand the DATA message left for a later bundle
        assertThat(channel.status()).isEqualTo(ClprChannelStatus.DRAINED);
        verify(handleContext).dispatch(any(DispatchOptions.class));
    }

    @Test
    void dataMessageWithoutCallbackDoesNotWaitForChildRecords() {
        // No connector, so each DATA message gets a CONNECTOR_NOT_FOUND reply and no callback
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        final var inbound = List.of(dataPayload(), dataPayload());
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, inbound), true);
        lenient().when(applicationStack.childRecordCapacity()).thenReturn(0);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(2);
        assertThat(channel.receivedRunningHash()).isEqualTo(runningHashOver(ZERO_HASH, inbound));
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(2, ClprMessageReplyStatus.CONNECTOR_NOT_FOUND));
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void replyWithoutCallbackDoesNotWaitForChildRecords() {
        // No connector, so neither reply dispatches a response callback
        putOutboundDataMessage(1);
        putOutboundDataMessage(2);
        putChannel(ClprChannelStatus.ACTIVE, 3, 0, ZERO_HASH);
        setupHandleContext(
                buildBundle(ClprChannelStatus.ACTIVE, 0, 2, ZERO_HASH, List.of(replyPayload(1), replyPayload(2))),
                true);
        lenient().when(applicationStack.childRecordCapacity()).thenReturn(0);

        subject.handle(handleContext);

        final var channel = channelStore.getChannel(CHANNEL_ID);
        assertThat(channel.receivedMessageId()).isEqualTo(2);
        assertThat(channel.ackedMessageId()).isEqualTo(2);
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1)).isNull();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 2)).isNull();
        verify(handleContext, never()).dispatch(any(DispatchOptions.class));
    }

    @Test
    void applicationCallbackCanCreateOnlyAStandaloneContractCallsRecords() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);

        subject.handle(handleContext);

        final var order = inOrder(applicationStack, handleContext);
        order.verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        order.verify(handleContext).dispatch(any(DispatchOptions.class));
        order.verify(applicationStack).commit();
        verify(applicationStack, never()).rollback();
    }

    @Test
    void failedApplicationDispatchRollsBackItsSavepoint() {
        putChannel(ClprChannelStatus.ACTIVE, 1, 0, ZERO_HASH);
        putConnector();
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload())), true);
        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.MAX_CHILD_RECORDS_EXCEEDED));

        subject.handle(handleContext);

        verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        verify(applicationStack).rollback();
        verify(applicationStack, never()).commit();
        assertThat(messageQueueStore.getMessage(CHANNEL_ID, 1).payloadOrThrow())
                .isEqualTo(replyPayloadWithStatus(1, ClprMessageReplyStatus.APPLICATION_ERROR));
    }

    @Test
    void responseCallbackCanCreateOnlyAStandaloneContractCallsRecords() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1))), true);
        putConnector();

        subject.handle(handleContext);

        final var order = inOrder(applicationStack, handleContext);
        order.verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        order.verify(handleContext).dispatch(any(DispatchOptions.class));
        order.verify(applicationStack).commit();
    }

    @Test
    void failedResponseCallbackRollsBackItsSavepoint() {
        putOutboundDataMessage(1);
        putChannel(ClprChannelStatus.ACTIVE, 2, 0, ZERO_HASH);
        setupHandleContext(buildBundle(ClprChannelStatus.ACTIVE, 0, 1, ZERO_HASH, List.of(replyPayload(1))), true);
        putConnector();
        given(handleContext.dispatch(any(DispatchOptions.class)))
                .willThrow(new HandleException(ResponseCodeEnum.MAX_CHILD_RECORDS_EXCEEDED));

        subject.handle(handleContext);

        verify(applicationStack).createSavepoint(MESSAGE_CHILD_RECORDS);
        verify(applicationStack).rollback();
        verify(applicationStack, never()).commit();
        assertThat(channelStore.getChannel(CHANNEL_ID).ackedMessageId()).isEqualTo(1);
    }

    // ========== Helper methods ==========

    private void putOutboundDataMessage(final long messageId) {
        messageQueueStore.put(
                CHANNEL_ID,
                messageId,
                ClprMessageValue.newBuilder()
                        .payload(dataPayload())
                        .runningHashAfterProcessing(ZERO_HASH)
                        .build());
    }

    private void putOutboundSlot(final long messageId, @NonNull final ClprMessagePayload payload) {
        messageQueueStore.put(
                CHANNEL_ID,
                messageId,
                ClprMessageValue.newBuilder()
                        .payload(payload)
                        .runningHashAfterProcessing(ZERO_HASH)
                        .build());
    }

    private ClprMessagePayload replyPayload(final long messageId) {
        return replyPayloadWithStatus(messageId, ClprMessageReplyStatus.SUCCESS);
    }

    private ClprMessagePayload replyPayloadWithStatus(
            final long messageId, @NonNull final ClprMessageReplyStatus status) {
        return ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(messageId)
                        .status(status)
                        .messageReplyData(Bytes.EMPTY)
                        .build())
                .build();
    }

    private ClprMessagePayload dataPayload() {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(CONNECTOR_ADDRESS)
                        .targetApplication(TARGET_APP)
                        .sender(SENDER)
                        .messageData(MESSAGE_DATA)
                        .build())
                .build();
    }

    /**
     * ABI-encodes a single {@code bytes} value as it would appear in an EVM return buffer.
     * <p>
     * The Solidity ABI encoding for a dynamic {@code bytes} return consists of:
     * <ol>
     *   <li><b>Offset (32 bytes):</b> A pointer to the start of the data, relative to the start
     *       of the encoded region. For a single return value, this is always 0x20 (32).</li>
     *   <li><b>Length (32 bytes):</b> The number of bytes in the array, stored as a big-endian integer.</li>
     *   <li><b>Data:</b> The raw bytes, right-padded with zeros to the next 32-byte boundary.</li>
     * </ol>
     *
     * @param inner the raw bytes to encode
     * @return the ABI-encoded bytes
     */
    private static Bytes abiEncodeBytes(final byte[] inner) {
        final int paddedLen = ((inner.length + 31) / 32) * 32;
        final byte[] result = new byte[64 + paddedLen];
        result[31] = 0x20;
        result[60] = (byte) ((inner.length >> 24) & 0xFF);
        result[61] = (byte) ((inner.length >> 16) & 0xFF);
        result[62] = (byte) ((inner.length >> 8) & 0xFF);
        result[63] = (byte) (inner.length & 0xFF);
        System.arraycopy(inner, 0, result, 64, inner.length);
        return Bytes.wrap(result);
    }

    /** Builds a valid bundle, computing the spec §4.1 running-hash chain over the messages. */
    private TransactionBody buildBundle(
            @NonNull final ClprChannelStatus peerState,
            final long ackedMessageId,
            final long peerReceivedMessageId,
            @NonNull final Bytes startingHash,
            @NonNull final List<ClprMessagePayload> messages) {
        final var hash = runningHashOver(startingHash, messages);
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(ackedMessageId + messages.size() + 1)
                .sentRunningHash(hash)
                .receivedMessageId(peerReceivedMessageId)
                .status(peerState)
                .build();
        final var bundle = ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(messages)
                .build();
        return bundleTxn(bundle);
    }

    /**
     * A bundle whose bundle-scoped {@code next_message_id} is {@code nextMessageId}, and whose
     * {@code sent_running_hash} folds {@code newMessages} from {@code startingHash}.
     */
    private static ClprBundleContent bundleEndingAt(
            final long nextMessageId,
            @NonNull final Bytes startingHash,
            @NonNull final List<ClprMessagePayload> newMessages) {
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(nextMessageId)
                .sentRunningHash(runningHashOver(startingHash, newMessages))
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        return ClprBundleContent.newBuilder()
                .metadata(metadata)
                .messages(newMessages)
                .build();
    }

    private static Bytes runningHashOver(
            @NonNull final Bytes startingHash, @NonNull final List<ClprMessagePayload> messages) {
        var hash = startingHash;
        for (final var message : messages) {
            hash = ClprHashUtils.computeRunningHash(hash, message);
        }
        return hash;
    }

    private TransactionBody validSingleDataBundle() {
        return buildBundle(ClprChannelStatus.ACTIVE, 0, 0, ZERO_HASH, List.of(dataPayload()));
    }

    private static @NonNull ClprControlMessage buildControlMessage(Timestamp ledgerConfigTimestamp) {
        return ClprControlMessage.newBuilder()
                .configUpdate(ClprConfigUpdate.newBuilder()
                        .configuration(ClprLedgerConfiguration.newBuilder()
                                .timestamp(ledgerConfigTimestamp)
                                .build())
                        .build())
                .build();
    }

    private void putChannel(
            @NonNull final ClprChannelStatus status,
            final long nextMessageId,
            final long ackedMessageId,
            @NonNull final Bytes receivedRunningHash) {
        putChannel(status, nextMessageId, ackedMessageId, 0, receivedRunningHash);
    }

    private void putChannel(
            @NonNull final ClprChannelStatus status,
            final long nextMessageId,
            final long ackedMessageId,
            final long receivedMessageId,
            @NonNull final Bytes receivedRunningHash) {
        channelStore.put(ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .verifierContract(VERIFIER_CONTRACT)
                .status(status)
                .nextMessageId(nextMessageId)
                .ackedMessageId(ackedMessageId)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(receivedMessageId)
                .receivedRunningHash(receivedRunningHash)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerConfigTimestamp(ZERO_TIMESTAMP)
                .build());
    }

    private void putChannelWithManifestVersion(
            @NonNull final ClprChannelStatus status,
            final long nextMessageId,
            final long ackedMessageId,
            @NonNull final Bytes receivedRunningHash,
            final long endpointManifestVersion) {
        channelStore.put(ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .verifierContract(VERIFIER_CONTRACT)
                .status(status)
                .nextMessageId(nextMessageId)
                .ackedMessageId(ackedMessageId)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0)
                .receivedRunningHash(receivedRunningHash)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerConfigTimestamp(ZERO_TIMESTAMP)
                .endpointManifestVersion(endpointManifestVersion)
                .build());
    }

    private static ClprEndpointManifest buildManifest(final long version, final String ipAddress) {
        return ClprEndpointManifest.newBuilder()
                .version(version)
                .endpoints(List.of(ClprEndpoint.newBuilder()
                        .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                .ipAddress(ipAddress)
                                .port(50211)
                                .build())
                        .tlsCertificate(Bytes.wrap(new byte[] {(byte) version}))
                        .accountId(Bytes.wrap(new byte[] {(byte) version}))
                        .build()))
                .build();
    }

    private static ClprBundleContent buildBundleWithManifest(
            @edu.umd.cs.findbugs.annotations.Nullable final ClprEndpointManifest newManifest,
            @NonNull final List<ClprMessagePayload> messages) {
        // Start from ZERO_HASH (matches putChannel's receivedRunningHash) and chain each
        // message payload so the bundle's sentRunningHash matches what the receiver recomputes.
        final var hash = runningHashOver(ZERO_HASH, messages);
        final var metadata = ClprQueueMetadata.newBuilder()
                .nextMessageId(messages.size() + 1L)
                .sentRunningHash(hash)
                .receivedMessageId(0)
                .status(ClprChannelStatus.ACTIVE)
                .build();
        final var builder = ClprBundleContent.newBuilder().metadata(metadata).messages(messages);
        if (newManifest != null) {
            builder.newEndpointManifest(newManifest);
        }
        return builder.build();
    }

    private void setupHandleContextWithFlags(@NonNull final TransactionBody txn, final boolean clprEnabled) {
        setupHandleContext(txn, clprEnabled);
        final var config = com.hedera.node.config.testfixtures.HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", clprEnabled)
                .withValue("clpr.slashBasePenalty", "10000000")
                .withValue("clpr.slashMultiplier", "2")
                .withValue("clpr.slashBanThreshold", "5")
                .withValue("clpr.messageExecutionCost", String.valueOf(MESSAGE_EXECUTION_COST))
                .withValue("clpr.endpointMarginPercent", String.valueOf(ENDPOINT_MARGIN_PERCENT))
                .withValue("clpr.endpointMisbehaviorPenaltyTinybars", "5000000")
                .withValue("clpr.endpointPenaltyTinybars", "5000000")
                .getOrCreateConfig();
        lenient().when(handleContext.configuration()).thenReturn(config);
    }

    private void putChannelWithConfigTimestamp(
            @NonNull final ClprChannelStatus status,
            final long nextMessageId,
            final long ackedMessageId,
            final long receivedMessageId,
            @NonNull final Bytes receivedRunningHash,
            @NonNull final Timestamp lastConfigTs) {
        channelStore.put(ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .verifierContract(VERIFIER_CONTRACT)
                .status(status)
                .nextMessageId(nextMessageId)
                .ackedMessageId(ackedMessageId)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(receivedMessageId)
                .receivedRunningHash(receivedRunningHash)
                .lastConfigTimestamp(lastConfigTs)
                .peerConfigTimestamp(ZERO_TIMESTAMP)
                .build());
    }

    private static final long DEFAULT_CONNECTOR_BALANCE = 100_000_000L;

    private void putConnector() {
        putConnectorWithStakeAndBalance(100_000_000L, 0, DEFAULT_CONNECTOR_BALANCE);
    }

    private void putConnectorWithStake(final long lockedStake, final int slashCount) {
        putConnectorWithStakeAndBalance(lockedStake, slashCount, DEFAULT_CONNECTOR_BALANCE);
    }

    private void putConnectorWithStakeAndBalance(final long lockedStake, final int slashCount, final long balance) {
        connectorStore.put(ClprConnector.newBuilder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ADDRESS)
                .connectorContract(CONNECTOR_CONTRACT_ID)
                .lockedStake(lockedStake)
                .slashCount(slashCount)
                .build());
        final var connectorAccount = Account.newBuilder()
                .accountId(CONNECTOR_CONTRACT_ACCOUNT)
                .tinybarBalance(balance)
                .build();
        lenient().when(accountStore.getContractById(CONNECTOR_CONTRACT_ID)).thenReturn(connectorAccount);
    }

    private void setupHandleContext(
            @NonNull final TransactionBody txn,
            final boolean enabled,
            final int maxMessagesPerBundle,
            final int maxMessagePayloadBytes,
            final long maxSyncBytes) {
        // Set up common mocks first, then override the throttle config.
        setupHandleContext(txn, enabled);
        // Override the throttle config with custom limits (overrides the default set by setupHandleContext).
        lenient()
                .when(configStore.getConfiguration())
                .thenReturn(ClprLedgerConfiguration.newBuilder()
                        .timestamp(CONFIG_TIMESTAMP)
                        .throttles(ClprThrottles.newBuilder()
                                .maxMessagesPerBundle(maxMessagesPerBundle)
                                .maxMessagePayloadBytes(maxMessagePayloadBytes)
                                .maxQueueDepth(1000)
                                .maxSyncBytes(maxSyncBytes)
                                .maxGasPerMessage(TEST_MAX_GAS_PER_MESSAGE)
                                .build())
                        .build());
    }

    private void setupHandleContext(@NonNull final TransactionBody txn, final boolean enabled) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", enabled)
                .withValue("clpr.slashBasePenalty", "10000000")
                .withValue("clpr.slashMultiplier", "2")
                .withValue("clpr.slashBanThreshold", "5")
                .withValue("clpr.messageExecutionCost", String.valueOf(MESSAGE_EXECUTION_COST))
                .withValue("clpr.endpointMarginPercent", String.valueOf(ENDPOINT_MARGIN_PERCENT))
                .withValue("clpr.endpointMisbehaviorPenaltyTinybars", "5000000")
                .withValue("clpr.endpointPenaltyTinybars", "5000000")
                .getOrCreateConfig();
        lenient().when(handleContext.body()).thenReturn(txn);
        lenient().when(handleContext.payer()).thenReturn(PAYER_ID);
        lenient()
                .when(handleContext.dispatchMetadata())
                .thenReturn(new HandleContext.DispatchMetadata(new java.util.HashMap<>()));
        lenient().when(handleContext.configuration()).thenReturn(config);
        lenient().when(handleContext.storeFactory()).thenReturn(storeFactory);
        // One stack serves both the application savepoint and the fee-headroom checks on its base builder.
        lenient().when(handleContext.savepointStack()).thenReturn(applicationStack);
        lenient().when(applicationStack.getBaseBuilder(StreamBuilder.class)).thenReturn(mock(StreamBuilder.class));
        lenient().when(applicationStack.childRecordCapacity()).thenReturn(BUNDLE_CHILD_RECORDS);
        lenient().when(handleContext.creatorInfo()).thenReturn(creatorInfo);
        // Default to self-submitted (creatorNodeId == endpointNodeId): the handler skips
        // endpoint-signature verification for self-submitted bundles. Tests that need to
        // exercise the peer-submitted signature path override this after setupHandleContext.
        lenient().when(creatorInfo.nodeId()).thenReturn(ENDPOINT_NODE_ID);
        lenient().when(storeFactory.writableStore(WritableChannelStore.class)).thenReturn(channelStore);
        lenient()
                .when(storeFactory.writableStore(WritableMessageQueueStore.class))
                .thenReturn(messageQueueStore);
        lenient().when(storeFactory.writableStore(WritableConnectorStore.class)).thenReturn(connectorStore);
        lenient().when(handleContext.consensusNow()).thenReturn(Instant.ofEpochSecond(1_700_000_000L));
        lenient()
                .when(storeFactory.readableStore(ReadableLedgerConfigurationStore.class))
                .thenReturn(configStore);
        lenient().when(storeFactory.serviceApi(TokenServiceApi.class)).thenReturn(tokenServiceApi);
        lenient().when(configStore.getConfiguration()).thenReturn(createLedgerConfig());
        // Mock node store — doHandle requires a non-null node with an accountId
        final var endpointNodeObj = Node.newBuilder()
                .nodeId(ENDPOINT_NODE_ID)
                .accountId(ENDPOINT_ACCOUNT)
                .build();
        lenient().when(storeFactory.readableStore(ReadableNodeStore.class)).thenReturn(nodeStore);
        lenient().when(nodeStore.get(ENDPOINT_NODE_ID)).thenReturn(endpointNodeObj);
        // Mock account store — used for connector balance pre-check
        lenient().when(storeFactory.readableStore(ReadableAccountStore.class)).thenReturn(accountStore);
        // Mock dispatch for application calls — default to SUCCESS
        lenient().when(handleContext.dispatch(any(DispatchOptions.class))).thenReturn(dispatchResult);
        lenient().when(dispatchResult.status()).thenReturn(ResponseCodeEnum.SUCCESS);
        lenient().when(dispatchResult.hasContractResult()).thenReturn(true);
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(abiEncodeBytes(new byte[0]));
        // Mock entity factory for staking account
        lenient().when(entityIdFactory.newAccountId(803L)).thenReturn(STAKING_ACCOUNT);
        // Staking account is escrowed with ample stake by default so slash reimbursements pay out in
        // full. Tests that exercise the unbacked-stake path override this to null / a low balance.
        lenient()
                .when(accountStore.getAccountById(STAKING_ACCOUNT))
                .thenReturn(Account.newBuilder()
                        .accountId(STAKING_ACCOUNT)
                        .tinybarBalance(1_000_000_000_000L)
                        .build());
        // System-admin account is the synthetic dispatch payer for app callbacks (per the
        // EntityIdFactory-based fix that populates shard/realm correctly on non-zero-shard networks).
        lenient().when(entityIdFactory.newAccountId(50L)).thenReturn(SYSTEM_ADMIN_ACCOUNT);
        // Long-zero target/sender resolution for app dispatches — return a ContractID carrying the
        // given evmAddress, mirroring AppEntityIdFactory's behavior so the unit-mocked path matches
        // production semantics.
        lenient()
                .when(entityIdFactory.newContractIdWithEvmAddress(any(Bytes.class)))
                .thenAnswer(invocation -> com.hedera.hapi.node.base.ContractID.newBuilder()
                        .evmAddress(invocation.getArgument(0, Bytes.class))
                        .build());
    }

    private TransactionBody bundleTxn(@NonNull final ClprBundleContent bundle) {
        final var payload = ClprBundleContent.PROTOBUF.toBytes(bundle);
        return submitBundleTxn(CHANNEL_ID, payload, ENDPOINT_NODE_ID);
    }

    private TransactionBody submitBundleTxn(
            @NonNull final Bytes channelId, @NonNull final Bytes payload, final long endpointNodeId) {
        return TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder().accountID(PAYER_ID))
                .clprSubmitBundle(ClprSubmitBundleTransactionBody.newBuilder()
                        .channelId(channelId)
                        .bundlePayload(payload)
                        .endpointNodeId(endpointNodeId)
                        .build())
                .build();
    }

    private ClprLedgerConfiguration createLedgerConfig() {
        return createLedgerConfigWithMaxPeerEndpoints(0);
    }

    /** Single source of truth for the default throttle values shared by the test config helpers. */
    private ClprThrottles defaultTestThrottles() {
        return ClprThrottles.newBuilder()
                .maxMessagesPerBundle(100)
                .maxMessagePayloadBytes(65536)
                .maxQueueDepth(1000)
                .maxSyncBytes(1_048_576L)
                .maxGasPerMessage(TEST_MAX_GAS_PER_MESSAGE)
                .build();
    }

    private ClprLedgerConfiguration createLedgerConfigWithMaxPeerEndpoints(final int maxPeerEndpoints) {
        return ClprLedgerConfiguration.newBuilder()
                .timestamp(CONFIG_TIMESTAMP)
                .throttles(defaultTestThrottles()
                        .copyBuilder()
                        .maxPeerEndpoints(maxPeerEndpoints)
                        .build())
                .build();
    }

    /**
     * Overrides the ledger config so the per-message gas ceiling is {@code maxGasPerMessage}.
     * Used to prove the dispatched callback gas tracks the configured throttle (spec §1.1 / §6.0).
     */
    private void overrideMaxGasPerMessage(final long maxGasPerMessage) {
        lenient()
                .when(configStore.getConfiguration())
                .thenReturn(ClprLedgerConfiguration.newBuilder()
                        .timestamp(CONFIG_TIMESTAMP)
                        .throttles(defaultTestThrottles()
                                .copyBuilder()
                                .maxGasPerMessage(maxGasPerMessage)
                                .build())
                        .build());
    }

    @Test
    @DisplayName("verifyBundle receives channelContext from state entity, not from untrusted bundle payload")
    void verifierReceivesChannelContextFromEntityNotFromPayload() {
        // op.channelId() = alternativeId (spoofed); the entity stored under that key
        // has channelContext = knownContext (the authoritative value from state).
        final var alternativeIdBytes = new byte[32];
        alternativeIdBytes[0] = 0x01;
        final Bytes alternativeId = Bytes.wrap(alternativeIdBytes);

        final var knownContextBytes = new byte[52]; // 32 (channelId) + 20 (serviceAddress)
        knownContextBytes[0] = (byte) 0x42;
        final Bytes knownContext = Bytes.wrap(knownContextBytes);

        // Store the entity keyed by alternativeId so the handler lookup by op.channelId()
        // finds an entity whose channelContext is the authoritative knownContext.
        channelStore.put(ClprChannel.newBuilder()
                .channelId(alternativeId)
                .channelContext(knownContext)
                .verifierContract(VERIFIER_CONTRACT)
                .status(ClprChannelStatus.ACTIVE)
                .sentRunningHash(ZERO_HASH)
                .receivedRunningHash(ZERO_HASH)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerConfigTimestamp(ZERO_TIMESTAMP)
                .build());

        // Capture which channelContext the verifier receives, then reject so we don't need
        // a valid bundle payload.
        final var capturedContext = new Bytes[1];
        given(verifierFactory.getVerifier(any())).willReturn(getFailureVerifier(capturedContext));

        setupHandleContext(submitBundleTxn(alternativeId, Bytes.wrap(new byte[] {1}), ENDPOINT_NODE_ID), true);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));

        // The verifier must receive the entity's channelContext, not anything derived from
        // op.channelId() (alternativeId).
        assertThat(capturedContext[0]).isEqualTo(knownContext);
        assertThat(capturedContext[0]).isNotEqualTo(alternativeId);
    }

    private static ClprVerifier getFailureVerifier(final Bytes[] capturedContext) {
        // Return a ClprVerifier that always throws an exception
        return new ClprVerifier() {
            @Override
            public VerifiedConfig verifyConfig(
                    @NonNull Bytes configProofBytes,
                    @NonNull Bytes channelId,
                    @NonNull Bytes endpointManifestProofBytes,
                    @NonNull HandleContext context) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ClprBundleContent verifyBundle(
                    @NonNull Bytes bundlePayload,
                    @NonNull Bytes trustAnchor,
                    @NonNull Bytes channelContext,
                    @NonNull HandleContext context) {
                capturedContext[0] = channelContext;
                throw new HandleException(CLPR_BUNDLE_VERIFICATION_FAILED);
            }
        };
    }
}
