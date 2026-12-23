// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_CLPR_CONFIGURATION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CLPR_SERVICE_ADDRESS;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.node.app.spi.fixtures.Assertions.assertThrowsPreCheck;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mock.Strictness.LENIENT;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.node.clpr.ClprUpdateLedgerConfigurationTransactionBody;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.clpr.impl.WritableLedgerConfigurationStore;
import com.hedera.node.app.service.clpr.impl.handlers.ClprUpdateLedgerConfigurationHandler;
import com.hedera.node.app.spi.store.StoreFactory;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.test.fixtures.FunctionWritableSingletonState;
import com.swirlds.state.test.fixtures.MapWritableStates;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprUpdateLedgerConfigurationHandlerTest {

    @Mock(strictness = LENIENT)
    private HandleContext handleContext;

    @Mock(strictness = LENIENT)
    private PureChecksContext pureChecksContext;

    @Mock(strictness = LENIENT)
    private StoreFactory storeFactory;

    @Mock(strictness = LENIENT)
    private WritableLedgerConfigurationStore configStore;

    private ClprUpdateLedgerConfigurationHandler subject;

    private static final Instant CONSENSUS_NOW = Instant.ofEpochSecond(1_234_567L, 890);
    private static final String CHAIN_ID = "hiero:unit";
    private static final int PROTOCOL_VERSION = 1;
    private static final Bytes LEDGER_ID = Bytes.wrap(new byte[] {0x11, 0x22, 0x33, 0x44});
    private static final long MAX_GAS_PER_TRANSACTION = 15_000_000L;
    private static final long MAX_GAS_PER_SEC = 8_000_000L;

    @BeforeEach
    void setUp() {
        subject = new ClprUpdateLedgerConfigurationHandler();
        given(handleContext.historyLedgerId()).willReturn(Bytes.EMPTY);
    }

    @Test
    @DisplayName("should reject transaction body with no configuration")
    void rejectsMissingConfiguration() {
        final var txnBody = TransactionBody.newBuilder()
                .clprUpdateLedgerConfiguration(ClprUpdateLedgerConfigurationTransactionBody.newBuilder()
                        .build())
                .build();
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_TRANSACTION_BODY);
    }

    @Test
    @DisplayName("should reject configuration with zero max_messages_per_bundle")
    void rejectsZeroMaxMessagesPerBundle() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxMessagesPerBundle(0).build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with zero max_message_payload_bytes")
    void rejectsZeroMaxPayloadBytes() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxMessagePayloadBytes(0).build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with zero max_queue_depth")
    void rejectsZeroMaxQueueDepth() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxQueueDepth(0).build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with zero max_gas_per_message")
    void rejectsZeroMaxGasPerMessage() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxGasPerMessage(0).build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with zero max_sync_bytes")
    void rejectsZeroMaxSyncBytes() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxSyncBytes(0).build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject max_sync_bytes not larger than max_message_payload_bytes")
    void rejectsMaxSyncBytesNotLargerThanPayloadBytes() {
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder()
                        .maxMessagePayloadBytes(65_536)
                        .maxSyncBytes(65_536L)
                        .build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject max_sync_bytes below the deadlock-guard floor (spec §1.1)")
    void rejectsMaxSyncBytesBelowDeadlockGuardFloor() {
        // maxSyncBytes only just exceeds maxMessagePayloadBytes — not enough room for the proof
        // envelope, so the first oversized message would stall the Channel. Floor is
        // maxMessagePayloadBytes + 65_536.
        final var config = validConfigBuilder()
                .throttles(validThrottlesBuilder()
                        .maxMessagePayloadBytes(65_536)
                        .maxSyncBytes(65_537L)
                        .build())
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with default (all-zero) throttles")
    void rejectsDefaultThrottles() {
        final var config = validConfigBuilder().throttles(ClprThrottles.DEFAULT).build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should reject configuration with no throttles specified")
    void rejectsNoThrottles() {
        final var config = ClprLedgerConfiguration.newBuilder()
                .chainId(CHAIN_ID)
                .serviceAddress(CLPR_SERVICE_ADDRESS)
                .build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should accept valid configuration in pureChecks")
    void acceptsValidConfiguration() throws PreCheckException {
        final var config = validConfigBuilder().build();
        final var txnBody = txnBodyWith(config);
        given(pureChecksContext.body()).willReturn(txnBody);

        subject.pureChecks(pureChecksContext);
        // No exception means success
    }

    @ParameterizedTest
    @MethodSource("nonCanonicalServiceAddresses")
    @DisplayName("should reject a service_address other than the CLPR system contract address")
    void rejectsNonCanonicalServiceAddress(final Bytes serviceAddress) {
        final var config = validConfigBuilder().serviceAddress(serviceAddress).build();
        given(pureChecksContext.body()).willReturn(txnBodyWith(config));

        assertThrowsPreCheck(() -> subject.pureChecks(pureChecksContext), INVALID_CLPR_CONFIGURATION);
    }

    @Test
    @DisplayName("should accept the CLPR system contract address as service_address")
    void acceptsCanonicalServiceAddress() throws PreCheckException {
        final var config =
                validConfigBuilder().serviceAddress(CLPR_SERVICE_ADDRESS).build();
        given(pureChecksContext.body()).willReturn(txnBodyWith(config));

        subject.pureChecks(pureChecksContext);
    }

    @Test
    @DisplayName("should accept an omitted service_address")
    void acceptsEmptyServiceAddress() throws PreCheckException {
        final var config = validConfigBuilder().serviceAddress(Bytes.EMPTY).build();
        given(pureChecksContext.body()).willReturn(txnBodyWith(config));

        subject.pureChecks(pureChecksContext);
    }

    @Test
    @DisplayName("should reject when CLPR is not enabled")
    void rejectsWhenNotEnabled() {
        final var configuration = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", false)
                .getOrCreateConfig();
        setupHandleContext(configuration);

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(new org.assertj.core.api.Condition<>(
                        e -> ((HandleException) e).getStatus() == CLPR_NOT_ENABLED, "CLPR_NOT_ENABLED"));
    }

    @Test
    @DisplayName("should update configuration preserving immutable fields from genesis")
    void updatesConfigurationPreservingImmutableFields() {
        final var configuration =
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig();
        setupHandleContext(configuration);

        final var newConfig = validConfigBuilder().build();
        final var txnBody = txnBodyWith(newConfig);
        given(handleContext.body()).willReturn(txnBody);

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        final var saved = captor.getValue();
        // Immutable fields come from the existing (genesis) configuration
        assertThat(saved.protocolVersion()).isEqualTo(PROTOCOL_VERSION);
        assertThat(saved.chainId()).isEqualTo(CHAIN_ID);
        // Mutable fields come from the supplied configuration
        assertThat(saved.serviceAddress()).isEqualTo(CLPR_SERVICE_ADDRESS);
        assertThat(saved.timestamp().seconds()).isEqualTo(1_234_567L);
        assertThat(saved.timestamp().nanos()).isEqualTo(890);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("should reject max_gas_per_message above the effective max gas per transaction without storing it")
    void rejectsMaxGasPerMessageAboveEffectiveMaxGasPerTransaction(final boolean throttleByGas) {
        setupHandleContext(configWithGasLimits(throttleByGas));
        final var newConfig = validConfigBuilder()
                .throttles(validThrottlesBuilder()
                        .maxGasPerMessage(effectiveMaxGasPerTransaction(throttleByGas) + 1)
                        .build())
                .build();
        given(handleContext.body()).willReturn(txnBodyWith(newConfig));

        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .extracting(e -> ((HandleException) e).getStatus())
                .isEqualTo(INVALID_CLPR_CONFIGURATION);
        verify(configStore, never()).put(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("should store max_gas_per_message equal to the effective max gas per transaction")
    void storesMaxGasPerMessageEqualToEffectiveMaxGasPerTransaction(final boolean throttleByGas) {
        setupHandleContext(configWithGasLimits(throttleByGas));
        final var throttles = validThrottlesBuilder()
                .maxGasPerMessage(effectiveMaxGasPerTransaction(throttleByGas))
                .build();
        given(handleContext.body())
                .willReturn(
                        txnBodyWith(validConfigBuilder().throttles(throttles).build()));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        assertThat(captor.getValue().throttles()).isEqualTo(throttles);
    }

    @Test
    @DisplayName("should default an omitted service_address to the CLPR system contract address")
    void defaultsOmittedServiceAddressToClprSystemContractAddress() {
        final var configuration =
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig();
        setupHandleContext(configuration);

        final var newConfig = validConfigBuilder().serviceAddress(Bytes.EMPTY).build();
        given(handleContext.body()).willReturn(txnBodyWith(newConfig));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        assertThat(captor.getValue().serviceAddress()).isEqualTo(CLPR_SERVICE_ADDRESS);
    }

    @Test
    @DisplayName("should populate initial_trust_anchor from consensus history")
    void populatesTrustAnchorFromConsensusHistory() {
        final var configuration =
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig();
        setupHandleContext(configuration);
        given(handleContext.historyLedgerId()).willReturn(LEDGER_ID);

        final var newConfig = validConfigBuilder().build();
        given(handleContext.body()).willReturn(txnBodyWith(newConfig));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        final var saved = captor.getValue();
        assertThat(saved.initialTrustAnchor()).isEqualTo(LEDGER_ID);
        assertThat(saved.initialTrustAnchorId()).isEqualTo(LEDGER_ID);
    }

    @Test
    @DisplayName("should preserve existing initial_trust_anchor when ledger_id is not yet available")
    void preservesExistingTrustAnchorWhenLedgerIdEmpty() {
        final var configuration =
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig();
        final var priorAnchor = Bytes.wrap(new byte[] {0x55, 0x66});
        final var existing = ClprLedgerConfiguration.newBuilder()
                .chainId(CHAIN_ID)
                .protocolVersion(PROTOCOL_VERSION)
                .initialTrustAnchor(priorAnchor)
                .initialTrustAnchorId(priorAnchor)
                .build();
        given(handleContext.configuration()).willReturn(configuration);
        given(handleContext.storeFactory()).willReturn(storeFactory);
        given(storeFactory.writableStore(WritableLedgerConfigurationStore.class))
                .willReturn(configStore);
        given(configStore.getConfiguration()).willReturn(existing);
        given(handleContext.consensusNow()).willReturn(CONSENSUS_NOW);
        given(handleContext.historyLedgerId()).willReturn(Bytes.EMPTY);

        final var newConfig = validConfigBuilder().build();
        given(handleContext.body()).willReturn(txnBodyWith(newConfig));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        final var saved = captor.getValue();
        assertThat(saved.initialTrustAnchor()).isEqualTo(priorAnchor);
        assertThat(saved.initialTrustAnchorId()).isEqualTo(priorAnchor);
    }

    @Test
    void doesNotUseConfiguredOrSuppliedAnchorBeforeHistoryLedgerIdExists() {
        final var configuration = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", true)
                .withValue("ledger.id", "0x03")
                .getOrCreateConfig();
        setupHandleContext(configuration);
        given(handleContext.ledgerId()).willReturn(Bytes.fromHex("03"));
        given(handleContext.body())
                .willReturn(txnBodyWith(validConfigBuilder()
                        .initialTrustAnchor(LEDGER_ID)
                        .initialTrustAnchorId(LEDGER_ID)
                        .build()));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(captor.capture());
        assertThat(captor.getValue().initialTrustAnchor()).isEqualTo(Bytes.EMPTY);
        assertThat(captor.getValue().initialTrustAnchorId()).isEqualTo(Bytes.EMPTY);
        verify(handleContext, never()).ledgerId();
    }

    @ParameterizedTest
    @CsvSource({
        "5,2,10,false",
        "5,5,10,true",
        "5,6,10,true",
        "5,10,10,true",
        "5,11,10,false",
        "5,5,3,true",
        "5,6,3,false",
        "5,3,3,false",
        "1,1,1,true",
        "10000,2147483647,10000,false",
        "2147483647,2147483647,10000,true"
    })
    void adminQueueCreditIsExpandOnlyWithinGrowthCeiling(
            final int current, final int requested, final int ceiling, final boolean accepted) {
        setupHandleContext(HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", true)
                .withValue("clpr.maxQueueDepthCeiling", ceiling)
                .getOrCreateConfig());
        final var oldConfig = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxQueueDepth(current))
                .build();
        final var configValue = new AtomicReference<>(oldConfig);
        final var configState = new FunctionWritableSingletonState<>(
                LEDGER_CONFIGURATION_STATE_ID, "CONFIG", configValue::get, configValue::set);
        final var states = MapWritableStates.builder().state(configState).build();
        final var realStore = new WritableLedgerConfigurationStore(states);
        given(storeFactory.writableStore(WritableLedgerConfigurationStore.class))
                .willReturn(realStore);
        given(handleContext.body())
                .willReturn(txnBodyWith(validConfigBuilder()
                        .throttles(validThrottlesBuilder().maxQueueDepth(requested))
                        .build()));

        if (accepted) {
            subject.handle(handleContext);
            assertThat(realStore.getConfiguration().throttlesOrThrow().maxQueueDepth())
                    .isEqualTo(requested);
            assertThat(realStore.getConfiguration().timestampOrThrow().seconds())
                    .isEqualTo(CONSENSUS_NOW.getEpochSecond());
        } else {
            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOfSatisfying(
                            HandleException.class,
                            failure -> assertThat(failure.getStatus()).isEqualTo(INVALID_CLPR_CONFIGURATION));
            // Rejection must precede changes to timestamp, anchors, or any configuration field.
            assertThat(realStore.getConfiguration()).isEqualTo(oldConfig);
            assertThat(configState.isModified()).isFalse();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "65534,1048576,100,false",
        "65536,1048575,100,false",
        "65536,1048576,99,false",
        "65537,1048577,99,false",
        "65536,1048577,101,true",
        "65537,1048577,101,false",
        "65536,4194305,101,false",
        "65536,1048577,1001,false"
    })
    void adminProtectsPreviouslyAdvertisedDeliveryLimits(
            final int payload, final long sync, final int count, final boolean accepted) {
        setupHandleContext(
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig());
        final var current = validConfigBuilder()
                .throttles(validThrottlesBuilder().maxMessagePayloadBytes(65_535))
                .build();
        given(configStore.getConfiguration()).willReturn(current);
        final var requested = current.throttlesOrThrow()
                .copyBuilder()
                .maxMessagePayloadBytes(payload)
                .maxSyncBytes(sync)
                .maxMessagesPerBundle(count)
                .build();
        given(handleContext.body())
                .willReturn(
                        txnBodyWith(current.copyBuilder().throttles(requested).build()));
        if (accepted) {
            subject.handle(handleContext);
            final var saved = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
            verify(configStore).put(saved.capture());
            assertThat(saved.getValue().throttles()).isEqualTo(requested);
        } else {
            assertThatThrownBy(() -> subject.handle(handleContext))
                    .isInstanceOfSatisfying(
                            HandleException.class,
                            e -> assertThat(e.getStatus()).isEqualTo(INVALID_CLPR_CONFIGURATION));
            verify(configStore, never()).put(any());
        }
    }

    @Test
    void adminCanRetainLegacyDeliveryLimitsAboveAllThreeCeilings() {
        setupHandleContext(
                HederaTestConfigBuilder.create().withValue("clpr.enabled", true).getOrCreateConfig());
        final var legacy = validThrottlesBuilder()
                .maxMessagePayloadBytes(131_072)
                .maxSyncBytes(8_388_608L)
                .maxMessagesPerBundle(2000)
                .build();
        final var current = validConfigBuilder().throttles(legacy).build();
        given(configStore.getConfiguration()).willReturn(current);
        given(handleContext.body()).willReturn(txnBodyWith(current));
        subject.handle(handleContext);
        final var saved = ArgumentCaptor.forClass(ClprLedgerConfiguration.class);
        verify(configStore).put(saved.capture());
        assertThat(saved.getValue().throttles()).isEqualTo(legacy);
    }

    // --- Helpers ---

    private void setupHandleContext(final Configuration configuration) {
        final var existing = genesisConfig();
        given(handleContext.configuration()).willReturn(configuration);
        given(handleContext.storeFactory()).willReturn(storeFactory);
        given(storeFactory.writableStore(WritableLedgerConfigurationStore.class))
                .willReturn(configStore);
        given(configStore.getConfiguration()).willReturn(existing);
        given(handleContext.consensusNow()).willReturn(CONSENSUS_NOW);
    }

    private static Configuration configWithGasLimits(final boolean throttleByGas) {
        return HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", true)
                .withValue("contracts.maxGasPerTransaction", MAX_GAS_PER_TRANSACTION)
                .withValue("contracts.maxGasPerSec", MAX_GAS_PER_SEC)
                .withValue("contracts.throttle.throttleByGas", throttleByGas)
                .getOrCreateConfig();
    }

    /** The gas throttle lowers the EVM's per-transaction limit to {@code contracts.maxGasPerSec}. */
    private static long effectiveMaxGasPerTransaction(final boolean throttleByGas) {
        return throttleByGas ? MAX_GAS_PER_SEC : MAX_GAS_PER_TRANSACTION;
    }

    private static ClprLedgerConfiguration genesisConfig() {
        return ClprLedgerConfiguration.newBuilder()
                .chainId(CHAIN_ID)
                .protocolVersion(PROTOCOL_VERSION)
                .build();
    }

    private static TransactionBody txnBodyWith(final ClprLedgerConfiguration config) {
        return TransactionBody.newBuilder()
                .clprUpdateLedgerConfiguration(ClprUpdateLedgerConfigurationTransactionBody.newBuilder()
                        .configuration(config)
                        .build())
                .build();
    }

    private static Stream<Bytes> nonCanonicalServiceAddresses() {
        return Stream.of(
                // Not an EVM address at all
                Bytes.wrap(new byte[] {0, 0, 1}),
                // A 20-byte EVM address, but not the CLPR system contract's (0x16f, not 0x16e)
                Bytes.fromHex("000000000000000000000000000000000000016f"));
    }

    private static ClprLedgerConfiguration.Builder validConfigBuilder() {
        return ClprLedgerConfiguration.newBuilder()
                .chainId(CHAIN_ID)
                .serviceAddress(CLPR_SERVICE_ADDRESS)
                .throttles(validThrottlesBuilder().build());
    }

    private static ClprThrottles.Builder validThrottlesBuilder() {
        return ClprThrottles.newBuilder()
                .maxMessagesPerBundle(100)
                .maxMessagePayloadBytes(65536)
                .maxGasPerMessage(150_000L)
                .maxQueueDepth(1000)
                .maxSyncBytes(1_048_576L);
    }
}
