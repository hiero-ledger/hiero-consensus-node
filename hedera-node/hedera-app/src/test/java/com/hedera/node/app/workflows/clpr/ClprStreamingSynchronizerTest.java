// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.MESSAGE_QUEUE_STATE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprBundleResponse;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.platform.state.StateItem;
import com.hedera.hapi.platform.state.StateKey;
import com.hedera.hapi.platform.state.StateValue;
import com.hedera.node.app.hapi.utils.blocks.TssVerifier;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.clpr.impl.ClprStateProofManager;
import com.hedera.node.app.service.clpr.impl.ReadableEndpointManifestStoreImpl;
import com.hedera.node.app.spi.state.BlockProvenSnapshot;
import com.hedera.node.app.spi.state.BlockProvenSnapshotProvider;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.app.workflows.clpr.ClprEndpointClient.ClprSyncException;
import com.hedera.node.app.workflows.clpr.ClprEndpointClientImpl.ClientException;
import com.hedera.node.app.workflows.clpr.ClprPeerSelector.SelectedPeer;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import com.hedera.node.config.testfixtures.ClprConfigBuilder;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.BinaryState;
import com.swirlds.state.State;
import com.swirlds.state.binary.MerkleProof;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Exercises the client side of the streaming sync protocol against a scripted peer: the message ordering,
 * the range the peer's request produces, the loop over several bundles, and how each way an exchange can end
 * is scored against the peer.
 */
@ExtendWith(MockitoExtension.class)
class ClprStreamingSynchronizerTest {

    private static final Bytes CHANNEL_ID =
            Bytes.fromHex("01000000000000000000000000000000000000000000000000000000000000ab");
    private static final Bytes OUTBOUND_BUNDLE = Bytes.wrap("outbound-bundle");
    private static final Bytes INBOUND_BUNDLE = Bytes.wrap("inbound-bundle");
    private static final String PEER_HOST = "10.0.0.1";
    private static final int PEER_PORT = 50211;
    /**
     * Non-empty dummy certificate bytes, so the endpoint is dialed over TLS; the client is stubbed via the cache, so the
     * bytes are never parsed.
     */
    private static final Bytes PEER_CERTIFICATE = Bytes.wrap(new byte[] {1, 2, 3});

    private static final String PEER_ID = PEER_HOST + ":" + PEER_PORT;
    private static final String DEFERRALS_COUNTED_AS_FAILURES = "outboundSyncDeferralsCountedAsFailures";

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private VersionedConfiguration versionedConfig;

    @Mock
    private ClprBundleSubmitter bundleSubmitter;

    @Mock
    private ClprStateProofManager stateProofManager;

    @Mock
    private ClprEndpointClientCache clientCache;

    @Mock
    private ClprEndpointClient client;

    @Mock
    private ClprStreamingSyncCall streamingCall;

    @Mock
    private ClprPeerSelector peerSelector;

    @Mock
    private Metrics metrics;

    private final Map<String, Counter> counters = new HashMap<>();

    private ClprStreamingSynchronizer subject;

    @BeforeEach
    void setUp() {
        lenient().when(configProvider.getConfiguration()).thenReturn(versionedConfig);
        lenient()
                .when(versionedConfig.getConfigData(ClprConfig.class))
                .thenReturn(ClprConfigBuilder.newBuilder()
                        .enabled(true)
                        .syncPeerExclusionEnabled(true)
                        .build());
        lenient()
                .when(versionedConfig.getConfigData(JumboTransactionsConfig.class))
                .thenReturn(HederaTestConfigBuilder.createConfig().getConfigData(JumboTransactionsConfig.class));
        // Simulate the configured digest type
        lenient()
                .when(versionedConfig.getConfigData(BlockStreamConfig.class))
                .thenReturn(HederaTestConfigBuilder.createConfig().getConfigData(BlockStreamConfig.class));
        // Peer selection is covered by ClprPeerSelectorTest; here it just hands back the one peer.
        lenient().when(peerSelector.selectEndpoint(any(), any())).thenReturn(new SelectedPeer(PEER_ID, endpoint()));
        lenient().when(clientCache.clientFor(any(), anyInt(), any(), any())).thenReturn(client);
        lenient().when(client.sync(any())).thenReturn(streamingCall);
        lenient().when(bundleSubmitter.submitBundle(any())).thenReturn(true);
        lenient()
                .when(metrics.getOrCreate(any(Counter.Config.class)))
                .thenAnswer(inv -> counters.computeIfAbsent(
                        inv.<Counter.Config>getArgument(0).getName(), name -> mock(Counter.class)));
        subject = new ClprStreamingSynchronizer(
                configProvider, bundleSubmitter, stateProofManager, clientCache, peerSelector, metrics);
    }

