// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.hss.signschedule;

import static com.hedera.node.app.service.contract.impl.test.TestHelpers.APPROVED_HEADLONG_ADDRESS;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.B_CONTRACT;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.NON_SYSTEM_LONG_ZERO_ADDRESS;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.OWNER_BESU_ADDRESS;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.SOMEBODY;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.bytesForRedirectScheduleTxn;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.entityIdFactory;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.when;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.ScheduleID;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.SignaturePair;
import com.hedera.hapi.node.state.schedule.Schedule;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.contract.impl.exec.gas.DispatchType;
import com.hedera.node.app.service.contract.impl.exec.metrics.ContractMetrics;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.hss.DispatchForResponseCodeHssCall;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.hss.HssCallAttempt;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.hss.signschedule.SignScheduleTranslator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.hts.mint.MintTranslator;
import com.hedera.node.app.service.contract.impl.exec.utils.SystemContractMethod;
import com.hedera.node.app.service.contract.impl.records.ContractCallStreamBuilder;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallAttemptTestBase;
import com.hedera.node.app.spi.workflows.DispatchOptions;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.config.data.ContractsConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.tuweni.bytes.Bytes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;

class SignScheduleTranslatorTest extends CallAttemptTestBase {

    private static final int TRANSACTION_MAX_BYTES = 6144;

    @Mock
    private HssCallAttempt attempt;

    @Mock
    private Configuration configuration;

    private static final HederaConfig CONFIG_WITH_TRANSACTION_MAX_BYTES = HederaTestConfigBuilder.create()
            .withValue("transaction.maxBytes", TRANSACTION_MAX_BYTES)
            .getOrCreateConfig()
            .getConfigData(HederaConfig.class);

    @Mock
    private ContractsConfig contractsConfig;

    @Mock
    private VerificationStrategy verificationStrategy;

    @Mock
    private TransactionBody transactionBody;

    @Mock
    private AccountID payerId;

    @Mock
    private Schedule schedule;

    @Mock
    private ScheduleID scheduleID;

    @Mock
    private ContractMetrics contractMetrics;

    @Mock
    private ContractCallStreamBuilder recordBuilder;

    @Mock
    private Key key;

    @Captor
    private ArgumentCaptor<Set<Key>> authorizingKeysCaptor;

    private static final Key ecdsaKey = Key.newBuilder()
            .ecdsaSecp256k1(com.hedera.pbj.runtime.io.buffer.Bytes.fromHex(
                    "02b3c641418e89452cd5202adfd4758f459acb8e364f741fd16cd2db79835d39d2"))
            .build();
    private static final Key ed25519 = Key.newBuilder()
            .ed25519(com.hedera.pbj.runtime.io.buffer.Bytes.fromHex(
                    "02b3c641418e89452cd5202adfd4758f459acb8e364f741fd16cd2db79835d39c5"))
            .build();

    private SignScheduleTranslator subject;

    @BeforeEach
    void setUp() {
        subject = new SignScheduleTranslator(systemContractMethodRegistry, contractMetrics);
    }

    void testSignScheduleWithConfigChange(boolean configValue, @NonNull final SystemContractMethod selector) {
        // when:
        attempt = createHssCallAttempt(Bytes.wrap(selector.selector()), false, configuration, List.of(subject));

        // then:
        if (configValue) {
            assertThat(subject.identifyMethod(attempt)).isPresent();
        } else {
            assertThat(subject.identifyMethod(attempt)).isEmpty();
        }
    }

