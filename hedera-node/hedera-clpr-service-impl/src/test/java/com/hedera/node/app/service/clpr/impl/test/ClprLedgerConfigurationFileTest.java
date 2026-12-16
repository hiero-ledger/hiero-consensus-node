// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.impl.ClprLedgerConfigurationFile;
import com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.swirlds.config.api.Configuration;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClprLedgerConfigurationFileTest {
    /** The current throttles in the bundled resource. */
    private static final ClprThrottles BUNDLED_THROTTLES = ClprThrottles.newBuilder()
            .maxMessagesPerBundle(17)
            .maxMessagePayloadBytes(65_536)
            .maxGasPerMessage(15_000_000L)
            .maxQueueDepth(10_000)
            .maxSyncBytes(4_194_304L)
            .maxPeerEndpoints(100)
            .build();

    /** The bundled throttles with every delivery limit at its hard cap. */
    private static final ClprThrottles CAPPED_THROTTLES = BUNDLED_THROTTLES
            .copyBuilder()
            .maxMessagesPerBundle(ClprThrottlesValidator.MAX_MESSAGES_PER_BUNDLE)
            .build();

    private static final ClprThrottles CUSTOM_THROTTLES = BUNDLED_THROTTLES
            .copyBuilder()
            .maxMessagesPerBundle(500)
            .maxQueueDepth(20_000)
            .maxPeerEndpoints(0)
            .build();

    private static final long MAX_GAS_PER_TRANSACTION = 15_000_000L;
    private static final long MAX_GAS_PER_SEC = 8_000_000L;

    /** Throttles within the delivery ceilings whose max_gas_per_message exceeds both gas limits. */
    private static final ClprThrottles OVER_GAS_THROTTLES =
            BUNDLED_THROTTLES.copyBuilder().maxGasPerMessage(20_000_000L).build();

    @TempDir
    private Path tempDir;

    @Test
    void parsesThrottlesInDocumentedFormat() {
        final var json = """
                {
                  "throttles": {
                    "maxMessagesPerBundle": 500,
                    "maxMessagePayloadBytes": 65536,
                    "maxGasPerMessage": 15000000,
                    "maxQueueDepth": 20000,
                    "maxSyncBytes": 4194304
                  }
                }
                """;

        assertThat(ClprLedgerConfigurationFile.parse(streamOf(json))).isEqualTo(CUSTOM_THROTTLES);
    }

    @Test
    void parsesThrottlesWrittenByPbj() {
        assertThat(ClprLedgerConfigurationFile.parse(streamOf(jsonOf(CUSTOM_THROTTLES))))
                .isEqualTo(CUSTOM_THROTTLES);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "not json",
                "{\"throttles\": {\"maxMessagesPerBundle\": 500, \"unknownField\": 1}}",
                "{\"unknownField\": 1}",
                "{}",
            })
    void rejectsMalformedOrMissingThrottles(final String json) {
        assertThatThrownBy(() -> ClprLedgerConfigurationFile.parse(streamOf(json)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"maxPeerEndpoint\": 5", "\"unknownField\": 1"})
    void rejectsUnknownFieldInOtherwiseValidThrottles(final String unknownField) {
        final var json = "{\"throttles\": {\"maxMessagesPerBundle\": 500, \"maxMessagePayloadBytes\": 65536,"
                + " \"maxGasPerMessage\": 15000000, \"maxQueueDepth\": 20000, \"maxSyncBytes\": 4194304, "
                + unknownField + "}}";

        assertThatThrownBy(() -> ClprLedgerConfigurationFile.parse(streamOf(json)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed CLPR ledger configuration");
    }

    @Test
    void rejectsNonThrottleFields() {
        final var withChainId = ClprLedgerConfiguration.newBuilder()
                .chainId("eip155:1")
                .throttles(CUSTOM_THROTTLES)
                .build();
        final var withTimestamp = ClprLedgerConfiguration.newBuilder()
                .timestamp(Timestamp.newBuilder().seconds(1L).build())
                .throttles(CUSTOM_THROTTLES)
                .build();
        final var withProtocolVersion = ClprLedgerConfiguration.newBuilder()
                .protocolVersion(2)
                .throttles(CUSTOM_THROTTLES)
                .build();

        for (final var config : new ClprLedgerConfiguration[] {withChainId, withTimestamp, withProtocolVersion}) {
            assertThatThrownBy(() ->
                            ClprLedgerConfigurationFile.parse(streamOf(ClprLedgerConfiguration.JSON.toJSON(config))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("may only set throttles");
        }
    }

    @Test
    void rejectsInvalidThrottles() {
        final var zeroQueueDepth =
                CUSTOM_THROTTLES.copyBuilder().maxQueueDepth(0).build();

        assertThatThrownBy(() -> ClprLedgerConfigurationFile.parse(streamOf(jsonOf(zeroQueueDepth))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid CLPR throttles");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mainnet", "testnet", "previewnet"})
    void networkUpgradeFileAppliesTheBundledThrottles(final String network) throws IOException {
        // Networks with CLPR state keep their stored throttles until an upgrade applies this file, which must match
        // what genesis seeds
        try (final var in = Files.newInputStream(
                Path.of("..", "configuration", network, "upgrade", "clprLedgerConfiguration.json"))) {
            assertThat(ClprLedgerConfigurationFile.parse(in)).isEqualTo(BUNDLED_THROTTLES);
        }
    }

    @Test
    void initialThrottlesUseBundledResourceWithoutFile() {
        final var config = configWithFile(tempDir.resolve("missing.json"), 15_000_000L);

        assertThat(ClprLedgerConfigurationFile.initialThrottles(config)).isEqualTo(BUNDLED_THROTTLES);
    }

    @Test
    void initialThrottlesUseValidFile() throws IOException {
        final var file = writeFile(jsonOf(CUSTOM_THROTTLES));

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithFile(file, 15_000_000L)))
                .isEqualTo(CUSTOM_THROTTLES);
    }

    @Test
    void genesisCapsAllThreeDeliveryLimitsBeforeAdvertisingThem() throws IOException {
        final var large = CAPPED_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(131_072)
                .maxSyncBytes(8_388_608L)
                .maxMessagesPerBundle(2000)
                .build();
        final var config = configWithFile(writeFile(jsonOf(large)), 15_000_000L);
        assertThat(ClprLedgerConfigurationFile.initialThrottles(config)).isEqualTo(CAPPED_THROTTLES);
    }

    @Test
    void initialThrottlesCapGasAtMaxGasPerTransaction() throws IOException {
        final var file = writeFile(jsonOf(CUSTOM_THROTTLES));

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithFile(file, 1_000_000L)))
                .isEqualTo(CUSTOM_THROTTLES
                        .copyBuilder()
                        .maxGasPerMessage(1_000_000L)
                        .build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initialThrottlesCapGasAtEffectiveMaxGasPerTransaction(final boolean throttleByGas) throws IOException {
        final var file = writeFile(jsonOf(OVER_GAS_THROTTLES));

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithGasLimits(file, throttleByGas)))
                .isEqualTo(OVER_GAS_THROTTLES
                        .copyBuilder()
                        .maxGasPerMessage(effectiveMaxGasPerTransaction(throttleByGas))
                        .build());
    }

    @Test
    void initialThrottlesCapGasAtMaxGasPerTransactionWhenEffectiveLimitIsZero() throws IOException {
        final var file = writeFile(jsonOf(OVER_GAS_THROTTLES));

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithGasLimits(file, true, 0L)))
                .isEqualTo(OVER_GAS_THROTTLES
                        .copyBuilder()
                        .maxGasPerMessage(MAX_GAS_PER_TRANSACTION)
                        .build());
    }

    @Test
    void initialThrottlesKeepGasWhenMaxGasPerTransactionIsZero() throws IOException {
        final var file = writeFile(jsonOf(OVER_GAS_THROTTLES));

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithFile(file, 0L)))
                .isEqualTo(OVER_GAS_THROTTLES);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // Malformed JSON
                "not json",
                // Unknown field in otherwise valid throttles
                "{\"throttles\": {\"maxMessagesPerBundle\": 500, \"maxMessagePayloadBytes\": 65536,"
                        + " \"maxGasPerMessage\": 15000000, \"maxQueueDepth\": 20000, \"maxSyncBytes\": 4194304,"
                        + " \"maxPeerEndpoint\": 5}}",
                // Non-throttle field
                "{\"chainId\": \"eip155:1\", \"throttles\": {\"maxMessagesPerBundle\": 500,"
                        + " \"maxMessagePayloadBytes\": 65536, \"maxGasPerMessage\": 15000000,"
                        + " \"maxQueueDepth\": 20000, \"maxSyncBytes\": 4194304}}",
                // Throttles that fail validation (max_sync_bytes leaves no room for the proof overhead)
                "{\"throttles\": {\"maxMessagesPerBundle\": 500, \"maxMessagePayloadBytes\": 65536,"
                        + " \"maxGasPerMessage\": 15000000, \"maxQueueDepth\": 20000, \"maxSyncBytes\": 65536}}",
            })
    void initialThrottlesFallBackToBundledResourceForInvalidFile(final String json) throws IOException {
        final var file = writeFile(json);

        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithFile(file, 15_000_000L)))
                .isEqualTo(BUNDLED_THROTTLES);
    }

    @Test
    void upgradeConfigurationIsEmptyForUnchangedThrottles() {
        final var existing = existingWith(BUNDLED_THROTTLES);

        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, BUNDLED_THROTTLES, configWithFile(tempDir, 15_000_000L)))
                .isEmpty();
    }

    @Test
    void upgradeConfigurationIsEmptyWhenOnlyCappedGasDiffers() {
        final var existing = existingWith(
                BUNDLED_THROTTLES.copyBuilder().maxGasPerMessage(1_000_000L).build());

        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, BUNDLED_THROTTLES, configWithFile(tempDir, 1_000_000L)))
                .isEmpty();
    }

    @Test
    void upgradeConfigurationHasOnlyChangedThrottles() {
        final var existing = existingWith(CAPPED_THROTTLES);

        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, CUSTOM_THROTTLES, configWithFile(tempDir, 15_000_000L)))
                .contains(ClprLedgerConfiguration.newBuilder()
                        .throttles(CUSTOM_THROTTLES
                                .copyBuilder()
                                .maxMessagesPerBundle(CAPPED_THROTTLES.maxMessagesPerBundle()))
                        .build());
    }

    @ParameterizedTest
    @CsvSource({"1,1", "9999,9999", "10000,10000", "20000,10000"})
    void genesisCapsBundledQueueCredit(final int ceiling, final int expected) {
        final var configuration = configWithFile(tempDir.resolve("missing.json"), 15_000_000L, ceiling);
        assertThat(ClprLedgerConfigurationFile.initialThrottles(configuration).maxQueueDepth())
                .isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"1,1", "10000,10000", "20000,20000", "30000,20000"})
    void genesisCapsFileQueueCredit(final int ceiling, final int expected) throws IOException {
        final var file = writeFile(jsonOf(CUSTOM_THROTTLES));
        assertThat(ClprLedgerConfigurationFile.initialThrottles(configWithFile(file, 15_000_000L, ceiling))
                        .maxQueueDepth())
                .isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
        "5,2,10,5",
        "5,5,10,5",
        "5,6,10,6",
        "5,10,10,10",
        "5,11,10,10",
        "5,5,3,5",
        "5,6,3,5",
        "5,3,3,5",
        "1,1,1,1",
        "10000,2147483647,10000,10000",
        "2147483647,1,10000,2147483647"
    })
    void upgradeRetainsCreditAndCapsGrowthWithoutWritingNoOps(
            final int current, final int requested, final int ceiling, final int expected) {
        final var existing = existingWith(
                BUNDLED_THROTTLES.copyBuilder().maxQueueDepth(current).build());
        final var requestedThrottles =
                BUNDLED_THROTTLES.copyBuilder().maxQueueDepth(requested).build();
        final var result = ClprLedgerConfigurationFile.upgradeConfiguration(
                existing, requestedThrottles, configWithFile(tempDir, 15_000_000L, ceiling));

        if (expected == current) {
            assertThat(result).isEmpty();
        } else {
            assertThat(result)
                    .contains(ClprLedgerConfiguration.newBuilder()
                            .throttles(BUNDLED_THROTTLES.copyBuilder().maxQueueDepth(expected))
                            .build());
        }
    }

    @Test
    void upgradeRetainsAdvertisedLimitsWhileApplyingIndependentChanges() {
        final var requested = CUSTOM_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(1024)
                .maxSyncBytes(1_048_576L)
                .maxQueueDepth(5)
                .maxGasPerMessage(3_000_000L)
                .build();
        final var result = ClprLedgerConfigurationFile.upgradeConfiguration(
                existingWith(CAPPED_THROTTLES), requested, configWithFile(tempDir, 15_000_000L, 100));
        assertThat(result)
                .contains(ClprLedgerConfiguration.newBuilder()
                        .throttles(CAPPED_THROTTLES
                                .copyBuilder()
                                .maxGasPerMessage(requested.maxGasPerMessage())
                                .maxPeerEndpoints(requested.maxPeerEndpoints()))
                        .build());
    }

    @Test
    void upgradeWithOnlyReductionsDoesNotPublishANewConfiguration() {
        final var smaller = BUNDLED_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(1024)
                .maxSyncBytes(1_048_576L)
                .maxMessagesPerBundle(2)
                .build();
        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existingWith(BUNDLED_THROTTLES), smaller, configWithFile(tempDir, 15_000_000L)))
                .isEmpty();
    }

    @Test
    void capsNewAdvertisementsButRetainsPreviouslyAdvertisedLimits() {
        final var oversized = CAPPED_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(131_072)
                .maxSyncBytes(8_388_608L)
                .maxMessagesPerBundle(2000)
                .build();
        final var config = configWithFile(tempDir, 15_000_000L);
        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(existingWith(CAPPED_THROTTLES), oversized, config))
                .isEmpty();
        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(existingWith(oversized), CAPPED_THROTTLES, config))
                .isEmpty();
        final var smaller = CAPPED_THROTTLES
                .copyBuilder()
                .maxMessagePayloadBytes(1024)
                .maxSyncBytes(131_072)
                .build();
        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existingWith(smaller),
                        oversized.copyBuilder().maxMessagesPerBundle(2).build(),
                        config))
                .contains(ClprLedgerConfiguration.newBuilder()
                        .throttles(CAPPED_THROTTLES)
                        .build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void upgradeConfigurationCapsGasAtEffectiveMaxGasPerTransaction(final boolean throttleByGas) {
        final var existing = existingWith(
                BUNDLED_THROTTLES.copyBuilder().maxGasPerMessage(1_000_000L).build());

        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, OVER_GAS_THROTTLES, configWithGasLimits(tempDir, throttleByGas)))
                .contains(ClprLedgerConfiguration.newBuilder()
                        .throttles(OVER_GAS_THROTTLES
                                .copyBuilder()
                                .maxGasPerMessage(effectiveMaxGasPerTransaction(throttleByGas))
                                .build())
                        .build());
    }

    @Test
    void upgradeConfigurationRecapsExistingGasAtLoweredEffectiveMaxGasPerTransaction() {
        final var existing = existingWith(BUNDLED_THROTTLES);

        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, BUNDLED_THROTTLES, configWithGasLimits(tempDir, true)))
                .contains(ClprLedgerConfiguration.newBuilder()
                        .throttles(BUNDLED_THROTTLES
                                .copyBuilder()
                                .maxGasPerMessage(MAX_GAS_PER_SEC)
                                .build())
                        .build());
    }

    @Test
    void upgradeConfigurationIsEmptyWhenEffectiveMaxGasPerTransactionIsZero() {
        final var existing = existingWith(
                BUNDLED_THROTTLES.copyBuilder().maxGasPerMessage(1_000_000L).build());

        // The handler would reject any positive max_gas_per_message, so nothing is dispatched
        assertThat(ClprLedgerConfigurationFile.upgradeConfiguration(
                        existing, OVER_GAS_THROTTLES, configWithGasLimits(tempDir, true, 0L)))
                .isEmpty();
    }

    private static ClprLedgerConfiguration existingWith(final ClprThrottles throttles) {
        return ClprLedgerConfiguration.newBuilder()
                .chainId("eip155:298")
                .protocolVersion(1)
                .timestamp(Timestamp.newBuilder().seconds(1L).build())
                .throttles(throttles)
                .build();
    }

    private static Configuration configWithFile(final Path file, final long maxGasPerTransaction) {
        return configWithFile(file, maxGasPerTransaction, 30_000);
    }

    private static Configuration configWithFile(
            final Path file, final long maxGasPerTransaction, final int queueDepthCeiling) {
        return HederaTestConfigBuilder.create()
                .withValue("clpr.maxQueueDepthCeiling", queueDepthCeiling)
                .withValue("clpr.ledgerConfigurationFile", file.toString())
                .withValue("contracts.maxGasPerTransaction", maxGasPerTransaction)
                .getOrCreateConfig();
    }

    private static Configuration configWithGasLimits(final Path file, final boolean throttleByGas) {
        return configWithGasLimits(file, throttleByGas, MAX_GAS_PER_SEC);
    }

    private static Configuration configWithGasLimits(
            final Path file, final boolean throttleByGas, final long maxGasPerSec) {
        return HederaTestConfigBuilder.create()
                .withValue("clpr.ledgerConfigurationFile", file.toString())
                .withValue("contracts.maxGasPerTransaction", MAX_GAS_PER_TRANSACTION)
                .withValue("contracts.maxGasPerSec", maxGasPerSec)
                .withValue("contracts.throttle.throttleByGas", throttleByGas)
                .getOrCreateConfig();
    }

    /** The gas throttle lowers the EVM's per-transaction limit to {@code contracts.maxGasPerSec}. */
    private static long effectiveMaxGasPerTransaction(final boolean throttleByGas) {
        return throttleByGas ? MAX_GAS_PER_SEC : MAX_GAS_PER_TRANSACTION;
    }

    private Path writeFile(final String json) throws IOException {
        final var file = tempDir.resolve("clprLedgerConfiguration.json");
        Files.writeString(file, json);
        return file;
    }

    private static String jsonOf(final ClprThrottles throttles) {
        return ClprLedgerConfiguration.JSON.toJSON(
                ClprLedgerConfiguration.newBuilder().throttles(throttles).build());
    }

    private static ByteArrayInputStream streamOf(final String json) {
        return new ByteArrayInputStream(json.getBytes(UTF_8));
    }
}