    @Test
    @DisplayName("given a 4 messages sequence, then the cycle completes with our bundle shaped by the peer's request")
    void givenFourMessaagesSequence_thenCompletesTheFourMessageCycle() throws Exception {
        givenBundleWithMessageCount(2);
        givenPeerMessages(payload(request(3L), INBOUND_BUNDLE), payload(null, null));

        synchronize(channel(6L, 0L, 2L));

        final var writes = captureWrites(2);
        // Message 1: our live request, and no bundle — ours can only be shaped once the peer's request is known.
        assertThat(writes.getFirst().bundleRequest()).isNotNull();
        assertThat(writes.getFirst().bundleRequest().currentReceivedMessageId()).isEqualTo(2L);
        assertThat(writes.getFirst().bundleResponse()).isNull();
        // Message 3: our bundle only; the request is one-shot.
        assertThat(writes.get(1).bundleRequest()).isNull();
        assertNotNull(writes.get(1).bundleResponse());
        assertThat(writes.get(1).bundleResponse().bundlePayload()).isEqualTo(OUTBOUND_BUNDLE);

        final var order = inOrder(streamingCall);
        order.verify(streamingCall).write(any());
        order.verify(streamingCall).read();
        order.verify(streamingCall).write(any());
        order.verify(streamingCall).read();
        order.verify(streamingCall).halfClose();
        order.verify(streamingCall).read();
        order.verify(streamingCall).close();

        // The peer holds up to 3, so the range starts at 4.
        verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), eq(4L), any(), eq(false), anyBoolean());
        verify(bundleSubmitter)
                .submitBundle(ClprSyncPayload.newBuilder()
                        .channelId(CHANNEL_ID)
                        .bundlePayload(INBOUND_BUNDLE)
                        .build());
        thenSuccessIsRecorded();
    }

    @Nested
    @DisplayName("empty outbound queue with the real proof builder")
    class EmptyQueueProofs {
        @Mock
        private BlockProvenSnapshotProvider snapshotProvider;

        @Mock
        private BlockProvenSnapshot snapshot;

        @Mock(extraInterfaces = BinaryState.class)
        private State provenState;

        @Mock
        private TssVerifier tssVerifier;

        @BeforeEach
        void useRealProofBuilder() {
            subject = new ClprStreamingSynchronizer(
                    configProvider,
                    bundleSubmitter,
                    new ClprStateProofManager(snapshotProvider, tssVerifier, configProvider, (proof, anchor) -> false),
                    clientCache,
                    peerSelector,
                    metrics,
                    3);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(
                value = ClprChannelStatus.class,
                names = {"CLOSING", "DRAINED"})
        @DisplayName("shutdown sends exactly one channel-only proof even when the peer's manifest is current")
        void sendsClosingStatusProofWithEmptyQueue(final ClprChannelStatus status) throws Exception {
            final var channel = channel(1L, 0L, 0L).copyBuilder().status(status).build();
            givenEmptyQueueSnapshot(channel);
            given(tssVerifier.verifyTss(any(), any(), any())).willReturn(true);
            givenPeerMessages(payload(currentManifestRequest(), null), payload(null, null));

            subject.synchronize(channel, List.of(endpoint()), 5L, 5L);

            final var writes = captureWrites(2);
            assertThat(writes.getFirst().bundleResponse()).isNull();
            final var bundle = writes.get(1).bundleResponseOrThrow().bundlePayload();
            final var proof = StateProof.PROTOBUF.parse(bundle.toReadableSequentialData());
            assertThat(proof.paths()).hasSize(1);
            assertThat(proof.signedBlockProofOrThrow().blockSignature()).isEqualTo(Bytes.wrap("block-signature"));
            final var item = StateItem.PROTOBUF.parse(
                    proof.paths().getFirst().stateItemLeafOrThrow().toReadableSequentialData());
            assertThat(item.keyOrThrow().clprServiceIChannelsOrThrow()).isEqualTo(new ProtoBytes(CHANNEL_ID));
            assertThat(item.valueOrThrow().clprServiceIChannelsOrThrow()).isEqualTo(channel);
            verify(tssVerifier).verifyTss(eq(Bytes.wrap("ledger-id")), eq(Bytes.wrap("block-signature")), any());
            verify(snapshotProvider).latestSnapshot();
            verify(snapshot).close();
            verify(streamingCall).halfClose();
            thenSuccessIsRecorded();
        }

        @Test
        @DisplayName("an ACTIVE channel with an empty queue and current manifest still sends no pure ACK")
        void skipsActiveChannelProofWithEmptyQueue() throws Exception {
            final var channel = channel(1L, 0L, 0L);
            givenEmptyQueueSnapshot(channel);
            givenPeerMessages(payload(currentManifestRequest(), null));

            subject.synchronize(channel, List.of(endpoint()), 5L, 5L);

            assertThat(captureWrites(1).getFirst().bundleResponse()).isNull();
            verifyNoInteractions(tssVerifier);
            verify(snapshot).close();
            verify(streamingCall).halfClose();
            thenSuccessIsRecorded();
        }

        private void givenEmptyQueueSnapshot(final ClprChannel channel) {
            final var binaryState = (BinaryState) provenState;
            final var key = new ProtoBytes(CHANNEL_ID);
            final var leaf = new StateItem(
                    StateKey.newBuilder().clprServiceIChannels(key).build(),
                    StateValue.newBuilder().clprServiceIChannels(channel).build());
            given(snapshotProvider.latestSnapshot()).willReturn(Optional.of(snapshot));
            given(snapshot.state()).willReturn(provenState);
            given(snapshot.blockTimestamp()).willReturn(new Timestamp(1L, 0));
            given(snapshot.path()).willReturn(MerklePath.DEFAULT);
            given(snapshot.tssSignature()).willReturn(Bytes.wrap("block-signature"));
            lenient().when(snapshot.ledgerId()).thenReturn(Bytes.wrap("ledger-id"));
            given(binaryState.getKvPath(CHANNELS_STATE_ID, ProtoBytes.PROTOBUF.toBytes(key)))
                    .willReturn(1L);
            given(binaryState.getMerkleProof(1L))
                    .willReturn(new MerkleProof(StateItem.PROTOBUF.toBytes(leaf), List.of(), List.of()));
            given(binaryState.getKvPath(eq(MESSAGE_QUEUE_STATE_ID), any())).willReturn(-1L);
        }

        private ClprBundleRequest currentManifestRequest() {
            return request(0L).copyBuilder().currentEndpointManifestVersion(5L).build();
        }
    }

    @Nested
    @DisplayName("peer request handling")
    class PeerRequestHandling {

        @Test
        @DisplayName("given a peer claiming a message we never sent, then our range falls back to acked_message_id + 1")
        void givenPeerOverClaims_thenRangeFallsBackToAcked() throws Exception {
            givenBundleWithMessageCount(2);
            givenPeerMessages(payload(request(6L), null), payload(null, null));

            synchronize(channel(6L, 2L, 0L));

            verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), eq(3L), any(), eq(false), anyBoolean());
        }

        @Test
        @DisplayName("given a peer that reports itself CLOSED, then no bundle is built for it")
        void givenClosedPeer_thenNoBundleIsBuilt() throws Exception {
            givenPeerMessages(payload(
                    ClprBundleRequest.newBuilder()
                            .currentReceivedMessageId(3L)
                            .currentStatus(ClprChannelStatus.CLOSED)
                            .build(),
                    null));

            synchronize(channel(6L, 0L, 0L));

            verify(stateProofManager, never()).buildBundleProof(any(), anyLong(), any(), anyBoolean(), anyBoolean());
            verify(streamingCall, times(1)).write(any());
            verify(streamingCall).halfClose();
        }
    }

    @Nested
    @DisplayName("endpoint manifest inclusion")
    class ManifestInclusion {

        @Test
        @DisplayName("given the peer reports a stale copy of our manifest, then our manifest is included")
        void givenPeerReportsStaleManifest_thenManifestIsIncluded() throws Exception {
            givenBundleWithMessageCount(2);
            givenPeerMessages(
                    payload(
                            ClprBundleRequest.newBuilder()
                                    .currentReceivedMessageId(0L)
                                    .currentEndpointManifestVersion(3L)
                                    .build(),
                            null),
                    payload(null, null));

            // The cached observation (5) says current; the peer's own report (3) says stale, and wins.
            subject.synchronize(channel(6L, 0L, 0L), List.of(endpoint()), 5L, 5L);

            verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), anyLong(), any(), eq(false), eq(true));
        }

        @Test
        @DisplayName("given no peer request, then our manifest is not included")
        void givenNoPeerRequest_thenUseCachedManifestVersion() throws Exception {
            givenBundleWithMessageCount(2);
            givenPeerMessages(payload(null, null), payload(null, null));

            subject.synchronize(channel(6L, 0L, 0L), List.of(endpoint()), 5L, 5L);

            verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), anyLong(), any(), eq(false), eq(false));
        }
    }

    @Test
    @DisplayName("given the bundle limit is lifted, then each bundle continues where the previous one stopped")
    void givenLiftedBundleLimit_thenEachBundleContinuesFromThePrevious() throws Exception {
        subject = newSubject(3);
        givenBundleWithMessageCount(2);
        givenPeerMessages(
                payload(request(0L), INBOUND_BUNDLE),
                payload(null, INBOUND_BUNDLE),
                payload(null, null),
                payload(null, null));

        synchronize(channel(101L, 0L, 0L));

        final var order = inOrder(stateProofManager);
        order.verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), eq(1L), any(), eq(false), anyBoolean());
        order.verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), eq(3L), any(), eq(false), anyBoolean());
        order.verify(stateProofManager).buildBundleProof(eq(CHANNEL_ID), eq(5L), any(), eq(false), anyBoolean());
        // One request plus three bundles; every inbound bundle is submitted.
        captureWrites(4);
        verify(bundleSubmitter, times(2)).submitBundle(any());
        verify(streamingCall).halfClose();
    }

    @Test
    @DisplayName("given the peer advertises a TLS certificate, then the stream is opened over TLS")
    void givenPeerAdvertisesTlsCertificate_thenStreamIsOpenedOverTls() throws Exception {
        givenMessageQueueIsEmpty();
        givenPeerMessages(payload(request(0L), null));

        synchronize(channel(1L, 0L, 0L));

        final var deadline = ArgumentCaptor.forClass(Deadline.class);
        // The advertised certificate is handed on, so the client accepts only a server presenting it.
        verify(clientCache).clientFor(eq(PEER_HOST), eq(PEER_PORT), eq(PEER_CERTIFICATE), deadline.capture());
        verify(client).sync(deadline.getValue());
        verify(streamingCall).halfClose();
    }

    @Test
    @DisplayName("given the peer advertises no TLS certificate, then the stream is opened in plaintext")
    void givenPeerAdvertisesNoTlsCertificate_thenStreamIsOpenedInPlaintext() throws Exception {
        givenMessageQueueIsEmpty();
        givenPeerMessages(payload(request(0L), null));
        final var plaintextEndpoint =
                endpoint().copyBuilder().tlsCertificate(Bytes.EMPTY).build();
        given(peerSelector.selectEndpoint(any(), any())).willReturn(new SelectedPeer(PEER_ID, plaintextEndpoint));

        synchronize(channel(1L, 0L, 0L));

        verify(clientCache).clientFor(eq(PEER_HOST), eq(PEER_PORT), eq(Bytes.EMPTY), any());
        verify(streamingCall).halfClose();
    }

    @Nested
    @DisplayName("inbound bundles")
    class InboundBundles {

        @Test
        @DisplayName("given a peer message whose bundle payload is empty, then nothing is submitted")
        void givenEmptyBundlePayload_thenNothingIsSubmitted() throws Exception {
            givenMessageQueueIsEmpty();
            givenPeerMessages(payload(request(0L), Bytes.EMPTY));

            synchronize(channel(1L, 0L, 0L));

            verifyNoInteractions(bundleSubmitter);
            thenSuccessIsRecorded();
        }

        @Test
        @DisplayName("given the peer keeps writing after our half-close, then its bundles are still submitted")
        void givenPeerWritesAfterHalfClose_thenItsBundlesAreSubmitted() throws Exception {
            givenMessageQueueIsEmpty();
            // We half-close right after the opening; the peer still writes before closing.
            givenPeerMessages(payload(request(0L), null), payload(null, INBOUND_BUNDLE));

            synchronize(channel(1L, 0L, 0L));

            final var order = inOrder(streamingCall, bundleSubmitter);
            order.verify(streamingCall).halfClose();
            order.verify(bundleSubmitter).submitBundle(any());
            thenSuccessIsRecorded();
        }
    }

    @Nested
    @DisplayName("failures")
    class Failures {

        @Test
        @DisplayName("given an opening reply for another channel, then no bundle is submitted and the stream ends")
        void givenOpeningReplyForAnotherChannel_thenNothingIsSubmittedAndStreamEnds() throws Exception {
            givenPeerMessages(payload(request(0L), INBOUND_BUNDLE)
                    .copyBuilder()
                    .channelId(Bytes.wrap(new byte[32]))
                    .build());

            synchronize(channel(6L, 0L, 0L));

            verifyNoInteractions(bundleSubmitter, stateProofManager);
            verify(streamingCall, times(1)).read();
            verify(streamingCall, times(1)).write(any());
            verify(streamingCall, never()).halfClose();
            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given a trailing reply for another channel, then its bundle is not submitted and draining ends")
        void givenTrailingReplyForAnotherChannel_thenNothingIsSubmittedAndDrainingEnds() throws Exception {
            givenMessageQueueIsEmpty();
            givenPeerMessages(
                    payload(request(0L), null),
                    payload(null, INBOUND_BUNDLE)
                            .copyBuilder()
                            .channelId(Bytes.wrap(new byte[32]))
                            .build(),
                    payload(null, INBOUND_BUNDLE));

            synchronize(channel(1L, 0L, 0L));

            verifyNoInteractions(bundleSubmitter);
            verify(streamingCall).halfClose();
            verify(streamingCall, times(2)).read();
            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given a write fails, then the peer is penalized and the stream is released")
        void givenWriteFails_thenPeerIsPenalizedAndStreamReleased() throws Exception {
            willThrow(new ClprSyncException("simulated write failure"))
                    .given(streamingCall)
                    .write(any());

            synchronize(channel(6L, 0L, 0L));

            verify(streamingCall).close();
            thenFailureIsRecorded();
            verifyNoInteractions(bundleSubmitter);
        }

        @Test
        @DisplayName("given the peer does not have the channel yet, then the peer is not penalized")
        void givenPeerDoesNotHaveChannelYet_thenPeerIsNotPenalized() throws Exception {
            given(streamingCall.read())
                    .willThrow(new ClprSyncException(
                            "Streaming sync read failed",
                            new StatusRuntimeException(Status.NOT_FOUND.withDescription("Channel not found"))));

            synchronize(channel(6L, 0L, 0L));

            verify(streamingCall).close();
            thenNoOutcomeIsRecorded();
            verifyNoInteractions(bundleSubmitter);
        }

        @ParameterizedTest
        @EnumSource(ClprSyncCloseReason.class)
        @DisplayName("given the peer closes the stream for a close reason it names, then the sync is recorded as a "
                + "deferral and counted under that reason")
        void givenPeerNamesACloseReason_thenDeferralIsRecorded(final ClprSyncCloseReason reason) throws Exception {
            given(streamingCall.read())
                    .willThrow(new ClprSyncException(
                            "Streaming sync read failed", reason.status().asException(reason.trailers())));

            synchronize(channel(6L, 0L, 0L));

            verify(streamingCall).close();
            thenDeferralIsRecorded();
            verifyNoInteractions(bundleSubmitter);
            for (final var other : ClprSyncCloseReason.values()) {
                verify(deferralCounter(other), times(other == reason ? 1 : 0)).increment();
            }
            verify(counter(DEFERRALS_COUNTED_AS_FAILURES), never()).increment();
        }

        @Test
        @DisplayName("given the peer's refusal surfaces on our first write, then the sync is recorded as a deferral")
        void givenRefusalSurfacesOnWrite_thenDeferralIsRecorded() throws Exception {
            final var busy = ClprSyncCloseReason.BUSY;
            willThrow(new ClprSyncException(
                            "Streaming sync write failed", busy.status().asException(busy.trailers())))
                    .given(streamingCall)
                    .write(any());

            synchronize(channel(6L, 0L, 0L));

            thenDeferralIsRecorded();
        }

        @Test
        @DisplayName("given the selector counts the deferral as a failure, then it is counted once, by the selector")
        void givenDeferralCountsAsFailure_thenItIsCountedOnce() throws Exception {
            final var busy = ClprSyncCloseReason.BUSY;
            given(streamingCall.read())
                    .willThrow(new ClprSyncException(
                            "Streaming sync read failed", busy.status().asException(busy.trailers())));
            given(peerSelector.recordDeferral(CHANNEL_ID, PEER_ID)).willReturn(true);

            synchronize(channel(6L, 0L, 0L));

            // The selector records the failure itself; recording it here as well would count it twice.
            thenDeferralIsRecorded();
            verify(deferralCounter(busy)).increment();
            verify(counter(DEFERRALS_COUNTED_AS_FAILURES)).increment();
        }

        @ParameterizedTest
        @EnumSource(
                value = Status.Code.class,
                names = {"RESOURCE_EXHAUSTED", "DEADLINE_EXCEEDED"})
        @DisplayName("given the same status with no close reason, as from our own deadline, then the peer is penalized")
        void givenStatusWithoutCloseReason_thenPeerIsPenalized(final Status.Code code) throws Exception {
            given(streamingCall.read())
                    .willThrow(new ClprSyncException(
                            "Streaming sync read failed", code.toStatus().asException()));

            synchronize(channel(6L, 0L, 0L));

            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given a close reason with a status it does not use, then the peer is penalized")
        void givenCloseReasonWithMismatchedStatus_thenPeerIsPenalized() throws Exception {
            given(streamingCall.read())
                    .willThrow(new ClprSyncException(
                            "Streaming sync read failed",
                            Status.UNAVAILABLE.asException(ClprSyncCloseReason.BUSY.trailers())));

            synchronize(channel(6L, 0L, 0L));

            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given the peer closes before replying, then the peer is penalized")
        void givenPeerClosesBeforeReplying_thenPeerIsPenalized() throws Exception {
            given(streamingCall.read()).willReturn(null);

            synchronize(channel(6L, 0L, 0L));

            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given the peer closes before answering our bundle, then the peer is penalized")
        void givenPeerClosesBeforeAnsweringBundle_thenPeerIsPenalized() throws Exception {
            givenBundleWithMessageCount(2);
            givenPeerMessages(payload(request(0L), null));

            synchronize(channel(6L, 0L, 0L));

            verify(streamingCall, never()).halfClose();
            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given the submitter refuses the peer's bundle, then the peer is penalized")
        void givenSubmissionRefused_thenPeerIsPenalized() throws Exception {
            givenMessageQueueIsEmpty();
            given(bundleSubmitter.submitBundle(any())).willReturn(false);
            givenPeerMessages(payload(null, INBOUND_BUNDLE));

            synchronize(channel(1L, 0L, 0L));

            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given a peer that never goes terminal, then the stream is cut off at the inbound message limit")
        void givenPeerNeverGoesTerminal_thenStreamIsCutAtInboundLimit() throws Exception {
            final int maxBundlesPerCycle = 3;
            subject = newSubject(maxBundlesPerCycle);
            givenBundleWithMessageCount(1);
            given(streamingCall.read()).willReturn(payload(request(0L), INBOUND_BUNDLE), payload(null, INBOUND_BUNDLE));

            synchronize(channel(1_000L, 0L, 0L));

            // The peer may send its opening, one answer per bundle of ours, and a terminal message; it is cut off at
            // the next message, which is never submitted.
            verify(streamingCall, times(maxBundlesPerCycle + 3)).read();
            verify(bundleSubmitter, times(maxBundlesPerCycle + 2)).submitBundle(any());
            verify(streamingCall).halfClose();
            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given a peer that never closes after our half-close, then draining stops at the inbound limit")
        void givenPeerNeverClosesAfterHalfClose_thenDrainStopsAtInboundLimit() throws Exception {
            givenMessageQueueIsEmpty();
            // Every message past the opening arrives after our half-close.
            given(streamingCall.read()).willReturn(payload(request(0L), null), payload(null, INBOUND_BUNDLE));

            synchronize(channel(1L, 0L, 0L));

            verify(streamingCall).halfClose();
            // The production limit: the opening, one answer per bundle exchange, a terminal message, then one more.
            verify(streamingCall, times(ClprBundleProducer.MAX_BUNDLE_EXCHANGES + 3))
                    .read();
            verify(streamingCall).close();
            thenFailureIsRecorded();
        }

        @Test
        @DisplayName("given the TLS client cannot be built, then the peer is penalized")
        void givenClientCannotBeBuilt_thenPeerIsPenalized() {
            given(clientCache.clientFor(any(), anyInt(), any(), any()))
                    .willThrow(new ClientException("bad TLS context", new IllegalArgumentException()));

            synchronize(channel(6L, 0L, 0L));

            thenFailureIsRecorded();
        }

        @Test
        void localResolverSaturationDefersSyncWithoutPenalizingPeer() {
            given(clientCache.clientFor(any(), anyInt(), any(), any()))
                    .willThrow(new RejectedExecutionException("DNS resolver busy"));
            synchronize(channel(6L, 0L, 0L));
            thenNoOutcomeIsRecorded();
            verifyNoInteractions(client);
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void unconfiguredLocalDestinationRecordsFailureBeforeCreatingChannel(final boolean useTls) {
            final var localEndpoint = endpoint()
                    .copyBuilder()
                    .tlsCertificate(useTls ? Bytes.wrap("certificate") : Bytes.EMPTY)
                    .build();
            given(peerSelector.selectEndpoint(any(), any())).willReturn(new SelectedPeer(PEER_ID, localEndpoint));
            final var realCache = new ClprEndpointClientCache(configProvider);
            subject = new ClprStreamingSynchronizer(
                    configProvider, bundleSubmitter, stateProofManager, realCache, peerSelector, metrics);

            try (final var transport = mockStatic(ClprEndpointClientImpl.class)) {
                synchronize(channel(6L, 0L, 0L));

                transport.verifyNoInteractions();
                thenFailureIsRecorded();
                verifyNoInteractions(stateProofManager, bundleSubmitter, client, streamingCall);
            } finally {
                realCache.shutdownAll();
            }
        }
    }

    @Nested
    @DisplayName("skipped syncs")
    class Skipped {

        @Test
        @DisplayName("given CLPR is disabled, then nothing is dialed, built or submitted")
        void givenClprDisabled_thenNothingHappens() {
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(ClprConfigBuilder.newBuilder().enabled(false).build());

            synchronize(channel(6L, 0L, 0L));

            verifyNoInteractions(clientCache, stateProofManager, bundleSubmitter, peerSelector);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(
                value = ClprChannelStatus.class,
                names = {"PENDING", "CLOSED"})
        @DisplayName("given a PENDING or CLOSED channel, then nothing is dialed, built or submitted")
        void givenIneligibleChannelStatus_thenNothingHappens(final ClprChannelStatus status) {
            synchronize(channel(6L, 0L, 0L).copyBuilder().status(status).build());

            verifyNoInteractions(clientCache, stateProofManager, bundleSubmitter, peerSelector);
        }

        @Test
        @DisplayName("given no peer can be selected, then nothing is dialed, built or submitted")
        void givenNoSelectablePeer_thenNothingHappens() {
            given(peerSelector.selectEndpoint(any(), any())).willReturn(null);

            synchronize(channel(6L, 0L, 0L));

            verifyNoInteractions(clientCache, stateProofManager, bundleSubmitter);
            thenNoOutcomeIsRecorded();
        }
    }

    /**
     * Runs the client against this node's own server-side session, as another Hiero node would answer it, to show
     * what a client that sends more per stream than this node's receiver limits allow sees.
     */
    @Nested
    @DisplayName("a client that runs longer sessions than this node's receiver limits")
    class LongerSessionClient {
        private final State receiverState = mock(State.class);
        private final ReadableChannelStore receiverChannels = mock(ReadableChannelStore.class);
        private final ClprBundleSubmitter receiverSubmitter = mock(ClprBundleSubmitter.class);
        // The receiver has nothing queued for the client, so its builder finds no bundle to send back.
        private final ClprStateProofManager receiverProofs = mock(ClprStateProofManager.class);

        @BeforeEach
        void connectEachStreamToANewReceiverSession() {
            lenient().when(receiverSubmitter.submitInboundBundle(any(), any())).thenReturn(true);
            given(client.sync(any())).willAnswer(ignored -> streamTo(newReceiverSession()));
        }

        @Test
        @DisplayName("given it sends as many bundles as the receiver allows, then its cycle completes")
        void atTheLimit_thenTheCycleCompletes() {
            subject = newSubject(ClprStreamingSyncSession.MAX_INBOUND_BUNDLES);
            givenOneBundlePerMessageThrough(2L);

            // Messages 1 and 2 are queued; the receiver has none of them.
            withReceiverAt(0L, () -> synchronize(channel(3L, 0L, 0L)));

            verify(receiverSubmitter, times(2)).submitInboundBundle(any(), any());
            thenSuccessIsRecorded();
        }

        @Test
        @DisplayName("given it sends one bundle more, then the receiver closes the stream without penalty, "
                + "and the next stream resumes where it stopped")
        void justOverTheLimit_thenTheNextStreamResumesWithoutPenalty() {
            subject = newSubject(ClprStreamingSyncSession.MAX_INBOUND_BUNDLES + 1);
            givenOneBundlePerMessageThrough(3L);

            // Messages 1 to 3 are queued; the receiver takes the two bundles within its limits and closes the stream
            // at the third with RESOURCE_EXHAUSTED and a close reason, which the client defers on.
            withReceiverAt(0L, () -> synchronize(channel(4L, 0L, 0L)));
            verify(receiverSubmitter, times(2)).submitInboundBundle(any(), any());
            thenDeferralIsRecorded();
            // The third bundle is the fourth message, so the message limit is the one it goes over.
            verify(deferralCounter(ClprSyncCloseReason.MESSAGE_LIMIT)).increment();

            // Those two bundles landed, so the receiver now asks from message 3, and a new stream carries the rest.
            withReceiverAt(2L, () -> synchronize(channel(4L, 0L, 0L)));

            verify(client, times(2)).sync(any());
            verify(receiverSubmitter, times(3)).submitInboundBundle(any(), any());
            verify(peerSelector).recordSuccess(CHANNEL_ID, PEER_ID);
            verify(peerSelector).recordDeferral(CHANNEL_ID, PEER_ID);
            verify(peerSelector, never()).recordFailure(any(), any());
        }

        private ClprStreamingSyncSession newReceiverSession() {
            final var limits =
                    new ClprInboundSyncLimits(HederaTestConfigBuilder.createConfigProvider(), new NoOpMetrics());
            if (!(limits.tryAdmit(null) instanceof ClprInboundSyncLimits.Admitted admitted)) {
                throw new AssertionError("the test stream was not admitted");
            }
            return new ClprStreamingSyncSession(
                    () -> new AutoCloseableWrapper<>(receiverState, () -> {}),
                    receiverSubmitter,
                    receiverProofs,
                    ignored -> 0L,
                    "receiver",
                    admitted.permit());
        }

        /**
         * Stubs the client's builder to pack one message per bundle, from wherever it is asked to start, until it
         * passes {@code lastQueuedMessageId} and reports the queue empty.
         */
        private void givenOneBundlePerMessageThrough(final long lastQueuedMessageId) {
            given(stateProofManager.buildBundleProof(any(), anyLong(), any(), anyBoolean(), anyBoolean()))
                    .willAnswer(inv -> {
                        final long firstMessageId = inv.getArgument(1);
                        return firstMessageId > lastQueuedMessageId
                                ? null
                                : new ClprStateProofManager.BundleProof(OUTBOUND_BUNDLE, 1, firstMessageId);
                    });
        }

        /**
         * A stream whose writes go to {@code session}: each reply is read in turn, and a stream the session ends with
         * an exception fails the next read with its status and trailers, as the transport would.
         */
        private ClprStreamingSyncCall streamTo(final ClprStreamingSyncSession session) throws ClprSyncException {
            final var call = mock(ClprStreamingSyncCall.class);
            final Deque<Object> fromReceiver = new ArrayDeque<>();
            willAnswer(invocation -> {
                        try {
                            final var reply = session.onMessage(
                                    ClprStreamingSyncPayload.PROTOBUF.toBytes(invocation.getArgument(0)));
                            if (reply != null) {
                                fromReceiver.add(reply);
                            }
                        } catch (final StatusRuntimeException e) {
                            fromReceiver.add(e);
                        }
                        return null;
                    })
                    .given(call)
                    .write(any());
            given(call.read()).willAnswer(invocation -> {
                final var next = fromReceiver.poll();
                if (next instanceof StatusRuntimeException e) {
                    throw new ClprSyncException("Streaming sync read failed", e);
                }
                return next;
            });
            return call;
        }

        /** Runs {@code body} with the receiver's channel at {@code receivedMessageId}, with nothing to send back. */
        private void withReceiverAt(final long receivedMessageId, final Runnable body) {
            lenient()
                    .when(receiverChannels.getChannel(CHANNEL_ID))
                    .thenReturn(channel(1L, 0L, receivedMessageId)
                            .copyBuilder()
                            .endpointManifestVersion(0L)
                            .build());
            try (var stores = mockConstruction(
                            ReadableStoreFactoryImpl.class,
                            (mock, context) -> lenient()
                                    .when(mock.readableStore(ReadableChannelStore.class))
                                    .thenReturn(receiverChannels));
                    var manifests = mockConstruction(
                            ReadableEndpointManifestStoreImpl.class,
                            (mock, context) -> lenient()
                                    .when(mock.get())
                                    .thenReturn(ClprEndpointManifest.newBuilder()
                                            .version(0L)
                                            .build()))) {
                body.run();
            }
        }
    }

    private ClprStreamingSynchronizer newSubject(final int maxBundlesPerCycle) {
        return new ClprStreamingSynchronizer(
                configProvider,
                bundleSubmitter,
                stateProofManager,
                clientCache,
                peerSelector,
                metrics,
                maxBundlesPerCycle);
    }

    private void synchronize(final ClprChannel channel) {
        subject.synchronize(channel, List.of(endpoint()), 0L, 0L);
    }

    private void thenSuccessIsRecorded() {
        verify(peerSelector).recordSuccess(CHANNEL_ID, PEER_ID);
        verify(peerSelector, never()).recordFailure(any(), any());
        verify(peerSelector, never()).recordDeferral(any(), any());
        verify(counter("outboundSyncs_succeeded")).increment();
    }

    private void thenFailureIsRecorded() {
        verify(peerSelector).recordFailure(CHANNEL_ID, PEER_ID);
        verify(peerSelector, never()).recordSuccess(any(), any());
        verify(peerSelector, never()).recordDeferral(any(), any());
    }

    /**
     * The peer closed the sync for a close reason; whether that counts as a failure is the selector's decision.
     */
    private void thenDeferralIsRecorded() {
        verify(peerSelector).recordDeferral(CHANNEL_ID, PEER_ID);
        verify(peerSelector, never()).recordSuccess(any(), any());
        verify(peerSelector, never()).recordFailure(any(), any());
        verify(counter("outboundSyncs_deferred_by_peer")).increment();
    }

    private void thenNoOutcomeIsRecorded() {
        verify(peerSelector, never()).recordSuccess(any(), any());
        verify(peerSelector, never()).recordFailure(any(), any());
        verify(peerSelector, never()).recordDeferral(any(), any());
    }

    private Counter deferralCounter(final ClprSyncCloseReason reason) {
        return counter("outboundSyncsDeferred_" + reason.name().toLowerCase(Locale.ROOT));
    }

    private Counter counter(final String name) {
        final var counter = counters.get(name);
        assertNotNull(counter, "no counter named " + name);
        return counter;
    }

    /**
     * Mocks the peer's messages in order, followed by its clean close.
     */
    private void givenPeerMessages(final ClprStreamingSyncPayload first, final ClprStreamingSyncPayload... rest)
            throws ClprSyncException {
        final var scripted = new ClprStreamingSyncPayload[rest.length + 1];
        System.arraycopy(rest, 0, scripted, 0, rest.length);
        scripted[rest.length] = null;
        given(streamingCall.read()).willReturn(first, scripted);
    }

    /**
     * Stubs the builder to pack {@code messageCount} messages from whatever start it is given.
     */
    private void givenBundleWithMessageCount(final int messageCount) {
        given(stateProofManager.buildBundleProof(any(), anyLong(), any(), anyBoolean(), anyBoolean()))
                .willAnswer(inv -> {
                    final long firstMessageId = inv.getArgument(1);
                    return new ClprStateProofManager.BundleProof(
                            OUTBOUND_BUNDLE, messageCount, firstMessageId + messageCount - 1);
                });
    }

    /**
     * Stubs the builder to find nothing queued for the peer, so the client half-closes right after the peer's opening
     * message. Pair it with a channel that has nothing queued ({@code next_message_id = 1}) so the data agrees with the
     * stub.
     */
    private void givenMessageQueueIsEmpty() {
        given(stateProofManager.buildBundleProof(any(), anyLong(), any(), anyBoolean(), anyBoolean()))
                .willReturn(null);
    }

    private List<ClprStreamingSyncPayload> captureWrites(final int expected) throws ClprSyncException {
        final var captor = ArgumentCaptor.forClass(ClprStreamingSyncPayload.class);
        verify(streamingCall, times(expected)).write(captor.capture());
        return captor.getAllValues();
    }

    private static ClprChannel channel(
            final long nextMessageId, final long ackedMessageId, final long receivedMessageId) {
        return ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .status(ClprChannelStatus.ACTIVE)
                .nextMessageId(nextMessageId)
                .ackedMessageId(ackedMessageId)
                .receivedMessageId(receivedMessageId)
                .peerThrottles(ClprThrottles.newBuilder()
                        .maxMessagesPerBundle(5)
                        .maxSyncBytes(1024 * 1024)
                        .build())
                .build();
    }

    private static ClprEndpoint endpoint() {
        return ClprEndpoint.newBuilder()
                .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                        .ipAddress(PEER_HOST)
                        .port(PEER_PORT)
                        .build())
                .tlsCertificate(PEER_CERTIFICATE)
                .build();
    }

    private static ClprBundleRequest request(final long currentReceivedMessageId) {
        return ClprBundleRequest.newBuilder()
                .currentReceivedMessageId(currentReceivedMessageId)
                .currentStatus(ClprChannelStatus.ACTIVE)
                .build();
    }

    private static ClprStreamingSyncPayload payload(
            @Nullable final ClprBundleRequest request, @Nullable final Bytes bundle) {
        return ClprStreamingSyncPayload.newBuilder()
                .channelId(CHANNEL_ID)
                .bundleRequest(request)
                .bundleResponse(
                        bundle == null
                                ? null
                                : ClprBundleResponse.newBuilder()
                                        .bundlePayload(bundle)
                                        .build())
                .build();
    }
}