    @Test
    void testMatchesWhenSignScheduleEnabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractSignScheduleEnabled()).willReturn(true);
        testSignScheduleWithConfigChange(true, SignScheduleTranslator.SIGN_SCHEDULE_PROXY);
    }

    @Test
    void testFailsMatchesWhenSignScheduleDisabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractSignScheduleEnabled()).willReturn(false);
        testSignScheduleWithConfigChange(false, SignScheduleTranslator.SIGN_SCHEDULE_PROXY);
    }

    @Test
    void testMatchesWhenAuthorizeScheduleEnabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractAuthorizeScheduleEnabled()).willReturn(true);
        testSignScheduleWithConfigChange(true, SignScheduleTranslator.AUTHORIZE_SCHEDULE);
    }

    @Test
    void testFailsMatchesWhenAuthorizeScheduleDisabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractAuthorizeScheduleEnabled()).willReturn(false);
        testSignScheduleWithConfigChange(false, SignScheduleTranslator.AUTHORIZE_SCHEDULE);
    }

    @Test
    void testMatchesWhenSignScheduleFromContractEnabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractSignScheduleFromContractEnabled()).willReturn(true);
        testSignScheduleWithConfigChange(true, SignScheduleTranslator.SIGN_SCHEDULE);
    }

    @Test
    void testFailsMatchesWhenSignScheduleFromContractDisabled() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractSignScheduleFromContractEnabled()).willReturn(false);
        testSignScheduleWithConfigChange(false, SignScheduleTranslator.SIGN_SCHEDULE);
    }

    @Test
    void testMatchesFailsOnRandomSelector() {
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.systemContractSignScheduleEnabled()).willReturn(true);

        // when:
        attempt = createHssCallAttempt(
                Bytes.wrap(MintTranslator.MINT.selector()), false, configuration, List.of(subject));

        // then:
        assertThat(subject.identifyMethod(attempt)).isEmpty();
    }

    @Test
    void testAttemptForSignScheduleProxy() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(nativeOperations.getAccount(payerId)).willReturn(SOMEBODY);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);

        // when:
        attempt = createHssCallAttempt(
                bytesForRedirectScheduleTxn(
                        SignScheduleTranslator.SIGN_SCHEDULE_PROXY.selector(), NON_SYSTEM_LONG_ZERO_ADDRESS),
                false,
                configuration,
                List.of(subject));

        // then:
        final var call = subject.callFrom(attempt);

        assertThat(call).isInstanceOf(DispatchForResponseCodeHssCall.class);
    }

    @Test
    void testScheduleIdForSignScheduleProxyEthSender() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(nativeOperations.getAccount(payerId)).willReturn(SOMEBODY);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(systemContractOperations.maybeEthSenderKey()).willReturn(key);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);

        // when:
        attempt = createHssCallAttempt(
                bytesForRedirectScheduleTxn(
                        SignScheduleTranslator.SIGN_SCHEDULE_PROXY.selector(), NON_SYSTEM_LONG_ZERO_ADDRESS),
                false,
                configuration,
                List.of(subject));

        // then:
        final var call = subject.callFrom(attempt);

        assertThat(call).isInstanceOf(DispatchForResponseCodeHssCall.class);
    }

    @Test
    void testScheduleIdForWrongSelectorThrows() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);

        // when:
        attempt = createHssCallAttempt(
                bytesForRedirectScheduleTxn(MintTranslator.MINT.selector(), NON_SYSTEM_LONG_ZERO_ADDRESS),
                false,
                configuration,
                List.of(subject));

        // then:
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> subject.callFrom(attempt));
        assertThat(exception.getMessage()).isEqualTo("Unexpected function selector");
    }

    @Test
    void testAttemptForAuthorizeSchedule() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.getAccount(payerId)).willReturn(B_CONTRACT);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(nativeOperations.configuration()).willReturn(HederaTestConfigBuilder.createConfig());
        // when:
        final var input = Bytes.wrapByteBuffer(
                SignScheduleTranslator.AUTHORIZE_SCHEDULE.encodeCall(Tuple.singleton(APPROVED_HEADLONG_ADDRESS)));
        attempt = createHssCallAttempt(input, false, configuration, List.of(subject));

        // then:
        final var call = subject.callFrom(attempt);

        assertThat(call).isInstanceOf(DispatchForResponseCodeHssCall.class);
    }

    @Test
    void testScheduleIdForAuthorizeScheduleDelegatableContractKeys() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.getAccount(payerId)).willReturn(B_CONTRACT);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, true, nativeOperations))
                .willReturn(verificationStrategy);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(nativeOperations.configuration()).willReturn(HederaTestConfigBuilder.createConfig());

        // when:
        final var input = Bytes.wrapByteBuffer(
                SignScheduleTranslator.AUTHORIZE_SCHEDULE.encodeCall(Tuple.singleton(APPROVED_HEADLONG_ADDRESS)));
        attempt = createHssCallAttempt(input, true, configuration, List.of(subject));

        // then:
        final var call = subject.callFrom(attempt);

        assertThat(call).isInstanceOf(DispatchForResponseCodeHssCall.class);
    }

    @Test
    void testGasRequirement() {
        long expectedGas = 1000L;
        when(gasCalculator.gasRequirement(transactionBody, DispatchType.SCHEDULE_SIGN, payerId, null))
                .thenReturn(expectedGas);

        long gas =
                SignScheduleTranslator.gasRequirement(transactionBody, gasCalculator, mockEnhancement(), payerId, null);

        assertEquals(expectedGas, gas);
    }

    @Test
    void testGasRequirementWithSignatureMap() {
        long expectedGas = 1_000_000L;
        final var signatureMap = SignatureMap.newBuilder()
                .sigPair(List.of(SignaturePair.newBuilder()
                        .pubKeyPrefix(ed25519.ed25519OrThrow())
                        .ed25519(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(randomBytes(64)))
                        .build()))
                .build();
        when(gasCalculator.gasRequirement(transactionBody, DispatchType.SCHEDULE_SIGN, payerId, signatureMap))
                .thenReturn(expectedGas);

        long gas = SignScheduleTranslator.gasRequirement(
                transactionBody, gasCalculator, mockEnhancement(), payerId, signatureMap);

        assertEquals(expectedGas, gas);
    }

    @Test
    void testBodyFor() {
        // then:
        final var body = subject.bodyFor(scheduleID);

        assertThat(body.hasScheduleSign()).isTrue();
        assertThat(body.scheduleSignOrThrow().scheduleID()).isEqualTo(scheduleID);
    }

    @Test
    void testScheduleIdForSignScheduleProxy() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);

        // when:
        attempt = createHssCallAttempt(
                bytesForRedirectScheduleTxn(
                        SignScheduleTranslator.SIGN_SCHEDULE_PROXY.selector(), NON_SYSTEM_LONG_ZERO_ADDRESS),
                false,
                configuration,
                List.of(subject));

        // then:
        final var returnedScheduleId = subject.scheduleIdFor(attempt);
        assertThat(returnedScheduleId).isEqualTo(scheduleID);
    }

    @Test
    void testScheduleIdForAuthorizeSchedule() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);

        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.AUTHORIZE_SCHEDULE.encodeCall(
                        Tuple.singleton(APPROVED_HEADLONG_ADDRESS))),
                false,
                configuration,
                List.of(subject));

        final var returnedScheduleId = subject.scheduleIdFor(attempt);
        assertThat(returnedScheduleId).isEqualTo(scheduleID);
    }

    @Test
    void testCallFromSignScheduleWithEmptySignatureMapResolvesScheduleId() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);

        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, new byte[0]))),
                false,
                configuration,
                List.of(subject));

        assertThat(authorizingKeysFor(attempt)).isEmpty();
    }

    @Test
    void testGetKeysForSignScheduleWhenVerified() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);
        given(signatureVerifier.verifySignature(any(), any(), any(), any(), any()))
                .willReturn(true);

        final var sigMapBytes = getSigMapKnownKeyTypeBytes(296, 1, 1);
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        assertThat(authorizingKeysFor(attempt)).contains(ecdsaKey).contains(ed25519);
    }

    @Test
    void testCallFromSignScheduleThreadsSignatureMapIntoGasRequirement() throws Exception {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);
        given(signatureVerifier.verifySignature(any(), any(), any(), any(), any()))
                .willReturn(true);

        final var sigMapBytes = getSigMapKnownKeyTypeBytes(296, 1, 1);
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        final var expectedSignatureMap = SignatureMap.PROTOBUF.parseStrict(sigMapBytes);
        final var expectedBody = subject.bodyFor(scheduleID);
        final var expectedGas = 1_450_495L;
        given(gasCalculator.gasRequirement(expectedBody, DispatchType.SCHEDULE_SIGN, payerId, expectedSignatureMap))
                .willReturn(expectedGas);
        given(systemContractOperations.dispatch(
                        eq(expectedBody),
                        eq(verificationStrategy),
                        eq(payerId),
                        eq(ContractCallStreamBuilder.class),
                        any(),
                        eq(DispatchOptions.UsePresetTxnId.NO)))
                .willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(ResponseCodeEnum.SUCCESS);

        final var call = subject.callFrom(attempt);
        final var pricedResult = call.execute(frame);

        assertEquals(expectedGas, pricedResult.fullResult().gasRequirement());
    }

    @Test
    void testCallFromSignScheduleProxyPassesNullSignatureMapToGasRequirement() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(nativeOperations.getAccount(payerId)).willReturn(SOMEBODY);
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);

        attempt = createHssCallAttempt(
                bytesForRedirectScheduleTxn(
                        SignScheduleTranslator.SIGN_SCHEDULE_PROXY.selector(), NON_SYSTEM_LONG_ZERO_ADDRESS),
                false,
                configuration,
                List.of(subject));

        final var expectedBody = subject.bodyFor(scheduleID);
        final var expectedGas = 1000L;
        given(gasCalculator.gasRequirement(expectedBody, DispatchType.SCHEDULE_SIGN, payerId, null))
                .willReturn(expectedGas);
        given(systemContractOperations.dispatch(
                        eq(expectedBody),
                        eq(verificationStrategy),
                        eq(payerId),
                        eq(ContractCallStreamBuilder.class),
                        any(),
                        eq(DispatchOptions.UsePresetTxnId.NO)))
                .willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(ResponseCodeEnum.SUCCESS);

        final var call = subject.callFrom(attempt);
        final var pricedResult = call.execute(frame);

        assertEquals(expectedGas, pricedResult.fullResult().gasRequirement());
    }

    @Test
    void testGetKeysForSignScheduleWhenNotVerified() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);
        given(signatureVerifier.verifySignature(any(), any(), any(), any(), any()))
                .willReturn(false);

        final var sigMapBytes = getSigMapKnownKeyTypeBytes(296, 1, 1);
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        assertThat(authorizingKeysFor(attempt)).isEmpty();
    }

    @Test
    void testGetKeysForSignScheduleThrowsWhenWrongChainId() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);

        // Signatures are EIP-155 encoded for chain ID 396 while the node is configured for 296
        final var sigMapBytes = getSigMapKnownKeyTypeBytes(396, 1, 1);
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        HandleException exception = assertThrows(HandleException.class, () -> subject.callFrom(attempt));
        assertThat(exception.getStatus()).isEqualTo(ResponseCodeEnum.INVALID_TRANSACTION_BODY);
    }

    @Test
    void testGetKeysForSignScheduleWhenUnknownKeyType() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(ContractsConfig.class)).willReturn(contractsConfig);
        given(contractsConfig.chainId()).willReturn(296);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);

        final var sigMapBytes = getSigMapUnknownKeyTypeBytes();
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        assertThat(authorizingKeysFor(attempt)).isEmpty();
    }

    @Test
    void testGetKeysForSignScheduleMaxSize() {
        given(nativeOperations.getSchedule(any(ScheduleID.class))).willReturn(schedule);
        given(nativeOperations.entityIdFactory()).willReturn(entityIdFactory);
        given(schedule.scheduleId()).willReturn(scheduleID);
        given(configuration.getConfigData(HederaConfig.class)).willReturn(CONFIG_WITH_TRANSACTION_MAX_BYTES);

        final var sigMapBytes = getSigMapKnownKeyTypeBytes(296, 31, 31);
        attempt = createHssCallAttempt(
                Bytes.wrapByteBuffer(SignScheduleTranslator.SIGN_SCHEDULE.encodeCall(
                        Tuple.of(APPROVED_HEADLONG_ADDRESS, sigMapBytes.toByteArray()))),
                false,
                configuration,
                List.of(subject));

        HandleException exception = assertThrows(HandleException.class, () -> subject.callFrom(attempt));
        assertThat(exception.getStatus()).isEqualTo(ResponseCodeEnum.INVALID_TRANSACTION_BODY);
    }

    /**
     * Drives a {@code signSchedule(address,bytes)} attempt through the production {@code callFrom} path and
     * returns the authorizing key set the resulting call hands to the dispatch.
     */
    private Set<Key> authorizingKeysFor(@NonNull final HssCallAttempt attempt) {
        given(addressIdConverter.convertSender(OWNER_BESU_ADDRESS)).willReturn(payerId);
        given(verificationStrategies.activatingOnlyContractKeysFor(OWNER_BESU_ADDRESS, false, nativeOperations))
                .willReturn(verificationStrategy);
        given(systemContractOperations.dispatch(
                        eq(subject.bodyFor(scheduleID)),
                        eq(verificationStrategy),
                        eq(payerId),
                        eq(ContractCallStreamBuilder.class),
                        authorizingKeysCaptor.capture(),
                        eq(DispatchOptions.UsePresetTxnId.NO)))
                .willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(ResponseCodeEnum.SUCCESS);

        subject.callFrom(attempt).execute(frame);

        return authorizingKeysCaptor.getValue();
    }

    private static com.hedera.pbj.runtime.io.buffer.Bytes getSigMapKnownKeyTypeBytes(
            final int chainId, final int ecdsaKeysCount, final int ed25519KeysCount) {
        final var signatureEcdsa = randomBytes(66);

        int v = 35 + (chainId * 2);
        signatureEcdsa[65] = (byte) (v & 0xFF);
        v >>= 8;
        signatureEcdsa[64] = (byte) (v & 0xFF);

        final var signatureEd = randomBytes(64);
        final var sigMap = SignatureMap.newBuilder()
                .sigPair(Stream.concat(
                                IntStream.range(0, ecdsaKeysCount)
                                        .mapToObj(_ -> SignaturePair.newBuilder()
                                                .pubKeyPrefix(ecdsaKey.ecdsaSecp256k1OrThrow())
                                                .ecdsaSecp256k1(
                                                        com.hedera.pbj.runtime.io.buffer.Bytes.wrap(signatureEcdsa))
                                                .build()),
                                IntStream.range(0, ed25519KeysCount)
                                        .mapToObj(_ -> SignaturePair.newBuilder()
                                                .pubKeyPrefix(ed25519.ed25519OrThrow())
                                                .ed25519(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(signatureEd))
                                                .build()))
                        .toList())
                .build();

        return SignatureMap.PROTOBUF.toBytes(sigMap);
    }

    private static com.hedera.pbj.runtime.io.buffer.Bytes getSigMapUnknownKeyTypeBytes() {
        final var signatureEcdsa = randomBytes(64);
        final var sigMap = SignatureMap.newBuilder()
                .sigPair(List.of(SignaturePair.newBuilder()
                        .pubKeyPrefix(ecdsaKey.ecdsaSecp256k1OrThrow())
                        .rsa3072(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(signatureEcdsa))
                        .build()))
                .build();

        return SignatureMap.PROTOBUF.toBytes(sigMap);
    }

    public static byte[] randomBytes(@NonNull final Random r, int length) {
        byte[] ret = new byte[length];
        r.nextBytes(ret);
        return ret;
    }

    public static byte[] randomBytes(int length) {
        return randomBytes(new Random(), length);
    }
}
