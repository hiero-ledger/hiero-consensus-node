// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.info.CurrentPlatformStatus;
import com.hedera.node.app.info.NodeInfoImpl;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator.ValidatedBundle;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.workflows.clpr.ClprBundlePrevalidator.Prevalidation;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.model.status.PlatformStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprBundleSubmitterTest {

    private static final AccountID SELF_ACCOUNT_ID =
            AccountID.newBuilder().accountNum(3).build();
    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);
    private static final Bytes BUNDLE_PAYLOAD = Bytes.wrap(new byte[] {1, 2, 3, 4});
    private static final long SELF_NODE_ID = 7L;
    private static final long ONE_HBAR_IN_TINYBARS = 100_000_000L;
    private static final Duration IN_FLIGHT_WINDOW = Duration.ofSeconds(10);
    private static final ClprChannel CHANNEL = ClprChannel.newBuilder()
            .channelId(CHANNEL_ID)
            .receivedMessageId(0L)
            .ackedMessageId(0L)
            .build();
    /** {@link #CHANNEL} as a turn reads it again; a turn stands down for a {@code PENDING} channel. */
    private static final ClprChannel ACTIVE_CHANNEL =
            CHANNEL.copyBuilder().status(ClprChannelStatus.ACTIVE).build();

    private static final Bytes ANCHOR_0 = Bytes.wrap(new byte[] {10});
    private static final Bytes ANCHOR_1 = Bytes.wrap(new byte[] {11});
    private static final Bytes ANCHOR_2 = Bytes.wrap(new byte[] {12});
    private static final Bytes ANCHOR_3 = Bytes.wrap(new byte[] {13});
    private static final Duration STAGGER_STEP = Duration.ofSeconds(3);
    private static final Duration STAGGER_MAX = Duration.ofSeconds(9);
    private static final List<NodeInfo> SELF_ONLY = roster(SELF_NODE_ID);
    private static final List<NodeInfo> THREE_NODES = roster(SELF_NODE_ID, SELF_NODE_ID + 1, SELF_NODE_ID + 2);
    private static final Timestamp CONFIG_0 =
            Timestamp.newBuilder().seconds(100).build();
    private static final Timestamp CONFIG_1 =
            Timestamp.newBuilder().seconds(200).build();
    private static final Timestamp CONFIG_2 =
            Timestamp.newBuilder().seconds(300).build();

    @Mock
    private AppContext appContext;

    @Mock
    private AppContext.Gossip gossip;

    @Mock
    private InstantSource instantSource;

    @Mock
    private NodeInfo selfNodeInfo;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private VersionedConfiguration versionedConfig;

    @Mock
    private Configuration configuration;

    @Mock
    private HederaConfig hederaConfig;

    @Mock
    private ClprConfig clprConfig;

    @Mock
    private ClprBundlePrevalidator prevalidator;

    @Mock
    private CurrentPlatformStatus platformStatus;

    @Mock
    private Metrics metrics;

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private ScheduledExecutorService timer;

    private final Map<String, Counter> counters = new HashMap<>();
    private final Map<String, IntegerGauge> gauges = new HashMap<>();
    private final List<Scheduled> scheduled = new ArrayList<>();
    private final AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    /** The monotonic clock the submitter measures its replay memory and in-flight window with. */
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

    private ClprBundleSubmitter subject;

    @BeforeEach
    void setUp() throws PreCheckException {
        lenient().when(appContext.gossip()).thenReturn(gossip);
        lenient().when(appContext.instantSource()).thenReturn(instantSource);
        lenient().when(instantSource.instant()).thenAnswer(_ -> clock.get());
        lenient().when(gossip.isAvailable()).thenReturn(true);
        final Supplier<NodeInfo> selfNodeSupplier = () -> selfNodeInfo;
        lenient().when(appContext.selfNodeInfoSupplier()).thenReturn(selfNodeSupplier);
        lenient().when(selfNodeInfo.accountId()).thenReturn(SELF_ACCOUNT_ID);
        lenient().when(selfNodeInfo.nodeId()).thenReturn(SELF_NODE_ID);
        lenient().when(configProvider.getConfiguration()).thenReturn(versionedConfig);
        lenient().when(versionedConfig.getConfigData(HederaConfig.class)).thenReturn(hederaConfig);
        lenient().when(versionedConfig.getConfigData(ClprConfig.class)).thenReturn(clprConfig);
        lenient().when(hederaConfig.transactionMaxValidDuration()).thenReturn(180L);
        lenient().when(clprConfig.enabled()).thenReturn(true);
        lenient().when(clprConfig.nodeSubmitBundleMaxFee()).thenReturn(100_000_000L);
        lenient().when(clprConfig.bundleSubmissionInFlightWindow()).thenReturn(IN_FLIGHT_WINDOW);
        lenient().when(clprConfig.bundleSubmissionStaggerStep()).thenReturn(STAGGER_STEP);
        lenient().when(clprConfig.bundleSubmissionStaggerMax()).thenReturn(STAGGER_MAX);
        lenient().when(clprConfig.bundleSubmissionMaxInFlight()).thenReturn(64);
        lenient().when(networkInfo.addressBook()).thenReturn(SELF_ONLY);
        lenient().when(prevalidator.currentChannel(CHANNEL_ID)).thenReturn(ACTIVE_CHANNEL);
        lenient().when(timer.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(inv -> {
            scheduled.add(new Scheduled(
                    inv.getArgument(0),
                    Duration.of(inv.getArgument(1), inv.<TimeUnit>getArgument(2).toChronoUnit())));
            return null;
        });
        lenient().when(platformStatus.get()).thenReturn(PlatformStatus.ACTIVE);
        lenient().when(prevalidator.validate(any(), any(), any())).thenReturn(delivering(1));
        lenient().when(prevalidator.payloadFitsCallData(any(), any())).thenReturn(true);
        lenient()
                .when(metrics.getOrCreate(any(Counter.Config.class)))
                .thenAnswer(inv -> counters.computeIfAbsent(
                        inv.<Counter.Config>getArgument(0).getName(), _ -> mock(Counter.class)));
        lenient()
                .when(metrics.getOrCreate(any(IntegerGauge.Config.class)))
                .thenAnswer(inv -> gauges.computeIfAbsent(
                        inv.<IntegerGauge.Config>getArgument(0).getName(), _ -> mock(IntegerGauge.class)));
        subject = new ClprBundleSubmitter(
                appContext, configProvider, prevalidator, platformStatus, networkInfo, metrics, timer, nanos::get);
    }

    @Test
    void skipsSubmissionWhenClprIsDisabled() {
        when(clprConfig.enabled()).thenReturn(false);

        assertThat(subject.submitBundle(payload(BUNDLE_PAYLOAD))).isFalse();
        verify(gossip, never()).submit(any());
    }

    @Test
    void submitsBundleSuccessfully() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);

        final var result = subject.submitBundle(payload);

        assertThat(result).isTrue();

        final var txBodyCaptor = ArgumentCaptor.forClass(TransactionBody.class);
        final var ordered = inOrder(prevalidator, selfNodeInfo, gossip);
        ordered.verify(prevalidator).validate(payload, versionedConfig, null);
        ordered.verify(selfNodeInfo).accountId();
        ordered.verify(gossip).submit(txBodyCaptor.capture());

        final var txBody = txBodyCaptor.getValue();
        assertThat(txBody.hasClprSubmitBundle()).isTrue();
        final var clprOp = txBody.clprSubmitBundleOrThrow();
        assertThat(clprOp.channelId()).isEqualTo(CHANNEL_ID);
        assertThat(clprOp.bundlePayload()).isEqualTo(BUNDLE_PAYLOAD);
        assertThat(clprOp.endpointNodeId()).isEqualTo(SELF_NODE_ID);
        assertThat(txBody.transactionIDOrThrow().accountID()).isEqualTo(SELF_ACCOUNT_ID);
        assertThat(txBody.nodeAccountID()).isEqualTo(SELF_ACCOUNT_ID);
        assertThat(txBody.transactionFee()).isEqualTo(ONE_HBAR_IN_TINYBARS);
        verify(counter("bundleSubmissions")).increment();
    }

    @Test
    void rejectsInvalidBundleBeforeConstructingOrGossipingTransaction() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        doThrow(new PreCheckException(CLPR_BUNDLE_VERIFICATION_FAILED))
                .when(prevalidator)
                .validate(payload, versionedConfig, null);

        assertThat(subject.submitBundle(payload)).isFalse();

        verify(gossip, never()).submit(any());
        verifyNoInteractions(selfNodeInfo);
        verify(appContext, never()).selfNodeInfoSupplier();
    }

    @Test
    void failsClosedWhenLocalValidationCannotRun() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        doThrow(new IllegalStateException("State unavailable"))
                .when(prevalidator)
                .validate(payload, versionedConfig, null);

        assertThat(subject.submitBundle(payload)).isFalse();

        verify(gossip, never()).submit(any());
        verifyNoInteractions(selfNodeInfo);
        verify(appContext, never()).selfNodeInfoSupplier();
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"CLPR_NO_PROGRESS", "CLPR_QUEUE_FULL"})
    void skipsBundleWithoutPayingForGossipOrReportingPeerFailure(final ResponseCodeEnum status)
            throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        doThrow(new PreCheckException(status)).when(prevalidator).validate(payload, versionedConfig, null);

        assertThat(subject.submitBundle(payload)).isTrue();

        verify(gossip, never()).submit(any());
        verifyNoInteractions(selfNodeInfo);
        verify(appContext, never()).selfNodeInfoSupplier();
    }

    @Test
    void skipsEmptyBundlePayload() {
        final var result = subject.submitBundle(payload(Bytes.EMPTY));

        assertThat(result).isFalse();
        verify(gossip, never()).submit(any());
    }

    @Test
    void returnsFalseWhenGossipUnavailable() {
        when(gossip.isAvailable()).thenReturn(false);

        final var result = subject.submitBundle(payload(BUNDLE_PAYLOAD));

        assertThat(result).isFalse();
        verify(gossip, never()).submit(any());
    }

    @Test
    void successiveSubmissionsWithSameClockInstantHaveStrictlyIncreasingValidStart() throws PreCheckException {
        // Two bundles submitted when the wall clock does not advance (fast hardware or mocked clock)
        // would produce identical transactionValidStart values, colliding in Hedera's deduplication
        // window and causing the second bundle to be silently dropped. The submitter must guarantee
        // strictly monotonic valid-start timestamps even when the underlying clock is frozen.
        final var payload1 = payload(BUNDLE_PAYLOAD);
        final var payload2 = payload(Bytes.wrap(new byte[] {5, 6, 7, 8}));
        when(prevalidator.validate(eq(payload1), any(), any())).thenReturn(delivering(1));
        when(prevalidator.validate(eq(payload2), any(), any())).thenReturn(delivering(2));

        subject.submitBundle(payload1);
        subject.submitBundle(payload2);

        final var txBodyCaptor = ArgumentCaptor.forClass(TransactionBody.class);
        verify(gossip, times(2)).submit(txBodyCaptor.capture());
        final var bodies = txBodyCaptor.getAllValues();
        final var ts1 = bodies.get(0).transactionIDOrThrow().transactionValidStart();
        final var ts2 = bodies.get(1).transactionIDOrThrow().transactionValidStart();
        final long epochNanos1 = ts1.seconds() * 1_000_000_000L + ts1.nanos();
        final long epochNanos2 = ts2.seconds() * 1_000_000_000L + ts2.nanos();
        assertThat(epochNanos2).isGreaterThan(epochNanos1);
    }

    @Test
    void returnsFalseWhenSubmitThrowsIllegalArgument() {
        Mockito.doThrow(new IllegalArgumentException("rejected")).when(gossip).submit(any());

        final var result = subject.submitBundle(payload(BUNDLE_PAYLOAD));

        assertThat(result).isFalse();
    }

    @Test
    void answersAReplayWithoutVerifyingItAgain() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);

        assertThat(subject.submitBundle(payload)).isTrue();
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(1)).validate(any(), any(), any());
        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_replay")).increment();
    }

    @Test
    void answersAReplayOfARejectedBundleWithTheSameRejection() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        doThrow(new PreCheckException(CLPR_BUNDLE_VERIFICATION_FAILED))
                .when(prevalidator)
                .validate(any(), any(), any());

        assertThat(subject.submitBundle(payload)).isFalse();
        assertThat(subject.submitBundle(payload)).isFalse();

        verify(prevalidator, times(1)).validate(any(), any(), any());
    }

    @Test
    void rejectsAPayloadTooLargeToVerifyBeforeHashingIt() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.payloadFitsCallData(payload, versionedConfig)).thenReturn(false, true);

        try (final var replayCache = mockStatic(ClprBundleReplayCache.class, CALLS_REAL_METHODS)) {
            assertThat(subject.submitBundle(payload)).isFalse();
            replayCache.verify(() -> ClprBundleReplayCache.digestOf(any()), never());
            verify(prevalidator, never()).validate(any(), any(), any());

            // Once the limit is raised, the same bytes are hashed and verified: the rejection was not remembered
            assertThat(subject.submitBundle(payload)).isTrue();
            replayCache.verify(() -> ClprBundleReplayCache.digestOf(payload));
        }
        verify(prevalidator).validate(payload, versionedConfig, null);
        verify(gossip, times(1)).submit(any());
    }

    @Test
    void verifiesAReplayAgainOnceItIsForgotten() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);

        assertThat(subject.submitBundle(payload)).isTrue();
        nanos.addAndGet(ClprBundleReplayCache.REPLAY_MEMORY_DURATION.toNanos());
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(2)).validate(any(), any(), any());
        verify(gossip, times(2)).submit(any());
    }

    @Test
    void aStepOfTheWallClockNeitherEndsNorStretchesTheReplayMemory() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);

        assertThat(subject.submitBundle(payload)).isTrue();
        clock.set(clock.get().plus(Duration.ofHours(1)));
        assertThat(subject.submitBundle(payload)).isTrue();
        verify(prevalidator, times(1)).validate(any(), any(), any());

        // The wall clock steps back to before the first copy; the memory ends on the monotonic clock alone.
        clock.set(clock.get().minus(Duration.ofHours(2)));
        nanos.addAndGet(ClprBundleReplayCache.REPLAY_MEMORY_DURATION.toNanos());
        assertThat(subject.submitBundle(payload)).isTrue();
        verify(prevalidator, times(2)).validate(any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(
            value = ResponseCodeEnum.class,
            names = {"BUSY", "CLPR_NOT_ENABLED", "CLPR_CHANNEL_NOT_FOUND", "CLPR_INVALID_CHANNEL_STATUS"})
    void verifiesAgainAfterARejectionThatALaterStateCouldReverse(final ResponseCodeEnum status)
            throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.validate(any(), any(), any()))
                .thenThrow(new PreCheckException(status))
                .thenReturn(delivering(1));

        assertThat(subject.submitBundle(payload)).isFalse();
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(2)).validate(any(), any(), any());
        verify(gossip, times(1)).submit(any());
    }

    @Test
    void chargesAnInboundBundlesVerificationToItsStreamsPermit() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        final var permit = permit();

        assertThat(subject.submitInboundBundle(payload, permit)).isTrue();

        verify(prevalidator).validate(payload, versionedConfig, permit);
        verify(gossip).submit(any());
    }

    @Test
    void verifiesAnInboundBundleAgainWhenItsPeerResendsItAfterTheBudgetDeniedIt() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        final var permit = permit();
        when(prevalidator.validate(any(), any(), any()))
                .thenThrow(new PreCheckException(BUSY))
                .thenReturn(delivering(1));

        // The budget denied the verifier call, so nothing is submitted, and the peer's receive position stays put...
        assertThat(subject.submitInboundBundle(payload, permit)).isFalse();
        verify(gossip, never()).submit(any());
        // ...and the denial is not remembered, so the same bytes resent from that position are verified and submitted.
        assertThat(subject.submitInboundBundle(payload, permit)).isTrue();

        verify(prevalidator, times(2)).validate(payload, versionedConfig, permit);
        verify(gossip).submit(any());
        verify(counter("bundleSubmissionsSkipped_replay"), never()).increment();
    }

    @Test
    void verifiesABundleAgainAfterAFullQueueDeferredIt() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.validate(any(), any(), any()))
                .thenThrow(new PreCheckException(CLPR_QUEUE_FULL))
                .thenReturn(delivering(1));

        // A full queue is not the sender's fault, but the next sync may find room for the same bytes.
        assertThat(subject.submitBundle(payload)).isTrue();
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(2)).validate(any(), any(), any());
        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_replay"), never()).increment();
    }

    @Test
    void countsANoProgressRejectionAsNotAdvancingAndRemembersIt() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.validate(any(), any(), any())).thenThrow(new PreCheckException(CLPR_NO_PROGRESS));

        assertThat(subject.submitBundle(payload)).isTrue();
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(1)).validate(any(), any(), any());
        verify(counter("bundleSubmissionsSkipped_not_advancing")).increment();
        verify(counter("bundleSubmissionsSkipped_replay")).increment();
    }

    @Test
    void doesNotSubmitABundleAheadOfThisNodesViewOfItsChannel() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.validate(any(), any(), any())).thenReturn(new Prevalidation(CHANNEL, null));

        assertThat(subject.submitBundle(payload)).isTrue();
        // Once a predecessor lands, the same bytes may continue the channel, so they are verified again.
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(2)).validate(any(), any(), any());
        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_ahead_of_local_state"), times(2))
                .increment();
    }

    @Test
    void doesNotSubmitABundleThatLeavesItsChannelAsItIs() throws PreCheckException {
        final var payload = payload(BUNDLE_PAYLOAD);
        when(prevalidator.validate(any(), any(), any())).thenReturn(repeatingLastApplied());

        assertThat(subject.submitBundle(payload)).isTrue();
        assertThat(subject.submitBundle(payload)).isTrue();

        verify(prevalidator, times(1)).validate(any(), any(), any());
        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_not_advancing")).increment();
    }

    @Test
    void holdsBackBundlesThatDoNotGoBeyondTheSubmissionInFlight() throws PreCheckException {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var shorter = payload(Bytes.wrap(new byte[] {2}));
        final var longer = payload(Bytes.wrap(new byte[] {3}));
        final var sameAsLonger = payload(Bytes.wrap(new byte[] {4}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(shorter), any(), any())).thenReturn(delivering(2));
        when(prevalidator.validate(eq(longer), any(), any())).thenReturn(delivering(5));
        when(prevalidator.validate(eq(sameAsLonger), any(), any())).thenReturn(delivering(5));

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(shorter)).isTrue();
        assertThat(subject.submitBundle(longer)).isTrue();
        assertThat(subject.submitBundle(sameAsLonger)).isTrue();
        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight"), times(2)).increment();

        // Once the window passes, the submission in flight no longer holds anything back.
        nanos.addAndGet(IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(sameAsLonger)).isTrue();
        verify(gossip, times(3)).submit(any());
    }

    @Test
    void aStepOfTheWallClockNeitherEndsNorStretchesTheHold() throws PreCheckException {
        when(prevalidator.validate(any(), any(), any())).thenReturn(delivering(3));

        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {1})))).isTrue();
        clock.set(clock.get().plus(Duration.ofHours(1)));
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {2})))).isTrue();
        // The wall clock steps back to before the submission, and the window has not yet passed.
        clock.set(clock.get().minus(Duration.ofHours(2)));
        nanos.addAndGet(IN_FLIGHT_WINDOW.toNanos() - 1);
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {3})))).isTrue();
        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight"), times(2)).increment();

        nanos.incrementAndGet();
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {4})))).isTrue();
        verify(gossip, times(2)).submit(any());
    }

    @Test
    void holdsBackWhileTheWindowEndsPastTheMonotonicClocksOverflow() throws PreCheckException {
        // A monotonic clock may start anywhere, so the end of a window can wrap past Long.MAX_VALUE.
        nanos.set(Long.MAX_VALUE - IN_FLIGHT_WINDOW.toNanos() / 2);
        when(prevalidator.validate(any(), any(), any())).thenReturn(delivering(3));

        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {1})))).isTrue();
        nanos.incrementAndGet();
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {2})))).isTrue();
        verify(gossip, times(1)).submit(any());

        nanos.addAndGet(IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {3})))).isTrue();
        verify(gossip, times(2)).submit(any());
    }

    @Test
    void submitsACopyOfTheLastAppliedBundleOnceWhileAConfigurationUpdateIsPending() throws PreCheckException {
        // Consensus accepts such a copy, and sends this ledger's newer configuration to the peer when it does.
        when(prevalidator.validate(any(), any(), any())).thenReturn(allReceivedWithConfiguration(CONFIG_0, CONFIG_1));

        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {1})))).isTrue();
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {2})))).isTrue();

        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
        verify(counter("bundleSubmissionsSkipped_not_advancing"), never()).increment();
    }

    @Test
    void submitsTheNextConfigurationUpdateOnceThePreviousOneHasLanded() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                allReceivedWithConfiguration(CONFIG_0, CONFIG_1),
                // The configuration changed again before committed state showed the first update sent.
                allReceivedWithConfiguration(CONFIG_0, CONFIG_2),
                allReceivedWithConfiguration(CONFIG_1, CONFIG_2));
    }

    @Test
    void anEarlierSubmissionInFlightHoldsBackWhatItAlreadyCarries() throws PreCheckException {
        final var messages = payload(Bytes.wrap(new byte[] {1}));
        final var manifest = payload(Bytes.wrap(new byte[] {2}));
        final var sameMessages = payload(Bytes.wrap(new byte[] {3}));
        when(prevalidator.validate(eq(messages), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(manifest), any(), any())).thenReturn(updatingManifest(1, 2));
        // Another proof of the messages the first submission delivers; it goes beyond the manifest update only.
        when(prevalidator.validate(eq(sameMessages), any(), any())).thenReturn(delivering(3));

        assertThat(subject.submitBundle(messages)).isTrue();
        assertThat(subject.submitBundle(manifest)).isTrue();
        assertThat(subject.submitBundle(sameMessages)).isTrue();

        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void holdsBackABundleThatTheSubmissionsInFlightCarryTogether() throws PreCheckException {
        final var messages = payload(Bytes.wrap(new byte[] {1}));
        final var manifest = payload(Bytes.wrap(new byte[] {2}));
        final var both = payload(Bytes.wrap(new byte[] {3}));
        final var more = payload(Bytes.wrap(new byte[] {4}));
        when(prevalidator.validate(eq(messages), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(manifest), any(), any())).thenReturn(updatingManifest(1, 2));
        final var atManifestOne =
                CHANNEL.copyBuilder().endpointManifestVersion(1L).build();
        when(prevalidator.validate(eq(both), any(), any())).thenReturn(delivering(atManifestOne, 3, 0, 2));
        when(prevalidator.validate(eq(more), any(), any())).thenReturn(delivering(atManifestOne, 4, 0, 2));

        assertThat(subject.submitBundle(messages)).isTrue();
        assertThat(subject.submitBundle(manifest)).isTrue();
        assertThat(subject.submitBundle(both)).isTrue();
        assertThat(subject.submitBundle(more)).isTrue();

        verify(gossip, times(3)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void aBundleMustGoBeyondWhatCommittedStateAlreadyShows() throws PreCheckException {
        final var messages = payload(Bytes.wrap(new byte[] {1}));
        final var manifest = payload(Bytes.wrap(new byte[] {2}));
        final var both = payload(Bytes.wrap(new byte[] {3}));
        when(prevalidator.validate(eq(messages), any(), any())).thenReturn(delivering(CHANNEL, 3, 2, 0));
        // Checked against the same state as the first, so it delivers and acknowledges nothing.
        when(prevalidator.validate(eq(manifest), any(), any())).thenReturn(updatingManifest(1, 2));
        // The first submission landed; the manifest update has not.
        final var afterFirst = CHANNEL.copyBuilder()
                .receivedMessageId(3L)
                .ackedMessageId(2L)
                .endpointManifestVersion(1L)
                .build();
        when(prevalidator.validate(eq(both), any(), any())).thenReturn(delivering(afterFirst, 3, 2, 2));

        assertThat(subject.submitBundle(messages)).isTrue();
        assertThat(subject.submitBundle(manifest)).isTrue();
        assertThat(subject.submitBundle(both)).isTrue();

        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void aFailedSubmissionDoesNotReleaseTheOneItReplaced() throws PreCheckException {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var failing = payload(Bytes.wrap(new byte[] {2}));
        final var sameAsFirst = payload(Bytes.wrap(new byte[] {3}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(failing), any(), any())).thenReturn(delivering(5));
        when(prevalidator.validate(eq(sameAsFirst), any(), any())).thenReturn(delivering(3));
        doNothing()
                .doThrow(new IllegalStateException("Platform not active"))
                .when(gossip)
                .submit(any());

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(failing)).isFalse();
        assertThat(subject.submitBundle(sameAsFirst)).isTrue();

        verify(gossip, times(2)).submit(any());
    }

    @Test
    void aSubmissionWhoseGossipFailedHoldsNothingBackWhenALaterOneFailsToo() throws Exception {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var beyondFirst = payload(Bytes.wrap(new byte[] {2}));
        final var sameAsFirst = payload(Bytes.wrap(new byte[] {3}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(beyondFirst), any(), any())).thenReturn(delivering(5));
        when(prevalidator.validate(eq(sameAsFirst), any(), any())).thenReturn(delivering(3));
        // The first gossip fails while the second, which went beyond it, is being gossiped; then the second one fails.
        final var firstInGossip = new CountDownLatch(1);
        final var secondInGossip = new CountDownLatch(1);
        final var firstFailed = new CountDownLatch(1);
        doAnswer(ignored -> {
                    firstInGossip.countDown();
                    assertThat(secondInGossip.await(10, TimeUnit.SECONDS)).isTrue();
                    throw new IllegalStateException("Platform not active");
                })
                .doAnswer(ignored -> {
                    secondInGossip.countDown();
                    assertThat(firstFailed.await(10, TimeUnit.SECONDS)).isTrue();
                    throw new IllegalStateException("Platform not active");
                })
                .doNothing()
                .when(gossip)
                .submit(any());
        final var executor = Executors.newFixedThreadPool(2);
        try {
            final var firstResult = executor.submit(() -> subject.submitBundle(first));
            assertThat(firstInGossip.await(10, TimeUnit.SECONDS)).isTrue();
            final var secondResult = executor.submit(() -> subject.submitBundle(beyondFirst));
            assertThat(firstResult.get(10, TimeUnit.SECONDS)).isFalse();
            firstFailed.countDown();
            assertThat(secondResult.get(10, TimeUnit.SECONDS)).isFalse();
        } finally {
            executor.shutdownNow();
        }

        assertThat(subject.submitBundle(sameAsFirst)).isTrue();

        verify(gossip, times(3)).submit(any());
    }

    @Test
    void forgetsTheOldestSubmissionsInFlightBeyondTheLimitForAChannel() throws PreCheckException {
        // The first submission holds back its channel for an hour, every later one for the usual window.
        when(clprConfig.bundleSubmissionInFlightWindow()).thenReturn(Duration.ofHours(1), IN_FLIGHT_WINDOW);
        for (int i = 1; i <= ClprBundleSubmitter.MAX_IN_FLIGHT_PER_CHANNEL + 1; i++) {
            final var beyondPrevious = payload(Bytes.wrap(new byte[] {(byte) i}));
            when(prevalidator.validate(eq(beyondPrevious), any(), any())).thenReturn(delivering(i));
            assertThat(subject.submitBundle(beyondPrevious)).isTrue();
        }
        final var sameAsFirst = payload(Bytes.wrap(new byte[] {0}));
        when(prevalidator.validate(eq(sameAsFirst), any(), any())).thenReturn(delivering(1));

        // Only the first submission would still hold, but the limit made room by forgetting it.
        nanos.addAndGet(IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(sameAsFirst)).isTrue();

        verify(gossip, times(ClprBundleSubmitter.MAX_IN_FLIGHT_PER_CHANNEL + 2)).submit(any());
    }

    @Test
    void keepsHoldingBackUntilCommittedStateReachesTheSubmissionInFlight() throws PreCheckException {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var copy = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(5));
        // Another node's shorter bundle landed meanwhile: committed state has the messages through 3, not through 5.
        when(prevalidator.validate(eq(copy), any(), any())).thenReturn(delivering(5, 3));

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(copy)).isTrue();

        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void submitsABundleWhoseOnlyNewsIsAnAcknowledgementPastTheSubmissionsInFlight() throws PreCheckException {
        final var messages = payload(Bytes.wrap(new byte[] {1}));
        final var acknowledging = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(messages), any(), any())).thenReturn(delivering(CHANNEL, 3, 0, 0));
        // The same messages, now also acknowledging this ledger's messages through 2.
        when(prevalidator.validate(eq(acknowledging), any(), any())).thenReturn(delivering(CHANNEL, 3, 2, 0));

        assertThat(subject.submitBundle(messages)).isTrue();
        assertThat(subject.submitBundle(acknowledging)).isTrue();

        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight"), never()).increment();
    }

    @Test
    void keepsHoldingBackUntilCommittedStateShowsTheAcknowledgementInFlight() throws PreCheckException {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var copy = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(CHANNEL, 3, 2, 0));
        // Another node's bundle with the same messages but no acknowledgement landed meanwhile, so the first
        // submission still acknowledges what committed state does not show.
        final var messagesLanded = CHANNEL.copyBuilder().receivedMessageId(3L).build();
        when(prevalidator.validate(eq(copy), any(), any())).thenReturn(delivering(messagesLanded, 3, 2, 0));

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(copy)).isTrue();

        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void submitsTheNextTrustAnchorUpdateOnceThePreviousOneHasLanded() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                rotatingTrustAnchor(ANCHOR_1, ANCHOR_2),
                // A concurrent check may read state older than the first submission's, showing an earlier anchor.
                rotatingTrustAnchor(ANCHOR_0, ANCHOR_3),
                rotatingTrustAnchor(ANCHOR_2, ANCHOR_3));
    }

    @Test
    void submitsTheNextManifestUpdateOnceThePreviousOneHasLanded() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                updatingManifest(1, 2),
                // A concurrent check may read state older than the first submission's, showing an earlier manifest.
                updatingManifest(0, 3),
                updatingManifest(2, 3));
    }

    @Test
    void submitsTheNextStatusTransitionOnceThePreviousOneHasLanded() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                closing(ClprChannelStatus.ACTIVE, ClprChannelStatus.CLOSING),
                // The channel was paused meanwhile, which is not the transition the first one carried.
                closing(ClprChannelStatus.PAUSED, ClprChannelStatus.DRAINED),
                closing(ClprChannelStatus.CLOSING, ClprChannelStatus.DRAINED));
    }

    @Test
    void holdsBackBundlesForAPausedChannelUntilItResumes() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                allReceived(ClprChannelStatus.PAUSED, ClprChannelStatus.ACTIVE),
                allReceived(ClprChannelStatus.PAUSED, ClprChannelStatus.CLOSING),
                allReceived(ClprChannelStatus.ACTIVE, ClprChannelStatus.CLOSING));
    }

    @Test
    void waitsForTheStatusTransitionOfASubmissionThatAlsoUpdatesTheManifest() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                updatingManifestWhileClosing(ClprChannelStatus.ACTIVE, 1, 2),
                // A manual recovery installed the first one's manifest, but the channel is still active.
                updatingManifestWhileClosing(ClprChannelStatus.ACTIVE, 2, 3),
                updatingManifestWhileClosing(ClprChannelStatus.CLOSING, 2, 3));
    }

    @Test
    void aManifestUpdateLandsWhileItsAcknowledgementWaitsForAReply() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                updatingManifestAcknowledgingAnUnansweredDataMessage(1, 2),
                updatingManifestAcknowledgingAnUnansweredDataMessage(1, 3),
                // The first update installed its manifest; consensus kept the acknowledgement, as the reply is missing.
                updatingManifestAcknowledgingAnUnansweredDataMessage(2, 3));
    }

    @Test
    void stateProgressThatCommittedStateCannotShowNeverCountsAsLanded() {
        final var progress = new ClprBundleSubmitter.Progress(0L, 0L, true, null, 0L, false, null, null);

        assertThat(progress.landedIn(CHANNEL)).isFalse();
    }

    @Test
    void waitsUntilEveryUpdateOfTheSubmissionInFlightHasLanded() throws PreCheckException {
        assertNextUpdateWaitsOnlyUntilThePreviousLands(
                rotatingTrustAnchorAndManifest(ANCHOR_0, ANCHOR_1, 1, 2),
                // Another submission installed the first one's trust anchor, but not its manifest.
                rotatingTrustAnchorAndManifest(ANCHOR_1, ANCHOR_2, 1, 3),
                rotatingTrustAnchorAndManifest(ANCHOR_1, ANCHOR_2, 2, 3));
    }

    @Test
    void submitsNothingWhileFreezing() throws PreCheckException {
        when(platformStatus.get()).thenReturn(PlatformStatus.FREEZING);

        // Not the sender's fault, so the exchange still counts as a success.
        assertThat(subject.submitBundle(payload(BUNDLE_PAYLOAD))).isTrue();

        verify(prevalidator, never()).validate(any(), any(), any());
        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_freezing")).increment();
    }

    @Test
    void submitsNothingIfAFreezeBeginsDuringVerification() throws PreCheckException {
        final var status = new AtomicReference<>(PlatformStatus.ACTIVE);
        when(platformStatus.get()).thenAnswer(ignored -> status.get());
        when(prevalidator.validate(any(), any(), any())).thenAnswer(ignored -> {
            status.set(PlatformStatus.FREEZING);
            return delivering(1);
        });

        // Not the sender's fault, so the exchange still counts as a success.
        assertThat(subject.submitBundle(payload(BUNDLE_PAYLOAD))).isTrue();

        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_freezing")).increment();
    }

    @Test
    void aSubmissionInFlightGivesItsChannelAnEntryUntilItsGossipFails() throws PreCheckException {
        doAnswer(ignored -> {
                    assertThat(subject.channelsWithSubmissionsInFlight()).isOne();
                    throw new IllegalStateException("Platform not active");
                })
                .when(gossip)
                .submit(any());

        assertThat(subject.submitBundle(payload(BUNDLE_PAYLOAD))).isFalse();

        verify(gossip).submit(any());
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();
    }

    @Test
    void aBundleThatWaitsInstallsNoEntryForItsChannel() throws PreCheckException {
        // Checked against a channel that already received message 3, so it goes beyond nothing; this cannot happen
        // when the bundle advanced the same snapshot, but the submitter must not keep an empty entry for it.
        when(prevalidator.validate(any(), any(), any())).thenReturn(delivering(3, 3));

        assertThat(subject.submitBundle(payload(BUNDLE_PAYLOAD))).isTrue();

        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();
    }

    @Test
    void dropsTheEntryOfAChannelWhoseSubmissionsHaveAllExpiredWhenTheNextBundleWaits() throws PreCheckException {
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var waiting = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(3));
        when(prevalidator.validate(eq(waiting), any(), any())).thenReturn(delivering(3, 3));

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.channelsWithSubmissionsInFlight()).isOne();
        nanos.addAndGet(IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(waiting)).isTrue();

        verify(gossip, times(1)).submit(any());
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();
    }

    @Test
    void forgetsTheLeastRecentlyUsedChannelBeyondTheLimit() throws PreCheckException {
        // Every channel gossips within one window, so the node-wide bound must not be what holds a bundle back.
        when(clprConfig.bundleSubmissionMaxInFlight()).thenReturn(Integer.MAX_VALUE);
        for (int i = 0; i <= ClprBundleSubmitter.MAX_TRACKED_CHANNELS; i++) {
            assertThat(subject.submitBundle(payloadFor(channelId(i), BUNDLE_PAYLOAD)))
                    .isTrue();
        }
        assertThat(subject.channelsWithSubmissionsInFlight()).isEqualTo(ClprBundleSubmitter.MAX_TRACKED_CHANNELS);
        verify(gossip, times(ClprBundleSubmitter.MAX_TRACKED_CHANNELS + 1)).submit(any());

        // The second channel's entry is kept, so the same progress waits there.
        assertThat(subject.submitBundle(payloadFor(channelId(1), Bytes.wrap(new byte[] {9}))))
                .isTrue();
        // The first channel's submission would still hold back the same progress, but its entry was forgotten.
        assertThat(subject.submitBundle(payloadFor(channelId(0), Bytes.wrap(new byte[] {9}))))
                .isTrue();
        verify(gossip, times(ClprBundleSubmitter.MAX_TRACKED_CHANNELS + 2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();

        // Checking the second channel made it the most recently used, so the first channel's new entry pushed out the
        // third channel's instead.
        assertThat(subject.submitBundle(payloadFor(channelId(1), Bytes.wrap(new byte[] {10}))))
                .isTrue();
        assertThat(subject.submitBundle(payloadFor(channelId(2), Bytes.wrap(new byte[] {10}))))
                .isTrue();
        verify(gossip, times(ClprBundleSubmitter.MAX_TRACKED_CHANNELS + 3)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight"), times(2)).increment();
    }

    @Test
    void aSingleNodeRosterGossipsEveryBundleAtOnce() throws PreCheckException {
        for (int i = 1; i <= 5; i++) {
            final var beyondPrevious = payload(Bytes.wrap(new byte[] {(byte) i}));
            when(prevalidator.validate(eq(beyondPrevious), any(), any())).thenReturn(delivering(i));
            assertThat(subject.submitBundle(beyondPrevious)).isTrue();
        }

        verify(gossip, times(5)).submit(any());
        verifyNoInteractions(timer);
        verify(counter("bundleSubmissionsDeferred"), never()).increment();
    }

    @Test
    void theNodeThatGoesFirstForABundleGossipsItAtOnce() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);

        assertThat(subject.submitBundle(payloadRanked(0, 1))).isTrue();

        verify(gossip).submit(any());
        verifyNoInteractions(timer);
    }

    @Test
    void aZeroStepTurnsTheWaitOff() {
        when(clprConfig.bundleSubmissionStaggerStep()).thenReturn(Duration.ZERO);

        assertThat(subject.submitBundle(payloadRanked(2, 1))).isTrue();

        verify(gossip).submit(any());
        verifyNoInteractions(timer);
        verify(networkInfo, never()).addressBook();
    }

    @Test
    void aLaterRankWaitsItsTurnAndTakesOverWhenNoCopyHasLanded() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);

        assertThat(subject.submitBundle(payloadRanked(2, 1))).isTrue();

        assertThat(scheduled).singleElement().extracting(Scheduled::delay).isEqualTo(Duration.ofSeconds(6));
        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsDeferred")).increment();

        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        runNextTurn();

        verify(gossip).submit(any());
        verify(counter("bundleSubmissions")).increment();
        verify(counter("bundleSubmissionsTakenOver")).increment();
    }

    @Test
    void theMaximumBoundsTheWait() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        when(clprConfig.bundleSubmissionStaggerMax()).thenReturn(Duration.ofSeconds(4));

        assertThat(subject.submitBundle(payloadRanked(2, 1))).isTrue();

        assertThat(scheduled).singleElement().extracting(Scheduled::delay).isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void twoEncodingsOfTheSameMessagesGetTheSameTurn() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var other = new ClprBundleSubmitter(
                appContext, configProvider, prevalidator, platformStatus, networkInfo, metrics, timer, nanos::get);
        final long waitingLast = lastMessageRanked(1, 1);

        // Different bytes for the same messages: each submitter waits the same turn, however the bundle is encoded.
        assertThat(subject.submitBundle(payloadDelivering(1, waitingLast))).isTrue();
        assertThat(other.submitBundle(payloadDelivering(2, waitingLast))).isTrue();
        assertThat(scheduled).extracting(Scheduled::delay).containsExactly(STAGGER_STEP, STAGGER_STEP);

        // A bundle that goes on to a message this node goes first for is gossiped at once.
        assertThat(subject.submitBundle(payloadDelivering(3, lastMessageRanked(0, waitingLast + 1))))
                .isTrue();
        verify(gossip).submit(any());
    }

    @Test
    void gossipsAtMostTheConfiguredBundlesWithinTheInFlightWindow() throws PreCheckException {
        when(clprConfig.bundleSubmissionMaxInFlight()).thenReturn(2);
        final long start = nanos.get();
        for (int i = 1; i <= 3; i++) {
            final var beyondPrevious = payload(Bytes.wrap(new byte[] {(byte) i}));
            when(prevalidator.validate(eq(beyondPrevious), any(), any())).thenReturn(delivering(i));
            // Not submitted on this sync, which still counts as a success.
            assertThat(subject.submitBundle(beyondPrevious)).isTrue();
        }
        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_too_many_in_flight")).increment();
        verify(gauge("bundleSubmissionsGossipedInFlight"), atLeastOnce()).set(2);

        // The bundle held back neither is remembered nor holds back its channel, so the sender's next sync gets it out
        // once the window has passed.
        nanos.set(start + IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {3})))).isTrue();
        verify(gossip, times(3)).submit(any());
        verify(prevalidator, times(2)).validate(eq(payload(Bytes.wrap(new byte[] {3}))), any(), any());
    }

    @Test
    void aGossipThatFailsGivesItsPlaceBack() throws PreCheckException {
        when(clprConfig.bundleSubmissionMaxInFlight()).thenReturn(1);
        final var first = payload(Bytes.wrap(new byte[] {1}));
        final var second = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(first), any(), any())).thenReturn(delivering(1));
        when(prevalidator.validate(eq(second), any(), any())).thenReturn(delivering(2));
        doThrow(new IllegalStateException("Platform not active"))
                .doNothing()
                .when(gossip)
                .submit(any());

        assertThat(subject.submitBundle(first)).isFalse();
        assertThat(subject.submitBundle(second)).isTrue();

        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsSkipped_too_many_in_flight"), never()).increment();
    }

    @Test
    void theBoundAlsoHoldsBackATurn() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        when(clprConfig.bundleSubmissionMaxInFlight()).thenReturn(1);
        final long waitingLast = lastMessageRanked(1, 1);
        assertThat(subject.submitBundle(payloadDelivering(1, waitingLast))).isTrue();
        // Another channel's bundle, which this node goes first for, takes the only place meanwhile.
        final var otherChannel = channelId(1);
        final var atOnce = payloadFor(otherChannel, Bytes.wrap(new byte[] {2}));
        try {
            when(prevalidator.validate(eq(atOnce), any(), any()))
                    .thenReturn(new Prevalidation(
                            CHANNEL.copyBuilder().channelId(otherChannel).build(),
                            delivering(firstLastMessageGoingFirst(otherChannel)).aligned()));
        } catch (final PreCheckException e) {
            throw new AssertionError(e);
        }
        assertThat(subject.submitBundle(atOnce)).isTrue();
        verify(gossip).submit(any());

        runNextTurn();

        verify(gossip).submit(any());
        verify(counter("bundleSubmissionsSkipped_too_many_in_flight")).increment();
        verify(counter("bundleSubmissionsTakenOver"), never()).increment();
        assertThat(subject.channelsWithSubmissionsInFlight()).isOne();
    }

    @Test
    void reportsTheBundlesWaitingForATurn() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);

        assertThat(subject.submitBundle(payloadRanked(1, 1))).isTrue();
        runNextTurn();

        final var waiting = gauge("bundleSubmissionsWaitingForTurn");
        final var order = inOrder(waiting);
        order.verify(waiting).set(1);
        order.verify(waiting).set(0);
        verify(gauge("bundleSubmissionsGossipedInFlight")).set(1);
    }

    @Test
    void standsDownAtItsTurnOnceAnotherCopyHasLanded() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var waiting = payloadRanked(1, 1);
        when(prevalidator.currentChannel(CHANNEL_ID))
                .thenReturn(ACTIVE_CHANNEL.copyBuilder().receivedMessageId(1L).build());

        assertThat(subject.submitBundle(waiting)).isTrue();
        runNextTurn();

        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_superseded")).increment();
        verify(counter("bundleSubmissionsTakenOver"), never()).increment();
        // The same bytes are answered from memory, without verifying them again.
        assertThat(subject.submitBundle(waiting)).isTrue();
        verify(prevalidator, times(1)).validate(any(), any(), any());
        assertThat(scheduled).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {1L, 2L})
    void anAcknowledgementOnlyBundleStandsDownOnlyOnceItsAcknowledgementLanded(final long ackedAtTurn)
            throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        // The channel has received the messages through one this node has rank 1 for, so the bundle waits its turn.
        final long receivedThrough = lastMessageRanked(1, 1);
        when(prevalidator.validate(any(), any(), any())).thenReturn(acknowledging(receivedThrough, 2L));
        when(prevalidator.currentChannel(CHANNEL_ID))
                .thenReturn(ACTIVE_CHANNEL
                        .copyBuilder()
                        .receivedMessageId(receivedThrough)
                        .ackedMessageId(ackedAtTurn)
                        .build());

        assertThat(subject.submitBundle(payload(Bytes.wrap(new byte[] {1})))).isTrue();
        runNextTurn();

        if (ackedAtTurn == 2L) {
            verify(gossip, never()).submit(any());
            verify(counter("bundleSubmissionsSkipped_superseded")).increment();
        } else {
            verify(gossip).submit(any());
            verify(counter("bundleSubmissionsTakenOver")).increment();
        }
    }

    @Test
    void aReplayWhileWaitingIsAnsweredWithoutVerifyingOrWaitingAgain() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var waiting = payloadRanked(1, 1);

        assertThat(subject.submitBundle(waiting)).isTrue();
        assertThat(subject.submitBundle(waiting)).isTrue();

        verify(prevalidator, times(1)).validate(any(), any(), any());
        assertThat(scheduled).hasSize(1);
        verify(counter("bundleSubmissionsSkipped_replay")).increment();
    }

    /** Why a bundle waiting for this node's turn is not submitted when the turn comes. */
    enum StandDown {
        CLPR_DISABLED,
        GOSSIP_UNAVAILABLE,
        FREEZING,
        CHANNEL_GONE,
        CHANNEL_CLOSED,
        CHANNEL_PENDING,
        CHECK_THROWS,
        GOSSIP_FAILS
    }

    @ParameterizedTest
    @EnumSource(StandDown.class)
    void standsDownAtItsTurnAndLetsALaterSyncSubmitTheBundle(final StandDown reason) throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var waiting = payloadRanked(1, 1);
        // Another encoding of the same messages, which gets the same turn
        final var sameProgress = payloadRanked(1, 2);
        assertThat(subject.submitBundle(waiting)).isTrue();
        // While it waits, its submission in flight holds back bundles that do not go beyond it.
        assertThat(subject.submitBundle(sameProgress)).isTrue();
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();

        switch (reason) {
            case CLPR_DISABLED -> when(clprConfig.enabled()).thenReturn(false);
            case GOSSIP_UNAVAILABLE -> when(gossip.isAvailable()).thenReturn(false);
            case FREEZING -> when(platformStatus.get()).thenReturn(PlatformStatus.FREEZING);
            case CHANNEL_GONE -> when(prevalidator.currentChannel(CHANNEL_ID)).thenReturn(null);
            case CHANNEL_CLOSED ->
                when(prevalidator.currentChannel(CHANNEL_ID))
                        .thenReturn(CHANNEL.copyBuilder()
                                .status(ClprChannelStatus.CLOSED)
                                .build());
            case CHANNEL_PENDING ->
                when(prevalidator.currentChannel(CHANNEL_ID))
                        .thenReturn(CHANNEL.copyBuilder()
                                .status(ClprChannelStatus.PENDING)
                                .build());
            case CHECK_THROWS ->
                when(prevalidator.currentChannel(CHANNEL_ID)).thenThrow(new IllegalStateException("No state"));
            case GOSSIP_FAILS ->
                doThrow(new IllegalStateException("Platform not active"))
                        .doNothing()
                        .when(gossip)
                        .submit(any());
        }
        runNextTurn();
        if (reason == StandDown.FREEZING) {
            verify(counter("bundleSubmissionsSkipped_freezing")).increment();
        }
        verify(counter("bundleSubmissions"), never()).increment();
        verify(counter("bundleSubmissionsTakenOver"), never()).increment();

        when(clprConfig.enabled()).thenReturn(true);
        when(gossip.isAvailable()).thenReturn(true);
        when(platformStatus.get()).thenReturn(PlatformStatus.ACTIVE);
        doReturn(ACTIVE_CHANNEL).when(prevalidator).currentChannel(CHANNEL_ID);
        // The hold is released, so a bundle that goes no further is not held back: it waits for its turn, and goes out.
        assertThat(subject.submitBundle(sameProgress)).isTrue();
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
        runNextTurn();
        verify(counter("bundleSubmissions")).increment();
        // The digest is forgotten, so the same bytes are verified again.
        assertThat(subject.submitBundle(waiting)).isTrue();
        verify(prevalidator, times(2)).validate(eq(waiting), any(), any());
    }

    @Test
    void standsDownAtOnceIfTheTimerRefusesTheTurn() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        doThrow(new RejectedExecutionException()).when(timer).schedule(any(Runnable.class), anyLong(), any());
        final var waiting = payloadRanked(1, 1);

        assertThat(subject.submitBundle(waiting)).isTrue();

        verify(counter("bundleSubmissionsDeferred"), never()).increment();
        assertThat(subject.submitBundle(payloadRanked(0, 2))).isTrue();
        verify(gossip).submit(any());
        assertThat(subject.submitBundle(waiting)).isTrue();
        verify(prevalidator, times(2)).validate(eq(waiting), any(), any());
    }

    @Test
    void standsDownAtItsTurnWhenASubmissionGossipedMeanwhileCarriesTheBundle() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var waiting = payloadRanked(2, 1);
        final var beyond = payloadRanked(0, 2, lastMessageRanked(2, 1) + 1);

        assertThat(subject.submitBundle(waiting)).isTrue();
        assertThat(subject.submitBundle(beyond)).isTrue();
        runNextTurn();

        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
        verify(counter("bundleSubmissionsTakenOver"), never()).increment();
    }

    @Test
    void aWaitingSubmissionDoesNotHoldBackAnotherWhenItsTurnComes() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var first = payloadRanked(1, 1);
        final var beyond = payloadRanked(2, 2, lastMessageRanked(1, 1) + 1);

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(beyond)).isTrue();
        assertThat(scheduled).extracting(Scheduled::delay).containsExactly(STAGGER_STEP, STAGGER_STEP.multipliedBy(2));
        // The later turn comes first: the earlier one still waits, and may yet stand down, so it holds nothing back.
        scheduled.removeLast().task().run();
        verify(gossip, times(1)).submit(any());
        // The earlier one does not go beyond the submission just gossiped.
        runNextTurn();

        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void eachTurnGoesOutWhenItGoesBeyondTheOnesBeforeIt() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var first = payloadRanked(1, 1);
        final var beyond = payloadRanked(2, 2, lastMessageRanked(1, 1) + 1);

        assertThat(subject.submitBundle(first)).isTrue();
        assertThat(subject.submitBundle(beyond)).isTrue();
        runNextTurn();
        runNextTurn();

        verify(gossip, times(2)).submit(any());
        verify(counter("bundleSubmissionsTakenOver"), times(2)).increment();
    }

    @Test
    void theHoldOfAWaitingSubmissionLastsAFullWindowFromItsTurn() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final long start = nanos.get();

        assertThat(subject.submitBundle(payloadRanked(1, 1))).isTrue();
        nanos.set(start + STAGGER_STEP.toNanos());
        runNextTurn();
        verify(gossip, times(1)).submit(any());

        // Other encodings of the same messages
        nanos.set(start + STAGGER_STEP.toNanos() + IN_FLIGHT_WINDOW.toNanos() - 1);
        assertThat(subject.submitBundle(payloadRanked(1, 2))).isTrue();
        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();

        nanos.set(start + STAGGER_STEP.toNanos() + IN_FLIGHT_WINDOW.toNanos());
        assertThat(subject.submitBundle(payloadRanked(1, 3))).isTrue();
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
        runNextTurn();
        verify(gossip, times(2)).submit(any());
    }

    @Test
    void aWaitPlusTheLongestWindowStillHoldsBackTheChannel() {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        // The longest window the configuration allows; with the wait added, the hold is capped rather than wrapped.
        when(clprConfig.bundleSubmissionInFlightWindow()).thenReturn(Duration.ofNanos(Long.MAX_VALUE));

        assertThat(subject.submitBundle(payloadRanked(1, 1))).isTrue();
        assertThat(subject.submitBundle(payloadRanked(1, 2))).isTrue();

        verify(gossip, never()).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();
    }

    @Test
    void capsTheBundlesWaitingForATurn() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        // Each goes beyond the one before it, and waits for this node's turn
        long last = 0L;
        for (int i = 1; i <= ClprBundleSubmitter.MAX_DEFERRED; i++) {
            last = lastMessageWaiting(last + 1);
            assertThat(subject.submitBundle(payloadDelivering(i, last))).isTrue();
        }
        last = lastMessageWaiting(last + 1);
        final var overCap = payloadDelivering(ClprBundleSubmitter.MAX_DEFERRED + 1, last);

        // Not submitted on this sync, and not at once either.
        assertThat(subject.submitBundle(overCap)).isTrue();
        assertThat(scheduled).hasSize(ClprBundleSubmitter.MAX_DEFERRED);
        verify(counter("bundleSubmissionsSkipped_too_many_deferred")).increment();
        verify(gossip, never()).submit(any());

        // A turn that fails still makes room.
        when(prevalidator.currentChannel(CHANNEL_ID)).thenThrow(new IllegalStateException("No state"));
        runNextTurn();
        assertThat(subject.submitBundle(overCap)).isTrue();
        assertThat(scheduled).hasSize(ClprBundleSubmitter.MAX_DEFERRED);

        final var overCapAgain = payloadDelivering(ClprBundleSubmitter.MAX_DEFERRED + 2, lastMessageWaiting(last + 1));
        assertThat(subject.submitBundle(overCapAgain)).isTrue();
        verify(counter("bundleSubmissionsSkipped_too_many_deferred"), times(2)).increment();

        // So does a turn that submits.
        doReturn(ACTIVE_CHANNEL).when(prevalidator).currentChannel(CHANNEL_ID);
        runNextTurn();
        verify(gossip).submit(any());
        assertThat(subject.submitBundle(overCapAgain)).isTrue();
        assertThat(scheduled).hasSize(ClprBundleSubmitter.MAX_DEFERRED);
    }

    @Test
    void aBundleHeldBackBeforeItsWaitTakesNoPlaceAmongTheWaitingOnes() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var inFlight = payloadRanked(0, 1);
        assertThat(subject.submitBundle(inFlight)).isTrue();
        verify(gossip).submit(any());

        // More bundles than may wait, each held back by the submission in flight before it would wait
        final int heldBack = ClprBundleSubmitter.MAX_DEFERRED + 1;
        for (int tag = 2; tag < 2 + heldBack; tag++) {
            assertThat(subject.submitBundle(payloadRanked(1, tag))).isTrue();
        }
        verify(counter("bundleSubmissionsSkipped_in_flight"), times(heldBack)).increment();
        assertThat(scheduled).isEmpty();

        final var beyond = payloadRanked(1, 2 + heldBack, lastMessageRanked(0, 1) + 1);
        assertThat(subject.submitBundle(beyond)).isTrue();
        assertThat(scheduled).hasSize(1);
        verify(counter("bundleSubmissionsSkipped_too_many_deferred"), never()).increment();
    }

    @Test
    void aWaitingTurnKeepsItsChannelsEntryUntilItStandsDown() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        when(prevalidator.currentChannel(CHANNEL_ID))
                .thenReturn(ACTIVE_CHANNEL.copyBuilder().receivedMessageId(1L).build());

        assertThat(subject.submitBundle(payloadRanked(1, 1))).isTrue();
        assertThat(subject.channelsWithSubmissionsInFlight()).isOne();
        runNextTurn();

        verify(counter("bundleSubmissionsSkipped_superseded")).increment();
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();
    }

    @Test
    void aTurnWhoseOwnSubmissionWasForgottenLeavesNoEmptyEntryForItsChannel() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        // A window shorter than the wait, so the submissions gossiped meanwhile have expired by the turn.
        when(clprConfig.bundleSubmissionInFlightWindow()).thenReturn(Duration.ofSeconds(1));
        final long start = nanos.get();
        final var waiting = payloadRanked(1, 1);
        assertThat(subject.submitBundle(waiting)).isTrue();
        // Each goes further than the one before it, at once; together they push the waiting submission out of the
        // channel's entry.
        long last = lastMessageRanked(1, 1);
        for (int i = 2; i <= ClprBundleSubmitter.MAX_IN_FLIGHT_PER_CHANNEL + 1; i++) {
            last = lastMessageRanked(0, last + 1);
            assertThat(subject.submitBundle(payloadDelivering(i, last))).isTrue();
        }
        verify(gossip, times(ClprBundleSubmitter.MAX_IN_FLIGHT_PER_CHANNEL)).submit(any());

        nanos.set(start + STAGGER_STEP.toNanos());
        runNextTurn();

        // Nothing in flight holds it back any more, so it goes out, and its channel keeps no empty entry.
        verify(gossip, times(ClprBundleSubmitter.MAX_IN_FLIGHT_PER_CHANNEL + 1)).submit(any());
        verify(counter("bundleSubmissionsTakenOver")).increment();
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();
    }

    @Test
    void aBundleTheBudgetDeniesNeitherWaitsNorHoldsBackItsChannel() throws PreCheckException {
        when(networkInfo.addressBook()).thenReturn(THREE_NODES);
        final var waiting = payloadRanked(1, 1);
        final var permit = permit();
        when(prevalidator.validate(eq(waiting), any(), any()))
                .thenThrow(new PreCheckException(BUSY))
                .thenReturn(delivering(1));

        assertThat(subject.submitInboundBundle(waiting, permit)).isFalse();
        verify(networkInfo, never()).addressBook();
        assertThat(scheduled).isEmpty();
        assertThat(subject.channelsWithSubmissionsInFlight()).isZero();

        // The denial is not remembered, so the bytes the peer resends are verified, and wait for this node's turn.
        assertThat(subject.submitInboundBundle(waiting, permit)).isTrue();
        assertThat(scheduled).hasSize(1);
        verify(counter("bundleSubmissionsDeferred")).increment();
        verify(counter("bundleSubmissionsSkipped_replay"), never()).increment();
    }

    private Counter counter(final String name) {
        return counters.get(name);
    }

    private IntegerGauge gauge(final String name) {
        assertThat(gauges).containsKey(name);
        return gauges.get(name);
    }

    /** The first last-message id from {@code 1} for which this node goes first among THREE_NODES on {@code channel}. */
    private static long firstLastMessageGoingFirst(final Bytes channel) {
        for (long id = 1; id < 1_000; id++) {
            if (ClprSubmissionStagger.rank(SELF_NODE_ID, THREE_NODES, ClprSubmissionStagger.turnKey(channel, id))
                    == 0) {
                return id;
            }
        }
        throw new AssertionError("No last message gives this node rank 0");
    }

    private static ClprSyncPayload payload(final Bytes bundle) {
        return payloadFor(CHANNEL_ID, bundle);
    }

    private static ClprSyncPayload payloadFor(final Bytes channelId, final Bytes bundle) {
        return ClprSyncPayload.newBuilder()
                .channelId(channelId)
                .bundlePayload(bundle)
                .build();
    }

    /** A 32-byte channel id that ends in the four bytes of {@code n}. */
    private static Bytes channelId(final int n) {
        final var id = new byte[32];
        id[28] = (byte) (n >>> 24);
        id[29] = (byte) (n >>> 16);
        id[30] = (byte) (n >>> 8);
        id[31] = (byte) n;
        return Bytes.wrap(id);
    }

    /**
     * Submits a first update, then checks a different one twice: against committed state that does not show the first
     * update yet, when it must wait for the first, and against state that does, when it goes out within the window.
     */
    private void assertNextUpdateWaitsOnlyUntilThePreviousLands(
            final Prevalidation first, final Prevalidation nextBeforeLanding, final Prevalidation nextAfterLanding)
            throws PreCheckException {
        final var firstPayload = payload(Bytes.wrap(new byte[] {1}));
        final var nextPayload = payload(Bytes.wrap(new byte[] {2}));
        when(prevalidator.validate(eq(firstPayload), any(), any())).thenReturn(first);
        when(prevalidator.validate(eq(nextPayload), any(), any())).thenReturn(nextBeforeLanding, nextAfterLanding);

        assertThat(subject.submitBundle(firstPayload)).isTrue();
        assertThat(subject.submitBundle(nextPayload)).isTrue();
        verify(gossip, times(1)).submit(any());
        verify(counter("bundleSubmissionsSkipped_in_flight")).increment();

        assertThat(subject.submitBundle(nextPayload)).isTrue();
        verify(gossip, times(2)).submit(any());
    }

    /** A bundle aligned with {@link #CHANNEL} that delivers its messages 1 through {@code lastMessageId}. */
    private static Prevalidation delivering(final long lastMessageId) {
        return delivering(lastMessageId, 0L);
    }

    /**
     * A bundle that delivers messages through {@code lastMessageId}, checked against a channel that has received the
     * messages through {@code receivedThrough}.
     */
    private static Prevalidation delivering(final long lastMessageId, final long receivedThrough) {
        final var channel =
                CHANNEL.copyBuilder().receivedMessageId(receivedThrough).build();
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(lastMessageId + 1)
                        .receivedMessageId(0L)
                        .build())
                .build();
        return new Prevalidation(
                channel, new ValidatedBundle(content, List.of(ClprMessagePayload.DEFAULT), Bytes.EMPTY, false, false));
    }

    /**
     * A bundle checked against {@code channel} that delivers messages through {@code lastMessageId}, acknowledges this
     * ledger's messages through {@code ackedThrough} and, unless {@code manifestVersion} is zero, installs that manifest.
     */
    private static Prevalidation delivering(
            final ClprChannel channel, final long lastMessageId, final long ackedThrough, final long manifestVersion) {
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(lastMessageId + 1)
                        .receivedMessageId(ackedThrough)
                        .build());
        final boolean updatesManifest = manifestVersion > 0;
        if (updatesManifest) {
            content.newEndpointManifest(
                    ClprEndpointManifest.newBuilder().version(manifestVersion).build());
        }
        final List<ClprMessagePayload> newMessages =
                lastMessageId > channel.receivedMessageId() ? List.of(ClprMessagePayload.DEFAULT) : List.of();
        return new Prevalidation(
                channel,
                new ValidatedBundle(content.build(), newMessages, Bytes.EMPTY, updatesManifest, updatesManifest));
    }

    /** A bundle with no new messages that installs trust anchor {@code anchorId} on a channel trusting {@code current}. */
    private static Prevalidation rotatingTrustAnchor(final Bytes current, final Bytes anchorId) {
        final var channel = CHANNEL.copyBuilder().trustAnchorId(current).build();
        final var content = noNewMessages()
                .newTrustAnchor(Bytes.wrap(new byte[] {1}))
                .newTrustAnchorId(anchorId)
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, false));
    }

    /** A bundle with no new messages that installs manifest {@code version} on a channel at {@code current}. */
    private static Prevalidation updatingManifest(final long current, final long version) {
        final var channel =
                CHANNEL.copyBuilder().endpointManifestVersion(current).build();
        final var content = noNewMessages()
                .newEndpointManifest(
                        ClprEndpointManifest.newBuilder().version(version).build())
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, true));
    }

    /**
     * A bundle with no new messages that installs manifest {@code version} on a channel at {@code current}, and
     * acknowledges the channel's next DATA message, whose reply it does not carry.
     */
    private static Prevalidation updatingManifestAcknowledgingAnUnansweredDataMessage(
            final long current, final long version) {
        final var channel =
                CHANNEL.copyBuilder().endpointManifestVersion(current).build();
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(1L)
                        .build())
                .newEndpointManifest(
                        ClprEndpointManifest.newBuilder().version(version).build())
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, true), true);
    }

    /**
     * A bundle with no new messages that installs trust anchor {@code anchorId} and manifest {@code version}, on a
     * channel trusting {@code currentAnchor} at manifest {@code currentVersion}.
     */
    private static Prevalidation rotatingTrustAnchorAndManifest(
            final Bytes currentAnchor, final Bytes anchorId, final long currentVersion, final long version) {
        final var channel = CHANNEL.copyBuilder()
                .trustAnchorId(currentAnchor)
                .endpointManifestVersion(currentVersion)
                .build();
        final var content = noNewMessages()
                .newTrustAnchor(Bytes.wrap(new byte[] {1}))
                .newTrustAnchorId(anchorId)
                .newEndpointManifest(
                        ClprEndpointManifest.newBuilder().version(version).build())
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, true));
    }

    /** A bundle with no new messages from a peer at {@code peerStatus}, on a channel at {@code current}. */
    private static Prevalidation closing(final ClprChannelStatus current, final ClprChannelStatus peerStatus) {
        final var channel = CHANNEL.copyBuilder().status(current).build();
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(0L)
                        .status(peerStatus)
                        .build())
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, false));
    }

    /**
     * A bundle from a peer at {@code peerStatus} whose one message a channel at {@code current} has received; consensus
     * accepts it, and resumes the channel if it is paused.
     */
    private static Prevalidation allReceived(final ClprChannelStatus current, final ClprChannelStatus peerStatus) {
        final var channel =
                CHANNEL.copyBuilder().status(current).receivedMessageId(1L).build();
        final var content = ClprBundleContent.newBuilder()
                .messages(List.of(ClprMessagePayload.DEFAULT))
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(2L)
                        .receivedMessageId(0L)
                        .status(peerStatus)
                        .build())
                .build();
        final boolean closing = peerStatus == ClprChannelStatus.CLOSING;
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, closing, false));
    }

    /**
     * A bundle with no new messages from a closing peer that also installs manifest {@code version}, on a channel at
     * {@code current} and manifest {@code currentVersion}.
     */
    private static Prevalidation updatingManifestWhileClosing(
            final ClprChannelStatus current, final long currentVersion, final long version) {
        final var channel = CHANNEL.copyBuilder()
                .status(current)
                .endpointManifestVersion(currentVersion)
                .build();
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(0L)
                        .status(ClprChannelStatus.CLOSING)
                        .build())
                .newEndpointManifest(
                        ClprEndpointManifest.newBuilder().version(version).build())
                .build();
        return new Prevalidation(channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, true, true));
    }

    private static ClprBundleContent.Builder noNewMessages() {
        return ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(0L)
                        .build());
    }

    /**
     * A bundle whose one message an active channel has received, while the channel was last sent this ledger's
     * configuration of {@code lastSent} and the current one is of {@code current}.
     */
    private static Prevalidation allReceivedWithConfiguration(final Timestamp lastSent, final Timestamp current) {
        final var channel = CHANNEL.copyBuilder()
                .status(ClprChannelStatus.ACTIVE)
                .receivedMessageId(1L)
                .lastConfigTimestamp(lastSent)
                .build();
        final var content = ClprBundleContent.newBuilder()
                .messages(List.of(ClprMessagePayload.DEFAULT))
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(2L)
                        .receivedMessageId(0L)
                        .status(ClprChannelStatus.ACTIVE)
                        .build())
                .build();
        return new Prevalidation(
                channel, new ValidatedBundle(content, List.of(), Bytes.EMPTY, false, false), false, current);
    }

    /** A bundle aligned with {@link #CHANNEL} that carries nothing new, as a copy of the last applied bundle does. */
    private static Prevalidation repeatingLastApplied() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(0L)
                        .build())
                .build();
        return new Prevalidation(CHANNEL, new ValidatedBundle(content, List.of(), Bytes.EMPTY, false, false));
    }

    private static ClprInboundSyncLimits.Permit permit() {
        final var limits = new ClprInboundSyncLimits(HederaTestConfigBuilder.createConfigProvider(), new NoOpMetrics());
        if (limits.tryAdmit("192.0.2.1") instanceof ClprInboundSyncLimits.Admitted admitted) {
            return admitted.permit();
        }
        throw new AssertionError("the test stream was not admitted");
    }

    /**
     * A bundle with no new messages, checked against a channel that has received the peer's messages through
     * {@code receivedThrough}, that acknowledges this ledger's messages through {@code ackedThrough}.
     */
    private static Prevalidation acknowledging(final long receivedThrough, final long ackedThrough) {
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(receivedThrough + 1)
                        .receivedMessageId(ackedThrough)
                        .build())
                .build();
        return new Prevalidation(
                CHANNEL.copyBuilder().receivedMessageId(receivedThrough).build(),
                new ValidatedBundle(content, List.of(), Bytes.EMPTY, false, false));
    }

    /** A bundle with no new messages that acknowledges this ledger's messages through {@code ackedThrough}. */
    private static Prevalidation acknowledging(final long ackedThrough) {
        final var content = ClprBundleContent.newBuilder()
                .metadata(ClprQueueMetadata.newBuilder()
                        .nextMessageId(1L)
                        .receivedMessageId(ackedThrough)
                        .build())
                .build();
        return new Prevalidation(CHANNEL, new ValidatedBundle(content, List.of(), Bytes.EMPTY, false, false));
    }

    /** Runs the earliest turn the submitter scheduled, as the timer would. */
    private void runNextTurn() {
        assertThat(scheduled).isNotEmpty();
        scheduled.removeFirst().task().run();
    }

    /**
     * A payload for {@link #CHANNEL_ID}, distinct for each tag, whose bundle delivers the messages through the first id
     * from {@code 1} for which this node has rank {@code rank} among {@link #THREE_NODES}. Payloads of the same rank
     * deliver the same messages, as different encodings of them.
     */
    private ClprSyncPayload payloadRanked(final int rank, final int tag) {
        return payloadRanked(rank, tag, 1L);
    }

    /** As {@link #payloadRanked(int, int)}, delivering the messages through an id from {@code atLeast}. */
    private ClprSyncPayload payloadRanked(final int rank, final int tag, final long atLeast) {
        return payloadDelivering(tag, lastMessageRanked(rank, atLeast));
    }

    /**
     * A payload for {@link #CHANNEL_ID}, distinct for each tag, whose bundle delivers the messages through
     * {@code lastMessageId}; a test may stub its prevalidation again.
     */
    private ClprSyncPayload payloadDelivering(final int tag, final long lastMessageId) {
        final var payload = payload(Bytes.wrap(new byte[] {(byte) tag, (byte) (tag >> 8), (byte) (tag >> 16)}));
        try {
            lenient().when(prevalidator.validate(eq(payload), any(), any())).thenReturn(delivering(lastMessageId));
        } catch (final PreCheckException e) {
            throw new AssertionError(e);
        }
        return payload;
    }

    /**
     * The first last-message id from {@code atLeast} for which this node has rank {@code rank} among
     * {@link #THREE_NODES}: the nodes take turns by a bundle's channel and last message, not by its bytes.
     */
    private static long lastMessageRanked(final int rank, final long atLeast) {
        for (long id = atLeast; id < atLeast + 1_000; id++) {
            if (rankFor(id) == rank) {
                return id;
            }
        }
        throw new AssertionError("No last message from " + atLeast + " gives this node rank " + rank);
    }

    /** The first last-message id from {@code atLeast} for which this node waits for its turn among THREE_NODES. */
    private static long lastMessageWaiting(final long atLeast) {
        for (long id = atLeast; id < atLeast + 1_000; id++) {
            if (rankFor(id) > 0) {
                return id;
            }
        }
        throw new AssertionError("No last message from " + atLeast + " makes this node wait");
    }

    private static int rankFor(final long lastMessageId) {
        return ClprSubmissionStagger.rank(
                SELF_NODE_ID, THREE_NODES, ClprSubmissionStagger.turnKey(CHANNEL_ID, lastMessageId));
    }

    private static List<NodeInfo> roster(final Long... nodeIds) {
        return Stream.of(nodeIds)
                .<NodeInfo>map(nodeId -> new NodeInfoImpl(
                        nodeId,
                        AccountID.newBuilder().accountNum(3 + nodeId).build(),
                        1L,
                        List.of(),
                        null,
                        List.of(),
                        false,
                        null))
                .toList();
    }

    /** A task the submitter scheduled, and after how long. */
    private record Scheduled(Runnable task, Duration delay) {}
}
