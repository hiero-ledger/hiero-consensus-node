// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CONNECTOR_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_PAYLOAD_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_QUOTA_EXCEEDED;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprConfigUpdate;
import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.hapi.node.state.clpr.ClprControlMessage;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.impl.ClprServiceApiImpl;
import com.hedera.node.app.service.clpr.impl.ReadableChannelStoreImpl;
import com.hedera.node.app.service.clpr.impl.ReadableLedgerConfigurationStoreImpl;
import com.hedera.node.app.service.clpr.impl.WritableChannelStore;
import com.hedera.node.app.service.clpr.impl.WritableConnectorStore;
import com.hedera.node.app.service.clpr.impl.WritableMessageQueueStore;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import com.hedera.node.config.testfixtures.ClprConfigBuilder;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ClprServiceApiImplTest {

    private static final ClprThrottles DEFAULT_THROTTLES =
            ClprThrottles.newBuilder().maxSyncBytes(4 * 1024 * 1024).build();
    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);
    private static final Bytes CONNECTOR_CONTRACT = Bytes.wrap(new byte[20]);
    private static final Bytes TARGET_APP = Bytes.wrap(new byte[] {10, 20, 30});
    private static final Bytes SENDER = Bytes.wrap(new byte[20]);
    private static final Bytes MESSAGE_DATA = Bytes.wrap(new byte[] {1, 2, 3, 4, 5});
    private static final Bytes SOURCE_CONNECTOR_ADDRESS = Bytes.wrap(new byte[] {99, 88, 77});
    private static final Bytes INITIAL_RUNNING_HASH = Bytes.wrap(new byte[32]);
    private static final Timestamp CONFIG_TIMESTAMP =
            Timestamp.newBuilder().seconds(1000).nanos(0).build();

    @Mock
    private ReadableChannelStoreImpl channelReadStore;

    @Mock
    private WritableChannelStore channelWriteStore;

    @Mock
    private WritableConnectorStore connectorStore;

    @Mock
    private ReadableLedgerConfigurationStoreImpl configStore;

    @Mock
    private WritableMessageQueueStore messageQueueStore;

    @Mock
    private Configuration configuration;

    private ClprServiceApiImpl subject;

    /** The connector that {@link #useLiveQueue} serves, so tests can model a reply lowering its in-flight count. */
    private AtomicReference<ClprConnector> liveConnector;

    private static final ClprConfig DEFAULT_CLPR_CONFIG = ClprConfigBuilder.newBuilder()
            .enabled(true)
            .slashBasePenalty(1_000_000L)
            .build();

    @BeforeEach
    void setUp() {
        given(configuration.getConfigData(ClprConfig.class)).willReturn(DEFAULT_CLPR_CONFIG);
        org.mockito.Mockito.lenient()
                .when(configuration.getConfigData(JumboTransactionsConfig.class))
                .thenReturn(HederaTestConfigBuilder.createConfig().getConfigData(JumboTransactionsConfig.class));
        subject = new ClprServiceApiImpl(
                channelReadStore, channelWriteStore, connectorStore, configStore, messageQueueStore, configuration);
    }

    @Test
    @DisplayName("should reject when CLPR is disabled")
    void rejectsWhenClprDisabled() {
        given(configuration.getConfigData(ClprConfig.class))
                .willReturn(ClprConfigBuilder.newBuilder().enabled(false).build());

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NOT_ENABLED));
    }

    @Test
    @DisplayName("should reject when channel is not found")
    void rejectsWhenChannelNotFound() {
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(null);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_CHANNEL_NOT_FOUND));
    }

    @Test
    @DisplayName("should reject when channel status is not ACTIVE")
    void rejectsWhenChannelNotActive() {
        final var pendingChannel = createChannel(ClprChannelStatus.PENDING);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(pendingChannel);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("should reject when connector is not found")
    void rejectsWhenConnectorNotFound() {
        final var channel = createChannel(ClprChannelStatus.ACTIVE);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(null);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_CONNECTOR_NOT_FOUND));
    }

    @Test
    void legacyPeerCannotAdmitDataAboveTheHieroSenderLimit() {
        final var legacy = DEFAULT_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(1_048_576)
                .maxQueueDepth(100)
                .build();
        final var channel = createChannel(ClprChannelStatus.ACTIVE)
                .copyBuilder()
                .peerThrottles(legacy)
                .build();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1_048_576, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(createConnector());
        assertThatThrownBy(() -> subject.sendMessage(
                        CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, Bytes.wrap(new byte[65_536])))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
        verifyNoInteractions(channelWriteStore, messageQueueStore);
    }

    @ParameterizedTest
    @ValueSource(ints = {64, 32_768})
    void reducedCalldataLimitBoundsNewDataAtItsSerializedSize(final int anchorSize) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("jumboTransactions.ethereumMaxCallDataSize", 64 * 1024)
                .getOrCreateConfig();
        given(configuration.getConfigData(JumboTransactionsConfig.class))
                .willReturn(config.getConfigData(JumboTransactionsConfig.class));
        final var channel = createChannel(ClprChannelStatus.ACTIVE)
                .copyBuilder()
                .trustAnchor(Bytes.wrap(new byte[anchorSize]))
                .build();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        final int budget = anchorSize == 64 ? 22 * 1024 : (62 - 23) * 1024 - channel.protobufSize();
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 65_536, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(createConnector());

        final int overhead =
                createMessagePayload(SOURCE_CONNECTOR_ADDRESS, TARGET_APP, SENDER, Bytes.wrap(new byte[budget]))
                                .protobufSize()
                        - budget;
        final var fits = Bytes.wrap(new byte[budget - overhead]);
        final var exceeds = Bytes.wrap(new byte[budget - overhead + 1]);
        assertThat(createMessagePayload(SOURCE_CONNECTOR_ADDRESS, TARGET_APP, SENDER, fits)
                        .protobufSize())
                .isEqualTo(budget);
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, exceeds))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
        assertNoStateWrites();
        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, fits))
                .isZero();
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(0L), any());
    }

    @Test
    @DisplayName("should reject when the serialized payload exceeds maximum size")
    void rejectsWhenPayloadTooLarge() {
        final var channel = createChannel(ClprChannelStatus.ACTIVE);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 3, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        // The message data alone is 5 bytes, already exceeding the 3-byte serialized payload limit.
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
    }

    @Test
    @DisplayName("should validate payload size against peer's limit, not local")
    void rejectsWhenPayloadExceedsPeerLimit() {
        // Local config allows 1000 bytes; peer only allows 10. Even the 11-byte data alone cannot fit.
        final var peerThrottles = DEFAULT_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(10)
                .maxQueueDepth(100)
                .build();
        final var channel = ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(0)
                .ackedMessageId(0)
                .sentRunningHash(INITIAL_RUNNING_HASH)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerThrottles(peerThrottles)
                .build();
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1000, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var elevenBytes = Bytes.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11});
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, elevenBytes))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
    }

    @ParameterizedTest
    @EnumSource(MessageField.class)
    @DisplayName("oversized message metadata is rejected before stale config propagation, even with empty data")
    void rejectsOversizedMessageFieldsBeforeStaleConfigPropagation(final MessageField field) {
        final var oversized = Bytes.wrap(new byte[100_000]);
        final var connectorId = field == MessageField.CONNECTOR_ID ? oversized : SOURCE_CONNECTOR_ADDRESS;
        final var targetApplication = field == MessageField.TARGET_APPLICATION ? oversized : TARGET_APP;
        final var sender = field == MessageField.SENDER ? oversized : SENDER;
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).build();
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 0, 0, staleTimestamp);
        final var connector =
                createConnector().copyBuilder().connectorId(connectorId).build();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        assertThatThrownBy(() ->
                        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, targetApplication, sender, Bytes.EMPTY))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        assertNoStateWrites();
    }

    @ParameterizedTest
    @EnumSource(PayloadLimitSource.class)
    @DisplayName("the complete serialized message is accepted exactly at the effective payload limit")
    void acceptsSerializedPayloadExactlyAtEffectiveLimit(final PayloadLimitSource limitSource) {
        final var targetApplication = Bytes.wrap(new byte[256]);
        final var sender = Bytes.wrap(new byte[64]);
        final var data = Bytes.wrap(new byte[180]);
        final var expectedPayload = createMessagePayload(SOURCE_CONNECTOR_ADDRESS, targetApplication, sender, data);
        final var maxPayloadBytes = Math.toIntExact(
                ClprMessagePayload.PROTOBUF.toBytes(expectedPayload).length());
        final var channel = withPayloadLimit(createChannel(ClprChannelStatus.ACTIVE), limitSource, maxPayloadBytes);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        // A positive peer limit remains authoritative even when the local limit would reject the message.
        final var localLimit = limitSource == PayloadLimitSource.PEER ? 1 : maxPayloadBytes;
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, localLimit, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(createConnector());

        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, targetApplication, sender, data))
                .isZero();

        final var valueCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(0L), valueCaptor.capture());
        assertThat(valueCaptor.getValue().payload()).isEqualTo(expectedPayload);
        assertThat(ClprMessagePayload.PROTOBUF
                        .toBytes(valueCaptor.getValue().payload())
                        .length())
                .isEqualTo(maxPayloadBytes);
    }

    @ParameterizedTest
    @EnumSource(PayloadLimitSource.class)
    @DisplayName("a serialized message one byte over the effective limit is rejected without any state writes")
    void rejectsSerializedPayloadOneByteOverEffectiveLimit(final PayloadLimitSource limitSource) {
        final var targetApplication = Bytes.wrap(new byte[256]);
        final var sender = Bytes.wrap(new byte[64]);
        final var boundaryData = Bytes.wrap(new byte[180]);
        final var boundaryPayload =
                createMessagePayload(SOURCE_CONNECTOR_ADDRESS, targetApplication, sender, boundaryData);
        final var maxPayloadBytes = Math.toIntExact(
                ClprMessagePayload.PROTOBUF.toBytes(boundaryPayload).length());
        final var oversizedData = Bytes.wrap(new byte[181]);
        final var oversizedPayload =
                createMessagePayload(SOURCE_CONNECTOR_ADDRESS, targetApplication, sender, oversizedData);
        assertThat(oversizedData.length()).isLessThan(maxPayloadBytes);
        assertThat(ClprMessagePayload.PROTOBUF.toBytes(oversizedPayload).length())
                .isEqualTo(maxPayloadBytes + 1);
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).build();
        final var channel = withPayloadLimit(
                createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 0, 0, staleTimestamp),
                limitSource,
                maxPayloadBytes);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        // The peer must also win when its limit is stricter than the local one.
        final var localLimit = limitSource == PayloadLimitSource.PEER ? 2 * maxPayloadBytes : maxPayloadBytes;
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, localLimit, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(createConnector());

        assertThatThrownBy(() ->
                        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, targetApplication, sender, oversizedData))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));

        assertNoStateWrites();
    }

    @Test
    @DisplayName("should reject when the local queue is full even if the peer has more capacity")
    void rejectsWhenQueueFull() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 10, 0)
                .copyBuilder()
                .peerThrottles(
                        DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(100).build())
                .build();
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        // nextMessageId(10) - ackedMessageId(0) = 10 >= maxQueueDepth(10)
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
    }

    @Test
    @DisplayName("should reject when the peer has less capacity for replies than the local queue has for sends")
    void rejectsWhenPeerReplyCapacityIsFull() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 16, 5)
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(10).build())
                .queuedDataMessageCount(10)
                .build();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(createConnector());

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
        assertNoStateWrites();
    }

    @Test
    @DisplayName("should enqueue message and return assigned message ID on happy path")
    void happyPathEnqueuesMessageAndReturnsId() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 5, 3);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var result = subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        // Should return the current nextMessageId (5)
        assertThat(result).isEqualTo(5L);

        // Should store exactly one message (no config update since timestamps match)
        verify(messageQueueStore, times(1)).put(eq(CHANNEL_ID), eq(5L), any(ClprMessageValue.class));

        // Should update channel with incremented nextMessageId and new running hash
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(channelWriteStore).put(channelCaptor.capture());
        final var updated = channelCaptor.getValue();
        assertThat(updated.nextMessageId()).isEqualTo(6L);
        assertThat(updated.queuedDataMessageCount()).isEqualTo(1L);
        assertThat(updated.sentRunningHash()).isNotEqualTo(INITIAL_RUNNING_HASH);
        assertThat(updated.sentRunningHash().length()).isEqualTo(32); // SHA-256 output
    }

    @Test
    @DisplayName("should store sender from parameter, not extract it from messageData bytes")
    void senderIsStampedFromCaller() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 0, 0);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var customSender =
                Bytes.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20});
        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, customSender, MESSAGE_DATA);

        // The message is stored — we verify indirectly through the stored value's payload
        final var valueCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(0L), valueCaptor.capture());
        final var storedValue = valueCaptor.getValue();
        assertThat(storedValue.payload().message().sender()).isEqualTo(customSender);
    }

    @Test
    @DisplayName("should enqueue config update when channel config is stale")
    void enqueuesConfigUpdateWhenStale() {
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).nanos(0).build();
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 5, 3, staleTimestamp);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var result = subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        // Config update gets messageId 5, data message gets messageId 6
        assertThat(result).isEqualTo(6L);

        // Two messages stored: config update at 5, data message at 6
        verify(messageQueueStore, times(2)).put(eq(CHANNEL_ID), any(Long.class), any(ClprMessageValue.class));
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(5L), messageCaptor.capture());
        final var advertised = messageCaptor
                .getValue()
                .payloadOrThrow()
                .controlOrThrow()
                .configUpdateOrThrow()
                .configurationOrThrow();
        assertThat(advertised).isEqualTo(configStore.getConfiguration());
        assertThat(advertised.throttlesOrThrow().maxQueueDepth()).isEqualTo(100);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(6L), any(ClprMessageValue.class));

        // Channel updated with nextMessageId = 7, and lastConfigTimestamp updated
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(channelWriteStore).put(channelCaptor.capture());
        final var updated = channelCaptor.getValue();
        assertThat(updated.nextMessageId()).isEqualTo(7L);
        assertThat(updated.lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
    }

    @Test
    @DisplayName("should not enqueue config update when channel config is current")
    void doesNotEnqueueConfigUpdateWhenCurrent() {
        // Same timestamp — not stale
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 5, 3, CONFIG_TIMESTAMP);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var result = subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        // Only the data message at messageId 5
        assertThat(result).isEqualTo(5L);
        verify(messageQueueStore, times(1)).put(eq(CHANNEL_ID), eq(5L), any(ClprMessageValue.class));
    }

    @Test
    @DisplayName("should compute correct running hash chain")
    void runningHashChainIsCorrect() throws Exception {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 0, 0);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        // Verify the stored message's running hash matches the channel's updated hash
        final var valueCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(0L), valueCaptor.capture());
        final var storedValue = valueCaptor.getValue();

        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(channelWriteStore).put(channelCaptor.capture());
        final var updated = channelCaptor.getValue();

        // Consistency: stored message hash == channel's updated sentRunningHash
        assertThat(storedValue.runningHashAfterProcessing()).isEqualTo(updated.sentRunningHash());
        // And it should be a 32-byte SHA-256 hash
        assertThat(storedValue.runningHashAfterProcessing().length()).isEqualTo(32);

        // Formula pin (QUEUE-H-01): SHA-256(prevHash || SHA-256(protobuf-serialized payload)).
        final var expectedPayload = ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(SOURCE_CONNECTOR_ADDRESS)
                        .targetApplication(TARGET_APP)
                        .sender(SENDER)
                        .messageData(MESSAGE_DATA)
                        .build())
                .build();
        final var payloadHash = MessageDigest.getInstance("SHA-256")
                .digest(ClprMessagePayload.PROTOBUF.toBytes(expectedPayload).toByteArray());
        final var outer = MessageDigest.getInstance("SHA-256");
        outer.update(INITIAL_RUNNING_HASH.toByteArray());
        outer.update(payloadHash);
        assertThat(storedValue.runningHashAfterProcessing()).isEqualTo(Bytes.wrap(outer.digest()));
    }

    @Test
    @DisplayName("should reject PAUSED channel status")
    void rejectsPausedChannel() {
        final var channel = createChannel(ClprChannelStatus.PAUSED);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("should reject CLOSING channel status")
    void rejectsClosingChannel() {
        final var channel = createChannel(ClprChannelStatus.CLOSING);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("should reject DRAINED channel status")
    void rejectsDrainedChannel() {
        final var channel = createChannel(ClprChannelStatus.DRAINED);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("should reject CLOSED channel status")
    void rejectsClosedChannel() {
        final var channel = createChannel(ClprChannelStatus.CLOSED);
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_CHANNEL_STATUS));
    }

    @Test
    @DisplayName("should allow message when queue has room at boundary")
    void allowsMessageWhenQueueHasRoom() {
        // nextMessageId(9) - ackedMessageId(0) = 9 < maxQueueDepth(10) — should succeed
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 9, 0);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var result = subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);
        assertThat(result).isEqualTo(9L);
    }

    @Test
    @DisplayName("stale config and DATA cannot exceed the ordinary queue limit")
    void rejectsWhenOnlyOneOrdinarySlotRemainsForConfigAndData() {
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).nanos(0).build();
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 10, 0, staleTimestamp);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
    }

    @Test
    @DisplayName("should allow a stale config update and DATA to reach the peer's reply capacity")
    void allowsWhenQueueHasRoomForStaleConfigUpdate() {
        // Eight outstanding slots leave room for both control at 9 and DATA at 10.
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).nanos(0).build();
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 9, 0, staleTimestamp)
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(10).build())
                .build();
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var result = subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);
        assertThat(result).isEqualTo(10L);
    }

    @Test
    @DisplayName("should preserve all channel fields when updating")
    void preservesChannelFieldsOnUpdate() {
        final var channel = ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:mainnet")
                .serviceAddress(Bytes.wrap(new byte[] {42}))
                .peerConfigTimestamp(Timestamp.newBuilder().seconds(999).build())
                .verifierFingerprint(Bytes.wrap(new byte[] {77}))
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(5)
                .ackedMessageId(3)
                .sentRunningHash(INITIAL_RUNNING_HASH)
                .receivedMessageId(10)
                .receivedRunningHash(Bytes.wrap(new byte[] {88}))
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .build();
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(channelWriteStore).put(channelCaptor.capture());
        final var updated = channelCaptor.getValue();

        // All non-updated fields should be preserved
        assertThat(updated.channelId()).isEqualTo(CHANNEL_ID);
        assertThat(updated.chainId()).isEqualTo("hedera:mainnet");
        assertThat(updated.serviceAddress()).isEqualTo(Bytes.wrap(new byte[] {42}));
        assertThat(updated.peerConfigTimestamp().seconds()).isEqualTo(999);
        assertThat(updated.verifierFingerprint()).isEqualTo(Bytes.wrap(new byte[] {77}));
        assertThat(updated.status()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(updated.ackedMessageId()).isEqualTo(3L);
        assertThat(updated.receivedMessageId()).isEqualTo(10L);
        assertThat(updated.receivedRunningHash()).isEqualTo(Bytes.wrap(new byte[] {88}));

        // Updated fields
        assertThat(updated.nextMessageId()).isEqualTo(6L);
        assertThat(updated.sentRunningHash()).isNotEqualTo(INITIAL_RUNNING_HASH);
    }

    @Test
    @DisplayName("should use connector's connectorId in the stored message")
    void usesConnectorSourceAddress() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 0, 0);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        final var valueCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(0L), valueCaptor.capture());
        final var storedMessage = valueCaptor.getValue().payload().message();
        assertThat(storedMessage.connectorId()).isEqualTo(SOURCE_CONNECTOR_ADDRESS);
        assertThat(storedMessage.targetApplication()).isEqualTo(TARGET_APP);
        assertThat(storedMessage.messageData()).isEqualTo(MESSAGE_DATA);
    }

    @Test
    void idleDepthTwoChannelCanSendAfterASameDepthConfigurationUpdate() {
        final var channel = createChannelWithTimestamp(
                ClprChannelStatus.ACTIVE,
                1,
                0,
                Timestamp.newBuilder().seconds(500).build());
        final Map<Long, ClprMessageValue> queue = new HashMap<>();
        final var liveChannel = useLiveQueue(channel, queue);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 2));

        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(2);
        assertThat(queue.get(1L)
                        .payloadOrThrow()
                        .controlOrThrow()
                        .configUpdateOrThrow()
                        .configurationOrThrow()
                        .throttlesOrThrow()
                        .maxQueueDepth())
                .isEqualTo(2);
        assertThat(queue.get(2L).payloadOrThrow().hasMessage()).isTrue();
        assertThat(liveChannel.get().lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .has(responseCode(CLPR_QUEUE_FULL));

        // Once the peer returns a terminal reply, the next send needs only one ordinary slot.
        queue.clear();
        liveChannel.set(liveChannel
                .get()
                .copyBuilder()
                .ackedMessageId(2)
                .queuedDataMessageCount(0)
                .build());
        liveConnector.set(
                liveConnector.get().copyBuilder().inFlightMessageCount(0).build());
        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(3);
        assertThat(queue).containsOnlyKeys(3L);
    }

    @Test
    @DisplayName("peer credit comes from the channel's queued DATA count, not from scanning the queue")
    void peerCreditUsesChannelQueuedDataCount() {
        final var channel = createChannelWithQueue(ClprChannelStatus.ACTIVE, 1_001, 0)
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(3).build())
                .queuedDataMessageCount(2)
                .build();
        final Map<Long, ClprMessageValue> queue = new HashMap<>();
        final var liveChannel = useLiveQueue(channel, queue);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10_000));

        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(1_001);
        assertThat(liveChannel.get().queuedDataMessageCount()).isEqualTo(3);
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
        // Sending never walks the 1,000 outstanding slots.
        verify(messageQueueStore, never()).getMessage(any(), anyLong());
    }

    @Test
    void staleConfigurationDoesNotConsumeThePeersOnlyDataCredit() {
        final var initial = createChannelWithTimestamp(
                        ClprChannelStatus.ACTIVE,
                        1,
                        0,
                        Timestamp.newBuilder().seconds(500).build())
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(1))
                .build();
        final Map<Long, ClprMessageValue> queue = new HashMap<>();
        final var liveChannel = useLiveQueue(initial, queue);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));

        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(2);

        assertThat(queue).hasSize(2);
        assertThat(queue.get(1L).payloadOrThrow().hasControl()).isTrue();
        assertThat(queue.get(2L).payloadOrThrow().hasMessage()).isTrue();
        assertThat(liveChannel.get().lastConfigTimestamp()).isEqualTo(CONFIG_TIMESTAMP);
        // The next invocation sees the committed DATA, including when sends are nested through authorization.
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
        assertThat(queue).hasSize(2);
        assertThat(liveChannel.get().nextMessageId()).isEqualTo(3);

        // submitBundle deletes the terminal DATA and lowers the channel and connector DATA counts before invoking
        // its response callback, and publishes the final ACK later. That nested callback can reuse credit even
        // while the control is queued.
        queue.remove(2L);
        liveChannel.set(
                liveChannel.get().copyBuilder().queuedDataMessageCount(0).build());
        liveConnector.set(
                liveConnector.get().copyBuilder().inFlightMessageCount(0).build());
        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(3);
        assertThat(queue.keySet()).containsExactlyInAnyOrder(1L, 3L);
        assertThat(liveChannel.get().ackedMessageId()).isZero();
    }

    @Test
    void controlsAndRepliesConsumeLocalSlotsButNotPeerDataCredit() {
        final var initial = createChannelWithQueue(ClprChannelStatus.ACTIVE, 6, 0)
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(2))
                .queuedDataMessageCount(1)
                .build();
        final Map<Long, ClprMessageValue> queue = new HashMap<>(Map.of(
                1L,
                queuedControl(),
                2L,
                queuedReply(),
                3L,
                queuedData(Bytes.fromHex("ab")),
                4L,
                queuedControl(),
                5L,
                queuedReply()));
        final var liveChannel = useLiveQueue(initial, queue);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));

        assertThat(subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isEqualTo(6);
        assertThat(queue).hasSize(6);
        // Credit is global across connectors, including empty/redacted DATA payloads.
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
        assertThat(liveChannel.get().nextMessageId()).isEqualTo(7);

        // Reducing the local all-slot limit still blocks sends even with generous peer DATA credit.
        liveChannel.set(liveChannel
                .get()
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(100))
                .build());
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 7));
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_FULL));
        assertThat(queue).hasSize(6);
    }

    @Test
    void connectorQuotaUsesInFlightCountWithoutScanningTheQueue() {
        final var initial = createChannelWithQueue(ClprChannelStatus.ACTIVE, 4, 0)
                .copyBuilder()
                .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxQueueDepth(10))
                .queuedDataMessageCount(1)
                .build();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(initial);
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(
                        createConnector().copyBuilder().inFlightMessageCount(1).build());
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 1024, 10));
        given(configuration.getConfigData(ClprConfig.class))
                .willReturn(ClprConfigBuilder.newBuilder()
                        .enabled(true)
                        .connectorQueueQuotaPct(10)
                        .build());

        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_QUEUE_QUOTA_EXCEEDED));

        verify(messageQueueStore, never()).getMessage(any(), anyLong());
        assertNoStateWrites();
    }

    // ---- Queue monopolization protection tests (CLPR-3.5) ----

    @Test
    @DisplayName("running hash must chain through config-update control message, not skip it")
    void runningHashChainedThroughConfigUpdate() throws Exception {
        final var staleTimestamp = Timestamp.newBuilder().seconds(500).nanos(0).build();
        final var channel = createChannelWithTimestamp(ClprChannelStatus.ACTIVE, 5, 3, staleTimestamp);
        final var ledgerConfig = createLedgerConfig(CONFIG_TIMESTAMP, 1024, 100);
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(ledgerConfig);
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, MESSAGE_DATA);

        final var controlCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        final var dataCaptor = ArgumentCaptor.forClass(ClprMessageValue.class);
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(5L), controlCaptor.capture());
        verify(messageQueueStore).put(eq(CHANNEL_ID), eq(6L), dataCaptor.capture());

        // Independently compute control message hash per spec §4.1:
        // SHA-256(initialHash || SHA-256(proto(controlPayload))).
        final var configUpdate =
                ClprConfigUpdate.newBuilder().configuration(ledgerConfig).build();
        final var controlPayload = ClprMessagePayload.newBuilder()
                .control(ClprControlMessage.newBuilder()
                        .configUpdate(configUpdate)
                        .build())
                .build();
        final var controlPayloadHash = MessageDigest.getInstance("SHA-256")
                .digest(ClprMessagePayload.PROTOBUF.toBytes(controlPayload).toByteArray());
        final var outerControl = MessageDigest.getInstance("SHA-256");
        outerControl.update(INITIAL_RUNNING_HASH.toByteArray());
        outerControl.update(controlPayloadHash);
        final var expectedControlHash = Bytes.wrap(outerControl.digest());

        assertThat(controlCaptor.getValue().runningHashAfterProcessing()).isEqualTo(expectedControlHash);

        // Data message hash must chain from control hash, not from INITIAL_RUNNING_HASH.
        final var dataPayload = ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(SOURCE_CONNECTOR_ADDRESS)
                        .targetApplication(TARGET_APP)
                        .sender(SENDER)
                        .messageData(MESSAGE_DATA)
                        .build())
                .build();
        final var dataPayloadHash = MessageDigest.getInstance("SHA-256")
                .digest(ClprMessagePayload.PROTOBUF.toBytes(dataPayload).toByteArray());
        final var outerData = MessageDigest.getInstance("SHA-256");
        outerData.update(expectedControlHash.toByteArray());
        outerData.update(dataPayloadHash);
        final var expectedDataHash = Bytes.wrap(outerData.digest());

        assertThat(dataCaptor.getValue().runningHashAfterProcessing()).isEqualTo(expectedDataHash);

        // Explicit anti-regression: data hash must NOT be SHA-256(initialHash || SHA-256(dataPayload))
        // — that would mean the control message hash was never threaded in.
        final var wrongOuter = MessageDigest.getInstance("SHA-256");
        wrongOuter.update(INITIAL_RUNNING_HASH.toByteArray());
        wrongOuter.update(dataPayloadHash);
        assertThat(dataCaptor.getValue().runningHashAfterProcessing()).isNotEqualTo(Bytes.wrap(wrongOuter.digest()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("zero local maxMessagePayloadBytes blocks messages even with empty data when peer throttle is unset")
    void zeroLocalPayloadLimitBlocksAllMessages(final boolean emptyData) {
        // peerThrottles.maxMessagePayloadBytes = 0 (unset) → falls back to local
        // localThrottles.maxMessagePayloadBytes = 0 → effectiveMaxPayload = 0
        // Even empty data carries non-empty metadata and protobuf framing, so a zero limit blocks all messaging.
        final var channel = ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(0)
                .ackedMessageId(0)
                .sentRunningHash(INITIAL_RUNNING_HASH)
                .lastConfigTimestamp(CONFIG_TIMESTAMP)
                .peerThrottles(DEFAULT_THROTTLES
                        .copyBuilder()
                        .maxMessagePayloadBytes(0)
                        .maxQueueDepth(100)
                        .build())
                .build();
        final var connector = createConnector();
        given(channelReadStore.getChannel(CHANNEL_ID)).willReturn(channel);
        given(configStore.getConfiguration()).willReturn(createLedgerConfig(CONFIG_TIMESTAMP, 0, 100));
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willReturn(connector);

        final var data = emptyData ? Bytes.EMPTY : MESSAGE_DATA;
        assertThatThrownBy(() -> subject.sendMessage(CHANNEL_ID, CONNECTOR_CONTRACT, TARGET_APP, SENDER, data))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_PAYLOAD_TOO_LARGE));
        assertNoStateWrites();
    }

    // ---- Helper methods ----

    private enum MessageField {
        CONNECTOR_ID,
        TARGET_APPLICATION,
        SENDER
    }

    private enum PayloadLimitSource {
        PEER,
        LOCAL_WITHOUT_PEER_THROTTLES,
        LOCAL_WITH_UNSET_PEER_LIMIT
    }

    private ClprChannel withPayloadLimit(
            final ClprChannel channel, final PayloadLimitSource limitSource, final int maxPayloadBytes) {
        return switch (limitSource) {
            case PEER ->
                channel.copyBuilder()
                        .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxMessagePayloadBytes(maxPayloadBytes))
                        .build();
            case LOCAL_WITHOUT_PEER_THROTTLES -> channel;
            case LOCAL_WITH_UNSET_PEER_LIMIT ->
                channel.copyBuilder()
                        .peerThrottles(DEFAULT_THROTTLES.copyBuilder().maxMessagePayloadBytes(0))
                        .build();
        };
    }

    private ClprMessagePayload createMessagePayload(
            final Bytes connectorId, final Bytes targetApplication, final Bytes sender, final Bytes messageData) {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(connectorId)
                        .targetApplication(targetApplication)
                        .sender(sender)
                        .messageData(messageData))
                .build();
    }

    private void assertNoStateWrites() {
        verify(messageQueueStore, never()).put(any(), anyLong(), any());
        verify(channelWriteStore, never()).put(any());
        verify(connectorStore, never()).put(any());
    }

    private AtomicReference<ClprChannel> useLiveQueue(
            final ClprChannel initial, final Map<Long, ClprMessageValue> queue) {
        final var channel = new AtomicReference<>(initial);
        final var connector = new AtomicReference<>(createConnector());
        liveConnector = connector;
        given(channelReadStore.getChannel(CHANNEL_ID)).willAnswer(ignored -> channel.get());
        given(connectorStore.getConnector(new ClprConnectorKey(CHANNEL_ID, CONNECTOR_CONTRACT)))
                .willAnswer(ignored -> connector.get());
        given(messageQueueStore.getMessage(eq(CHANNEL_ID), anyLong()))
                .willAnswer(invocation -> queue.get(invocation.<Long>getArgument(1)));
        doAnswer(invocation -> {
                    channel.set(invocation.getArgument(0));
                    return null;
                })
                .when(channelWriteStore)
                .put(any());
        doAnswer(invocation -> {
                    connector.set(invocation.getArgument(0));
                    return null;
                })
                .when(connectorStore)
                .put(any());
        doAnswer(invocation -> {
                    queue.put(invocation.getArgument(1), invocation.getArgument(2));
                    return null;
                })
                .when(messageQueueStore)
                .put(eq(CHANNEL_ID), anyLong(), any());
        return channel;
    }

    private static ClprMessageValue queuedData(final Bytes connectorId) {
        return ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .message(ClprMessage.newBuilder()
                                .connectorId(connectorId)
                                .messageData(Bytes.EMPTY)))
                .build();
    }

    private static ClprMessageValue queuedControl() {
        return ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .control(ClprControlMessage.newBuilder().configUpdate(ClprConfigUpdate.DEFAULT)))
                .build();
    }

    private static ClprMessageValue queuedReply() {
        return ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .messageReply(ClprMessageReply.newBuilder().messageId(1)))
                .build();
    }

    private ClprChannel createChannel(@NonNull final ClprChannelStatus status) {
        return createChannelWithQueue(status, 0, 0);
    }

    private ClprChannel createChannelWithQueue(
            @NonNull final ClprChannelStatus status, final long nextMessageId, final long ackedMessageId) {
        return createChannelWithTimestamp(status, nextMessageId, ackedMessageId, CONFIG_TIMESTAMP);
    }

    private ClprChannel createChannelWithTimestamp(
            @NonNull final ClprChannelStatus status,
            final long nextMessageId,
            final long ackedMessageId,
            final Timestamp lastConfigTimestamp) {
        return ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .chainId("hedera:testnet")
                .serviceAddress(Bytes.EMPTY)
                .status(status)
                .nextMessageId(nextMessageId)
                .ackedMessageId(ackedMessageId)
                .sentRunningHash(INITIAL_RUNNING_HASH)
                .lastConfigTimestamp(lastConfigTimestamp)
                .build();
    }

    private ClprConnector createConnector() {
        return createConnectorWithBalance();
    }

    private ClprConnector createConnectorWithBalance() {
        return ClprConnector.newBuilder()
                .connectorId(SOURCE_CONNECTOR_ADDRESS)
                .channelId(CHANNEL_ID)
                .build();
    }

    private ClprLedgerConfiguration createLedgerConfig(
            final Timestamp timestamp, final int maxPayloadBytes, final int maxQueueDepth) {
        return ClprLedgerConfiguration.newBuilder()
                .timestamp(timestamp)
                .throttles(DEFAULT_THROTTLES
                        .copyBuilder()
                        .maxMessagePayloadBytes(maxPayloadBytes)
                        .maxQueueDepth(maxQueueDepth)
                        .build())
                .build();
    }
}
