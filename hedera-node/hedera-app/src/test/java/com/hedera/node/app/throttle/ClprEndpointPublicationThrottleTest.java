// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.throttle;

import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_ENDPOINT_PUBLICATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.transaction.ThrottleBucket;
import com.hedera.hapi.node.transaction.ThrottleDefinitions;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.file.impl.schemas.V0490FileSchema;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.State;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pins every shipped throttle file to a bucket of its own for {@code ClprEndpointPublication}. A node whose account is
 * above {@code accounts.lastThrottleExempt} pays for its own publications, and a function without a bucket is always
 * throttled, so without this bucket such a node could never publish its endpoint.
 */
class ClprEndpointPublicationThrottleTest {
    private static final String BUCKET = "ClprEndpointPublications";
    private static final String GENESIS_THROTTLES = "genesis/throttles.json";
    private static final AccountID NODE_ACCOUNT =
            AccountID.newBuilder().accountNum(1001).build();
    private static final Instant NOW = Instant.ofEpochSecond(1_234_567L);

    @ParameterizedTest
    @ValueSource(strings = {"mainnet", "testnet", "previewnet"})
    void upgradeFilesGiveEndpointPublicationsABucketOfTheirOwn(final String network) throws Exception {
        // build.gradle.kts declares these files as test inputs
        final var file = Path.of("..", "configuration", network, "upgrade", "throttles.json");
        assertOwnBucket(definitionsFrom(Files.readString(file)));
    }

    @ParameterizedTest
    @ValueSource(strings = {GENESIS_THROTTLES, "genesis/throttles-dev.json"})
    void genesisFilesGiveEndpointPublicationsABucketOfTheirOwn(final String resource) throws Exception {
        assertOwnBucket(genesisDefinitions(resource));
    }

    @Test
    void nodeAboveTheExemptAccountsCanPublishItsEndpointOnlyWithTheBucket() throws Exception {
        final var shipped = genesisDefinitions(GENESIS_THROTTLES);
        final var withoutBucket = shipped.copyBuilder()
                .throttleBuckets(shipped.throttleBuckets().stream()
                        .filter(bucket -> !BUCKET.equals(bucket.name()))
                        .toList())
                .build();

        assertThat(throttles(shipped).checkAndEnforceThrottle(publication(), NOW, mock(State.class), null, false))
                .as("throttled with the shipped definitions")
                .isFalse();
        assertThat(throttles(withoutBucket).checkAndEnforceThrottle(publication(), NOW, mock(State.class), null, false))
                .as("throttled without the %s bucket", BUCKET)
                .isTrue();
    }

    private static void assertOwnBucket(final ThrottleDefinitions definitions) {
        final var buckets = definitions.throttleBuckets().stream()
                .filter(bucket -> bucket.throttleGroups().stream()
                        .anyMatch(group -> group.operations().contains(CLPR_ENDPOINT_PUBLICATION)))
                .toList();
        assertThat(buckets).extracting(ThrottleBucket::name).containsExactly(BUCKET);
        final var bucket = buckets.getFirst();
        assertThat(bucket.highVolume()).isFalse();
        // Sharing a bucket would let bundles or user transactions crowd out endpoint publications, or the reverse
        assertThat(bucket.throttleGroups())
                .allSatisfy(group -> assertThat(group.operations()).containsExactly(CLPR_ENDPOINT_PUBLICATION));
        assertThat(bucket.throttleGroups())
                .allSatisfy(group -> assertThat(group.milliOpsPerSec()).isPositive());
    }

    private static ThrottleAccumulator throttles(final ThrottleDefinitions definitions) {
        final var config = HederaTestConfigBuilder.create().getOrCreateConfig();
        final var subject =
                new ThrottleAccumulator(() -> config, () -> 1, ThrottleAccumulator.ThrottleType.BACKEND_THROTTLE);
        subject.applyGasConfig();
        subject.rebuildFor(definitions);
        return subject;
    }

    private static TransactionInfo publication() {
        final var info = mock(TransactionInfo.class);
        given(info.functionality()).willReturn(CLPR_ENDPOINT_PUBLICATION);
        given(info.txBody()).willReturn(TransactionBody.DEFAULT);
        given(info.payerID()).willReturn(NODE_ACCOUNT);
        return info;
    }

    private static ThrottleDefinitions genesisDefinitions(final String resource) throws Exception {
        try (final var in = Objects.requireNonNull(V0490FileSchema.loadResourceInPackage(resource))) {
            return definitionsFrom(new String(in.readAllBytes(), UTF_8));
        }
    }

    private static ThrottleDefinitions definitionsFrom(final String json) throws Exception {
        return ThrottleDefinitions.PROTOBUF.parse(Bytes.wrap(V0490FileSchema.parseThrottleDefinitions(json)));
    }
}
