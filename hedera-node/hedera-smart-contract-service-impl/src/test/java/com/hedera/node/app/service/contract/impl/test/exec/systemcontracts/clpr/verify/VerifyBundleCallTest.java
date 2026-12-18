// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.clpr.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_QUEUE_FULL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.senderPayloadBudget;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.ENDPOINT_MANIFEST_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.MESSAGE_QUEUE_STATE_ID;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.withSettings;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.block.stream.TssSignedBlockProof;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessageKey;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageReplyStatus;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.platform.state.StateItem;
import com.hedera.hapi.platform.state.StateKey;
import com.hedera.hapi.platform.state.StateValue;
import com.hedera.node.app.hapi.utils.blocks.HashUtils;
import com.hedera.node.app.hapi.utils.blocks.NativeTssVerifier;
import com.hedera.node.app.hapi.utils.blocks.StateProofVerifier;
import com.hedera.node.app.hapi.utils.blocks.TssVerifier;
import com.hedera.node.app.service.clpr.ReadableMessageQueueStore;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.service.clpr.impl.ClprHashUtils;
import com.hedera.node.app.service.clpr.impl.ClprHieroProofSupport;
import com.hedera.node.app.service.clpr.impl.ClprStateProofManager;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.clpr.impl.verifier.EvmClprVerifier;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify.VerifyBundleCall;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult;
import com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.node.app.spi.state.BlockProvenSnapshot;
import com.hedera.node.app.spi.state.BlockProvenSnapshotProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.BinaryState;
import com.swirlds.state.State;
import com.swirlds.state.binary.MerkleProof;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.hiero.base.crypto.DigestType;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link VerifyBundleCall}, in two flavours:
 *
 * <ul>
 *   <li>{@link CapturedFixtureReplay} — an offline replay of the verifier path against checked-in
 *       {@code .bin} fixtures captured from a real cross-ledger run.</li>
 *   <li>{@link ManifestOnlyBranch} — drives {@link VerifyBundleCall#execute} with a stubbed
 *       {@link TssVerifier} and synthetic {@link StateProof}s to cover the manifest-only recovery
 *       branch (spec §8.1.4).</li>
 *   <li>{@link BundleRange} — the bundle-scoped {@code next_message_id} derived from the proven
 *       message keys, and the rejection of message leaves that are not one contiguous run.</li>
 * </ul>
 */
class VerifyBundleCallTest {

    private static final Bytes CHANNEL_ID = Bytes.wrap(new byte[32]);

    /**
     * Offline replay of the {@code VerifyBundle} verifier path against checked-in fixtures captured
     * from a real cross-ledger run. The fixtures live next to this test on the classpath:
     *
     * <ul>
     *   <li>{@code stateProof.bin} — the raw {@code bundlePayload} bytes (serialized {@code StateProof}).</li>
     *   <li>{@code trustAnchor.bin} — the 64-byte peer ledger id that signed the bundle
     *       (i.e. the {@code Channel.trust_anchor} value the verifier was invoked with).</li>
     * </ul>
     *
     * <p>The test parses the proof and runs the same structural + TSS checks {@link VerifyBundleCall}
     * performs in production. A failure here means either (a) the checked-in fixture pair is
     * internally inconsistent (e.g. proof from one ledger paired with the other ledger's id), or
     * (b) something in the verifier / TSS chain has regressed in a way that breaks previously-valid
     * proofs.
     *
     * <p>To refresh the fixtures, temporarily make {@code VerifyBundleCall.execute(...)} write its
     * {@code bundlePayload} and {@code trustAnchor} to {@code verification-inputs/stateProof.bin} and
     * {@code verification-inputs/trustAnchor.bin} after verifying a bundle with messages, run an
     * end-to-end flow (e.g. {@code ClprHieroToHieroSuite.oneWayDelivery}), then copy the files from the
     * receiving node's working directory into this test's resource package.
     */
    @Nested
    class CapturedFixtureReplay {

        private static final String PROOF_RESOURCE = "stateProof.bin";
        private static final String TRUST_ANCHOR_RESOURCE = "trustAnchor.bin";

        @Test
        @DisplayName("checked-in stateProof.bin verifies against checked-in trustAnchor.bin")
        @Disabled("stateProof.bin was captured before the block-root Merkle tree migrated from SHA-384 to"
                + " SHA-256 (see StateProofVerifier), so its Merkle path no"
                + " longer reconstructs to the root hash the TSS signature was made over. Needs a fresh"
                + " capture via the procedure in this nested class's javadoc.")
        void capturedProofVerifiesAgainstCapturedTrustAnchor() throws IOException, ParseException {
            final byte[] proofBytes = loadResource(PROOF_RESOURCE);
            final byte[] trustAnchor = loadResource(TRUST_ANCHOR_RESOURCE);
            final var trustAnchorBytes = Bytes.wrap(trustAnchor);

            // 1) Parse the StateProof.
            final StateProof proof =
                    StateProof.PROTOBUF.parse(Bytes.wrap(proofBytes).toReadableSequentialData());

            // 2) Structural checks (mirror VerifyBundleCall.execute lines 121-145).
            assertThat(proof.hasSignedBlockProof())
                    .as("captured proof is missing signedBlockProof")
                    .isTrue();
            final var signature = proof.signedBlockProofOrThrow().blockSignature();
            assertThat(signature.length())
                    .as("captured proof has empty blockSignature")
                    .isPositive();

            byte[] blockRootHash = null;
            for (final var path : proof.paths()) {
                if (!path.hasStateItemLeaf()) {
                    continue;
                }
                blockRootHash = StateProofVerifier.computeBlockRootHashFromPath(
                        path, HashUtils.newMessageDigest(DigestType.SHA_256));
                break;
            }
            assertThat(blockRootHash)
                    .as("captured proof has no state-item-leaf path to root a block hash from")
                    .isNotNull();

            // 3) TSS aggregate-signature check against the captured trust anchor.
            //    Equivalent to VerifyBundleCall.execute line 120:
            //        tssVerifier.verifyTss(trustAnchorBytes, signature, Bytes.wrap(blockRootHash))
            final var ok = new NativeTssVerifier().verifyTss(trustAnchorBytes, signature, Bytes.wrap(blockRootHash));

            assertThat(ok)
                    .as(
                            "TSS verification FAILED: captured stateProof.bin is not signed by the "
                                    + "ledger identified by trustAnchor.bin (0x%s). The most common cause is "
                                    + "a mismatched capture — e.g. stateProof.bin from one ledger's outbound "
                                    + "bundle paired with the other ledger's id.",
                            trustAnchorBytes.toHex())
                    .isTrue();
        }

        private byte[] loadResource(final String name) throws IOException {
            try (final InputStream in = Objects.requireNonNull(
                    getClass().getResourceAsStream(name),
                    "missing test resource: " + name + " (expected next to "
                            + VerifyBundleCallTest.class.getSimpleName() + " on the classpath)")) {
                return in.readAllBytes();
            }
        }
    }

    /**
     * Covers the manifest-only recovery branch of {@link VerifyBundleCall} (spec §8.1.4): a
     * state-proven endpoint manifest with no channel leaf.
     *
     * <p>Each test drives {@link VerifyBundleCall#execute} with a stubbed {@link TssVerifier}
     * (returns true) so a synthetic {@link StateProof} reaches the extraction logic without a real
     * TSS-signed fixture — the same approach as {@code VerifyConfigCallTest}. The single-leaf cases
     * use a {@code nextPathIndex = -1} path that the real {@link StateProofVerifier} accepts as
     * self-rooting; the multi-leaf case stubs {@link StateProofVerifier} so two independent leaves
     * both verify against one block root, isolating the {@code messages.isEmpty()} guard.
     */
    @Nested
    class ManifestOnlyBranch extends CallTestBase {

        @BeforeEach
        void setUp() {
            givenDefaultConfig(frame);
        }

        private static final byte[] TRUST_ANCHOR = {1, 2, 3, 4};
        private static final Bytes SERVICE_ADDR = Bytes.wrap(new byte[20]);

        @Test
        @DisplayName("manifest-only bundle (no channel leaf) → SUCCESS with absent metadata + manifest")
        void manifestOnlyBundleSucceeds() {
            final var manifest = ClprEndpointManifest.newBuilder()
                    .version(2L)
                    .serviceAddress(SERVICE_ADDR)
                    .build();

            final var result = subject(singleLeafProof(manifestLeaf(manifest))).execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);

            final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat(decoded.size()).isEqualTo(5);
            // Member 0: absent-metadata sentinel — nextMessageId == 0.
            final Tuple metaTuple = decoded.get(0);
            assertThat(ClprVerifierAbi.isMetadataAbsent(metaTuple)).isTrue();
            // Members 1-3: no messages, no trust-anchor rotation.
            assertThat((byte[][]) decoded.get(1)).isEmpty();
            assertThat((byte[]) decoded.get(2)).isEmpty();
            assertThat((byte[]) decoded.get(3)).isEmpty();
            // Member 4: the proven manifest (version 2, matching service address).
            final Tuple manifestStruct = decoded.get(4);
            assertThat(((BigInteger) manifestStruct.get(0)).longValue()).isEqualTo(2L);
            assertThat((byte[]) manifestStruct.get(1)).isEqualTo(SERVICE_ADDR.toByteArray());
        }

        private final VersionedConfigImpl configuration = new VersionedConfigImpl(
                HederaTestConfigBuilder.create()
                        .withValue("clpr.verifyProofsAtSender", false)
                        .withValue("jumboTransactions.ethereumMaxCallDataSize", 64 * 1024)
                        .getOrCreateConfig(),
                0);
        private final ClprThrottles limits = ClprThrottles.newBuilder()
                .maxQueueDepth(10)
                .maxMessagesPerBundle(10)
                .maxMessagePayloadBytes(16 * 1024)
                .maxSyncBytes(4 * 1024 * 1024)
                .build();
        private final ClprLedgerConfiguration ledgerConfig =
                ClprLedgerConfiguration.newBuilder().throttles(limits).build();
        private final ClprBundleValidator validator = new ClprBundleValidator();

        @ParameterizedTest
        @ValueSource(ints = {30, 34})
        void terminalReplyDrainsDataBeforeLargerManifestInstalls(final int senderAnchorKiB) throws Exception {
            final var a = new Peer(22);
            final var b = new Peer(senderAnchorKiB);
            a.enqueue(data(12));
            b.apply(a.offerTo(b, false));
            final var reply = reply(4);
            b.enqueue(reply);
            b.rotateManifest(50211);

            final var standalone = validator.validate(
                    a.channel,
                    ClprBundleContent.newBuilder()
                            .newEndpointManifest(b.manifest)
                            .build(),
                    ledgerConfig);
            assertThatThrownBy(() -> a.apply(standalone)).has(responseCode(CLPR_QUEUE_FULL));

            final var delivery = b.offerTo(a, false);
            assertThat(delivery.shouldUpdateManifest()).isFalse();
            assertThat(delivery.newMessages()).containsExactly(reply);
            a.apply(delivery);
            assertThat(a.queue).isEmpty();

            a.apply(b.offerTo(a, false));
            assertThat(a.channel.endpointManifest()).isEqualTo(b.manifest);
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void emptyQueueRetriesWithReceiptThenInstallsStandaloneManifest(final boolean allowPureAck) throws Exception {
            final var a = new Peer(22);
            final var b = new Peer(34);
            b.enqueue(data(1));
            a.apply(b.offerTo(a, false));
            a.enqueue(reply(4));
            b.apply(a.offerTo(b, false));
            assertThat(b.queue).isEmpty();
            assertThat(a.queue).hasSize(1);
            b.rotateManifest(50211);

            final var first = b.offerTo(a, allowPureAck);
            assertThat(first.content().metadata()).isNull();
            assertThat(first.shouldUpdateManifest()).isTrue();
            assertThatThrownBy(() -> a.apply(first)).has(responseCode(CLPR_QUEUE_FULL));

            final var receipt = b.offerTo(a, allowPureAck);
            assertThat(receipt.shouldUpdateManifest()).isFalse();
            assertThat(receipt.newMessages()).isEmpty();
            assertThat(receipt.content().metadataOrThrow().receivedMessageId()).isOne();
            a.apply(receipt);
            assertThat(a.queue).isEmpty();
            // Receiving a pure ACK did not change A's advertised receive ID or manifest version.
            a.apply(b.offerTo(a, allowPureAck));
            assertThat(a.channel.endpointManifest()).isEqualTo(b.manifest);
        }

        @Test
        void simultaneousManifestRotationsDrainBothQueuesAfterTrafficStops() throws Exception {
            final var a = new Peer(18);
            final var b = new Peer(18);
            final var dataA = data(10);
            final var dataB = data(11);
            a.enqueue(dataA);
            b.enqueue(dataB);
            a.rotateManifest(50211);
            b.rotateManifest(50212);

            // Both combined proofs fit the wire but would strand the receiver's own admitted DATA.
            final var firstA = a.offerTo(b, false);
            final var firstB = b.offerTo(a, true);
            assertThat(firstA.newMessages()).containsExactly(dataA);
            assertThat(firstB.newMessages()).containsExactly(dataB);
            assertThat(firstA.shouldUpdateManifest()).isTrue();
            assertThat(firstB.shouldUpdateManifest()).isTrue();
            assertThatThrownBy(() -> b.apply(firstA)).has(responseCode(CLPR_QUEUE_FULL));
            assertThatThrownBy(() -> a.apply(firstB)).has(responseCode(CLPR_QUEUE_FULL));

            final var retryA = a.offerTo(b, false);
            final var retryB = b.offerTo(a, true);
            assertThat(retryA.shouldUpdateManifest()).isFalse();
            assertThat(retryB.shouldUpdateManifest()).isFalse();
            assertThat(retryA.newMessages()).containsExactly(dataA);
            assertThat(retryB.newMessages()).containsExactly(dataB);
            b.apply(retryA);
            a.apply(retryB);
            // Only the terminal replies generated by those deliveries remain to be sent.
            a.enqueue(reply(0));
            b.enqueue(reply(0));
            final var replyA = a.offerTo(b, false);
            final var replyB = b.offerTo(a, true);
            b.apply(replyA);
            a.apply(replyB);
            assertThat(a.channel.endpointManifest()).isEqualTo(b.manifest);
            assertThat(b.channel.endpointManifest()).isEqualTo(a.manifest);
            // Each peer with an outstanding reply polls the other for its receipt.
            a.apply(b.offerTo(a, true));
            b.apply(a.offerTo(b, true));
            assertThat(a.queue).isEmpty();
            assertThat(b.queue).isEmpty();
            assertThat(a.channel.ackedMessageId()).isEqualTo(2);
            assertThat(b.channel.ackedMessageId()).isEqualTo(2);
        }

        private static ClprMessagePayload data(final int kib) {
            return ClprMessagePayload.newBuilder()
                    .message(ClprMessage.newBuilder().messageData(Bytes.wrap(new byte[kib * 1024])))
                    .build();
        }

        private static ClprMessagePayload reply(final int kib) {
            return ClprMessagePayload.newBuilder()
                    .messageReply(ClprMessageReply.newBuilder()
                            .messageId(1)
                            .status(ClprMessageReplyStatus.SUCCESS)
                            .messageReplyData(Bytes.wrap(new byte[kib * 1024])))
                    .build();
        }

        /** Each peer offers proofs from its own queue and uses the other peer's committed receive ID and version. */
        private class Peer implements ReadableMessageQueueStore {
            private final Map<Long, ClprMessageValue> queue = new HashMap<>();
            private final ClprStateProofManager manager;
            private ClprEndpointManifest manifest = ClprEndpointManifest.newBuilder()
                    .version(1)
                    .serviceAddress(SERVICE_ADDR)
                    .build();
            private ClprChannel channel;

            Peer(final int anchorKiB) {
                final var zeroHash = Bytes.wrap(new byte[32]);
                channel = ClprChannel.newBuilder()
                        .channelId(CHANNEL_ID)
                        .status(ClprChannelStatus.ACTIVE)
                        .trustAnchor(Bytes.wrap(new byte[anchorKiB * 1024]))
                        .peerThrottles(limits)
                        .nextMessageId(1)
                        .receivedRunningHash(zeroHash)
                        .sentRunningHash(zeroHash)
                        .endpointManifest(manifest)
                        .endpointManifestVersion(manifest.version())
                        .build();
                final var state = mock(State.class, withSettings().extraInterfaces(BinaryState.class));
                final var binary = (BinaryState) state;
                given(binary.getKvPath(CHANNELS_STATE_ID, ProtoBytes.PROTOBUF.toBytes(new ProtoBytes(CHANNEL_ID))))
                        .willReturn(1L);
                lenient()
                        .when(binary.getSingletonPath(ENDPOINT_MANIFEST_STATE_ID))
                        .thenReturn(2L);
                given(binary.getKvPath(eq(MESSAGE_QUEUE_STATE_ID), any())).willAnswer(call -> {
                    final Bytes key = call.getArgument(1);
                    final long id = ClprMessageKey.PROTOBUF.parse(key).messageId();
                    return queue.containsKey(id) ? 2 + id : -1L;
                });
                given(binary.getMerkleProof(anyLong())).willAnswer(call -> {
                    final long path = call.getArgument(0);
                    final var leaf = switch (Math.toIntExact(path)) {
                        case 1 -> BundleRange.channelLeaf(channel);
                        case 2 -> manifestLeaf(manifest);
                        default -> keyedMessageLeaf(CHANNEL_ID, path - 2, queue.get(path - 2));
                    };
                    return new MerkleProof(leaf, List.of(), List.of());
                });
                final var snapshot = mock(BlockProvenSnapshot.class);
                given(snapshot.state()).willReturn(state);
                given(snapshot.path()).willReturn(MerklePath.DEFAULT);
                given(snapshot.tssSignature()).willReturn(Bytes.wrap(new byte[13_712]));
                given(snapshot.blockTimestamp()).willReturn(Timestamp.DEFAULT);
                final var snapshots = mock(BlockProvenSnapshotProvider.class);
                given(snapshots.latestSnapshot()).willReturn(Optional.of(snapshot));
                manager = new ClprStateProofManager(
                        snapshots, mock(TssVerifier.class), () -> configuration, mock(ClprHieroProofSupport.class));
            }

            @Override
            public ClprMessageValue getMessage(@NonNull final Bytes channelId, final long messageId) {
                return CHANNEL_ID.equals(channelId) ? queue.get(messageId) : null;
            }

            @Override
            public long sizeOfState() {
                return queue.size();
            }

            void rotateManifest(final int port) {
                manifest = manifest.copyBuilder()
                        .version(manifest.version() + 1)
                        .endpoints(ClprEndpoint.newBuilder()
                                .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                        .ipAddress("127.0.0.1")
                                        .port(port))
                                .tlsCertificate(Bytes.wrap(new byte[15 * 1024]))
                                .build())
                        .build();
            }

            void enqueue(final ClprMessagePayload payload) {
                assertThat(payload.protobufSize())
                        .isLessThanOrEqualTo((int) senderPayloadBudget(configuration, channel, limits.maxSyncBytes()));
                final var hash = ClprHashUtils.computeRunningHash(channel.sentRunningHash(), payload);
                queue.put(channel.nextMessageId(), new ClprMessageValue(payload, hash));
                channel = channel.copyBuilder()
                        .sentRunningHash(hash)
                        .nextMessageId(channel.nextMessageId() + 1)
                        .build();
            }

            ClprBundleValidator.ValidatedBundle offerTo(final Peer peer, final boolean allowPureAck) throws Exception {
                final var proof = Objects.requireNonNull(manager.buildBundleProof(
                        CHANNEL_ID,
                        peer.channel.receivedMessageId() + 1,
                        limits,
                        allowPureAck,
                        peer.channel.endpointManifestVersion() < manifest.version()));
                return receive(proof, peer.channel, ledgerConfig);
            }

            void apply(final ClprBundleValidator.ValidatedBundle delivery) throws Exception {
                validator.prevalidateCapacity(channel, delivery, limits, configuration, this);
                final var updated =
                        validator.channelAfterStateUpdates(channel, delivery, limits, configuration, this, false);
                final var ack = (ClprBundleValidator.ReplyValidation.AckedThrough)
                        validator.validateReplies(channel, delivery, this, limits.maxQueueDepth());
                assertThat(ack.acceptedMessageCount())
                        .isEqualTo(delivery.newMessages().size());
                queue.keySet().removeIf(id -> id <= ack.lastAckedMessageId());
                channel = updated.copyBuilder()
                        .ackedMessageId(ack.lastAckedMessageId())
                        .receivedMessageId(channel.receivedMessageId() + ack.acceptedMessageCount())
                        .receivedRunningHash(delivery.receivedRunningHash())
                        .build();
            }
        }

        private ClprBundleValidator.ValidatedBundle receive(
                final ClprStateProofManager.BundleProof proof,
                final ClprChannel receiver,
                final ClprLedgerConfiguration config)
                throws Exception {
            // The leaf contents are real. The synthetic Merkle paths stand in for a common signed block root.
            try (var merkle = mockStatic(StateProofVerifier.class)) {
                merkle.when(() -> StateProofVerifier.computeBlockRootHashFromPath(any(), any()))
                        .thenReturn(new byte[32]);
                merkle.when(() -> StateProofVerifier.verifyPath(any(), any(), any()))
                        .thenReturn(true);
                final var result = subject(proof.payload().toByteArray()).execute(frame);
                assertThat(result.responseCode()).isEqualTo(SUCCESS);
                final var content = new EvmClprVerifier(ContractID.DEFAULT)
                        .verifyBundleLocally(
                                proof.payload(),
                                Bytes.wrap(TRUST_ANCHOR),
                                CHANNEL_ID,
                                call -> Bytes.wrap(result.fullResult().output().toArray()));
                final var validator = new ClprBundleValidator();
                validator.validatePayloadSize(proof.payload(), config.throttlesOrThrow());
                validator.prevalidate(receiver, content, config);
                return validator.validate(receiver, content, config);
            }
        }

        @Test
        @DisplayName("no channel leaf + a message leaf alongside the manifest → rejected (messages.isEmpty() guard)")
        void bundleWithMessageAndManifestButNoChannelRejected() {
            final var manifest = ClprEndpointManifest.newBuilder()
                    .version(2L)
                    .serviceAddress(SERVICE_ADDR)
                    .build();
            final var message = messageValue(1);

            // Two independent leaves cannot share a self-rooting nextPathIndex=-1 root, so stub the
            // path verifier: both leaves verify against one block root and reach the branch together.
            // Without the messages.isEmpty() guard this would wrongly return manifestOnlySuccess.
            try (final var verifier = mockStatic(StateProofVerifier.class)) {
                verifier.when(() -> StateProofVerifier.computeBlockRootHashFromPath(any(), any()))
                        .thenReturn(new byte[32]);
                verifier.when(() -> StateProofVerifier.verifyPath(any(), any(), any()))
                        .thenReturn(true);

                final var result = subject(
                                multiLeafProof(manifestLeaf(manifest), keyedMessageLeaf(CHANNEL_ID, 1, message)))
                        .execute(frame);

                assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
                assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
            }
        }

        // ---- helpers ----

        private VerifyBundleCall subject(@NonNull final byte[] bundlePayload) {
            return new VerifyBundleCall(
                    mockEnhancement(),
                    gasCalculator,
                    bundlePayload,
                    TRUST_ANCHOR,
                    CHANNEL_ID.toByteArray(),
                    acceptingTss());
        }
    }

    /**
     * Covers how {@link VerifyBundleCall} places the bundle in the sender's queue: {@code next_message_id} is one past
     * the last proven message key, so the receiver's positional
     * {@code bundle_first_id = next_message_id - messages.length} holds for any range start — in particular for a
     * streaming bundle shaped from the peer's {@code received_message_id + 1} rather than
     * {@code acked_message_id + 1}.
     *
     * <p>Multi-leaf proofs stub {@link StateProofVerifier} so independent synthetic leaves share one block root,
     * isolating the range logic from Merkle-path construction.
     */
    @Nested
    class BundleRange extends CallTestBase {

        @BeforeEach
        void setUp() {
            givenDefaultConfig(frame);
        }

        private static final byte[] TRUST_ANCHOR = {1, 2, 3, 4};

        /**
         * The sender's Channel: nothing acked yet, messages 1..5 queued.
         */
        private static final ClprChannel CHANNEL = ClprChannel.newBuilder()
                .channelId(CHANNEL_ID)
                .ackedMessageId(0)
                .nextMessageId(6)
                .sentRunningHash(Bytes.wrap(new byte[32]))
                .receivedRunningHash(Bytes.wrap(new byte[32]))
                .status(ClprChannelStatus.ACTIVE)
                .build();

        @ParameterizedTest
        @ValueSource(ints = {0, 1, 31})
        void rejectsMissingOrTruncatedChannelContext(final int length) {
            final var result = new VerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            multiLeafProof(channelLeaf(CHANNEL)),
                            TRUST_ANCHOR,
                            new byte[length],
                            mock(TssVerifier.class))
                    .execute(frame);
            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("a bundle that carries the block timestamp path verifies against the leaf path's block root")
        void acceptsBundleCarryingTheTimestampPath() {
            final var digest = DigestType.SHA_256.buildDigest();
            final var timestamp = Timestamp.PROTOBUF.toBytes(new Timestamp(1_700_000_000L, 0));
            final var channelLeaf = channelLeaf(CHANNEL);
            final var hashedTimestamp = HashUtils.computeRawLeafHash(digest, timestamp);
            final var rightChild = HashUtils.computeVirtualMapStateLeafHash(digest, channelLeaf);
            final var blockRoot = HashUtils.joinHashes(digest, hashedTimestamp, rightChild);
            final var timestampPath = MerklePath.newBuilder()
                    .timestampLeaf(timestamp)
                    .siblings(SiblingNode.newBuilder()
                            .hash(Bytes.wrap(rightChild))
                            .build())
                    .nextPathIndex(-1)
                    .build();
            final var channelPath = MerklePath.newBuilder()
                    .stateItemLeaf(channelLeaf)
                    .siblings(SiblingNode.newBuilder()
                            .isLeft(true)
                            .hash(Bytes.wrap(hashedTimestamp))
                            .build())
                    .nextPathIndex(-1)
                    .build();
            final TssVerifier acceptingOnlyBlockRoot =
                    (ledgerId, signature, root) -> Arrays.equals(root.toByteArray(), blockRoot);

            final var result = new VerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            proofOf(channelPath, timestampPath),
                            TRUST_ANCHOR,
                            CHANNEL_ID.toByteArray(),
                            acceptingOnlyBlockRoot)
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final Tuple metadata = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                    .decode(result.fullResult().output().toArray())
                    .get(0);
            assertThat(nextMessageIdOf(metadata)).isEqualTo(CHANNEL.nextMessageId());
        }

        @Test
        void rejectsPureAckFromAnotherChannel() {
            final var other = CHANNEL.copyBuilder()
                    .channelId(Bytes.fromHex("01".repeat(32)))
                    .build();
            final var result = executeWithStubbedPathsForResult(channelLeaf(other));
            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given another channel's channel and message leaves, then the bundle is rejected")
        void givenAnotherChannelsBundle_thenRejected() {
            final var otherChannelId = Bytes.fromHex("01".repeat(32));
            final var other = CHANNEL.copyBuilder().channelId(otherChannelId).build();

            final var result = executeWithStubbedPathsForResult(
                    channelLeaf(other),
                    keyedMessageLeaf(otherChannelId, 1, messageValue(1)),
                    keyedMessageLeaf(otherChannelId, 2, messageValue(2)));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        }

        @Test
        @DisplayName("given a channel leaf keyed by another channel, then the bundle is rejected")
        void givenChannelLeafKeyedByAnotherChannel_thenRejected() {
            final var misKeyedChannelLeaf = keyedChannelLeaf(channelKey(Bytes.fromHex("01".repeat(32))), CHANNEL);

            final var result = executeWithStubbedPathsForResult(misKeyedChannelLeaf, messageLeaf(4));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given a channel leaf without a key, then the bundle is rejected")
        void givenChannelLeafWithoutKey_thenRejected() {
            final var result = executeWithStubbedPathsForResult(keyedChannelLeaf(null, CHANNEL), messageLeaf(4));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given two channel leaves, then the bundle is rejected")
        void givenTwoChannelLeaves_thenRejected() {
            final var result = executeWithStubbedPathsForResult(channelLeaf(CHANNEL), channelLeaf(CHANNEL));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given messages 4 and 5 with nothing acked, then nextMessageId is 6, one past the last key")
        void givenMessagesAboveAckedPlusOne_thenNextMessageIdIsOnePastTheLastKey() {

            final var metadata = executeWithStubbedPaths(channelLeaf(CHANNEL), messageLeaf(4), messageLeaf(5));

            assertThat(nextMessageIdOf(metadata)).isEqualTo(6L);
            assertThat((byte[]) metadata.get(1))
                    .isEqualTo(messageValue(5).runningHashAfterProcessing().toByteArray());
        }

        @Test
        @DisplayName("given messages 1 to 3 starting at acked + 1, then nextMessageId matches the unary formula")
        void givenMessagesStartingAtAckedPlusOne_thenNextMessageIdMatchesAckedPlusOnePlusSize() {

            final var metadata =
                    executeWithStubbedPaths(channelLeaf(CHANNEL), messageLeaf(1), messageLeaf(2), messageLeaf(3));

            assertThat(nextMessageIdOf(metadata)).isEqualTo(CHANNEL.ackedMessageId() + 1 + 3);
        }

        @Test
        @DisplayName("given a pure-ACK bundle whose sender's ack lags its queue, then nextMessageId is the channel's")
        void givenPureAckBundleWithLaggingAck_thenNextMessageIdIsTheChannels() {
            // The receiver already holds messages 1..5, but the sender has only seen our ack of 1 and 2. A pure-ACK
            // bundle must end at the sender's queue tip: acked + 1 would make the receiver read 3..5 as a replayed
            // prefix the bundle does not carry, and reject it.
            final var channel = CHANNEL.copyBuilder().ackedMessageId(2).build();

            final var metadata = executeWithStubbedPaths(channelLeaf(channel));

            assertThat(nextMessageIdOf(metadata)).isEqualTo(channel.nextMessageId());
        }

        @Test
        @DisplayName(
                "given the captured real bundle, then it verifies and nextMessageId is one past its last message key")
        void givenCapturedRealBundle_thenNextMessageIdIsOnePastItsLastMessageKey() throws IOException, ParseException {
            final byte[] proofBytes = loadResource("stateProof.bin");
            final byte[] trustAnchor = loadResource("trustAnchor.bin");
            final var proof = StateProof.PROTOBUF.parse(Bytes.wrap(proofBytes).toReadableSequentialData());
            final var messageIds = new ArrayList<Long>();
            ClprChannel channel = null;
            for (final var path : proof.paths()) {
                if (!path.hasStateItemLeaf()) {
                    continue;
                }
                final var item =
                        StateItem.PROTOBUF.parse(path.stateItemLeafOrThrow().toReadableSequentialData());
                if (item.valueOrThrow().hasClprServiceIMessageQueue()) {
                    messageIds.add(
                            item.keyOrThrow().clprServiceIMessageQueueOrThrow().messageId());
                } else if (item.valueOrThrow().hasClprServiceIChannels()) {
                    channel = item.valueOrThrow().clprServiceIChannelsOrThrow();
                }
            }
            assertThat(channel).as("captured proof carries a channel leaf").isNotNull();
            final long expectedNextMessageId =
                    messageIds.isEmpty() ? channel.nextMessageId() : messageIds.getLast() + 1;

            final var result = new VerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            proofBytes,
                            trustAnchor,
                            channel.channelId().toByteArray(),
                            new NativeTssVerifier())
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final Tuple decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat((byte[][]) decoded.get(1)).hasNumberOfRows(messageIds.size());
            assertThat(nextMessageIdOf(decoded.get(0))).isEqualTo(expectedNextMessageId);
        }

        @Test
        @DisplayName("given message leaves out of id order, then the messages are returned sorted by their proven ids")
        void givenMessageLeavesOutOfIdOrder_thenMessagesAreReturnedSortedByProvenId() throws ParseException {

            final var decoded = executeWithStubbedPathsForOutput(
                    channelLeaf(CHANNEL), messageLeaf(5), messageLeaf(3), messageLeaf(4));

            final Tuple metadata = decoded.get(0);
            assertThat(nextMessageIdOf(metadata)).isEqualTo(6L);
            // The running hash handed to the receiver is the one after the highest id, not after the last leaf.
            assertThat((byte[]) metadata.get(1))
                    .isEqualTo(messageValue(5).runningHashAfterProcessing().toByteArray());
            final var messageIds = new ArrayList<Long>();
            for (final byte[] payloadBytes : (byte[][]) decoded.get(1)) {
                final var payload = ClprMessagePayload.PROTOBUF.parse(
                        Bytes.wrap(payloadBytes).toReadableSequentialData());
                messageIds.add((long) payload.messageOrThrow().messageData().getByte(0));
            }
            assertThat(messageIds).containsExactly(3L, 4L, 5L);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("nonContiguousRuns")
        @DisplayName("given message leaves that are not one contiguous run of the channel, then the bundle is rejected")
        void givenNonContiguousMessageLeaves_thenRejected(final String description, final List<Bytes> messageLeaves) {
            final var leaves = new ArrayList<Bytes>();
            leaves.add(channelLeaf(CHANNEL));
            leaves.addAll(messageLeaves);

            final var result = executeWithStubbedPathsForResult(leaves.toArray(Bytes[]::new));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        }

        static Stream<Arguments> nonContiguousRuns() {
            final var otherChannelId = Bytes.wrap(new byte[] {7, 7, 7});
            return Stream.of(
                    Arguments.of("gap (4, 6)", List.of(messageLeaf(4), messageLeaf(6))),
                    Arguments.of("duplicate (4, 4)", List.of(messageLeaf(4), messageLeaf(4))),
                    Arguments.of("message id 0", List.of(messageLeaf(0), messageLeaf(1))),
                    Arguments.of("at the channel's nextMessageId (5, 6)", List.of(messageLeaf(5), messageLeaf(6))),
                    Arguments.of(
                            "key of another channel",
                            List.of(messageLeaf(4), keyedMessageLeaf(otherChannelId, 5, messageValue(5)))));
        }

        @Test
        @DisplayName("given a message leaf without a key, then the bundle is rejected")
        void givenMessageLeafWithoutKey_thenRejected() {
            final var keylessMessageLeaf = leaf(
                    null,
                    StateValue.newBuilder()
                            .clprServiceIMessageQueue(messageValue(4))
                            .build());

            final var result = executeWithStubbedPathsForResult(channelLeaf(CHANNEL), keylessMessageLeaf);

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given a message leaf keyed as another state, then the bundle is rejected")
        void givenMessageLeafWithNonMessageKey_thenRejected() {
            final var channelKey = StateKey.newBuilder()
                    .clprServiceIChannels(
                            ProtoBytes.newBuilder().value(CHANNEL_ID).build())
                    .build();
            final var misKeyedMessageLeaf = leaf(
                    channelKey,
                    StateValue.newBuilder()
                            .clprServiceIMessageQueue(messageValue(4))
                            .build());

            final var result = executeWithStubbedPathsForResult(channelLeaf(CHANNEL), misKeyedMessageLeaf);

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }

        @Test
        @DisplayName("given a message leaf without a payload, then the bundle is rejected")
        void givenMessageLeafWithoutPayload_thenRejected() {
            final var payloadlessMessage = messageValue(4)
                    .copyBuilder()
                    .payload((ClprMessagePayload) null)
                    .build();

            final var result = executeWithStubbedPathsForResult(
                    channelLeaf(CHANNEL), keyedMessageLeaf(CHANNEL_ID, 4, payloadlessMessage));

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        }

        private Tuple executeWithStubbedPaths(@NonNull final Bytes... leaves) {
            return executeWithStubbedPathsForOutput(leaves).get(0);
        }

        private Tuple executeWithStubbedPathsForOutput(@NonNull final Bytes... leaves) {
            final var result = executeWithStubbedPathsForResult(leaves);
            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            return ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
        }

        private PricedResult executeWithStubbedPathsForResult(@NonNull final Bytes... leaves) {
            try (var verifier = mockStatic(StateProofVerifier.class)) {
                verifier.when(() -> StateProofVerifier.computeBlockRootHashFromPath(any(), any()))
                        .thenReturn(new byte[32]);
                verifier.when(() -> StateProofVerifier.verifyPath(any(), any(), any()))
                        .thenReturn(true);
                return new VerifyBundleCall(
                                mockEnhancement(),
                                gasCalculator,
                                multiLeafProof(leaves),
                                TRUST_ANCHOR,
                                CHANNEL_ID.toByteArray(),
                                acceptingTss())
                        .execute(frame);
            }
        }

        private byte[] loadResource(final String name) throws IOException {
            try (InputStream input = Objects.requireNonNull(
                    VerifyBundleCallTest.class.getResourceAsStream(name), "missing test resource: " + name)) {
                return input.readAllBytes();
            }
        }

        private static long nextMessageIdOf(@NonNull final Tuple metadata) {
            return ((BigInteger) metadata.get(0)).longValue();
        }

        /**
         * A channel leaf keyed, as in real state, by the channel's own id.
         */
        private static Bytes channelLeaf(@NonNull final ClprChannel channel) {
            return keyedChannelLeaf(channelKey(channel.channelId()), channel);
        }

        private static Bytes keyedChannelLeaf(@Nullable final StateKey key, @NonNull final ClprChannel channel) {
            return leaf(
                    key, StateValue.newBuilder().clprServiceIChannels(channel).build());
        }

        private static StateKey channelKey(@NonNull final Bytes channelId) {
            return StateKey.newBuilder()
                    .clprServiceIChannels(
                            ProtoBytes.newBuilder().value(channelId).build())
                    .build();
        }

        private static Bytes messageLeaf(final long messageId) {
            return keyedMessageLeaf(CHANNEL_ID, messageId, messageValue(messageId));
        }
    }

    private static TssVerifier acceptingTss() {
        final var verifier = mock(TssVerifier.class);
        given(verifier.verifyTss(any(), any(), any())).willReturn(true);
        return verifier;
    }

    private static Bytes manifestLeaf(@NonNull final ClprEndpointManifest manifest) {
        return leaf(
                StateValue.newBuilder().clprServiceIEndpointManifest(manifest).build());
    }

    /**
     * A message leaf keyed, as in real state, by its {@code ClprMessageKey}.
     */
    private static Bytes keyedMessageLeaf(
            @NonNull final Bytes channelId, final long messageId, @NonNull final ClprMessageValue message) {
        final var key = StateKey.newBuilder()
                .clprServiceIMessageQueue(ClprMessageKey.newBuilder()
                        .channelId(channelId)
                        .messageId(messageId)
                        .build())
                .build();
        return leaf(
                key, StateValue.newBuilder().clprServiceIMessageQueue(message).build());
    }

    /**
     * A message value whose running hash and payload data both identify the message, so tests can tell which one was
     * returned and in what order.
     */
    private static ClprMessageValue messageValue(final long messageId) {
        final var runningHash = new byte[32];
        runningHash[31] = (byte) messageId;
        return ClprMessageValue.newBuilder()
                .payload(ClprMessagePayload.newBuilder()
                        .message(ClprMessage.newBuilder()
                                .messageData(Bytes.wrap(new byte[] {(byte) messageId}))
                                .build())
                        .build())
                .runningHashAfterProcessing(Bytes.wrap(runningHash))
                .build();
    }

    private static Bytes leaf(@NonNull final StateValue stateValue) {
        return leaf(null, stateValue);
    }

    private static Bytes leaf(@Nullable final StateKey key, @NonNull final StateValue stateValue) {
        final var item = StateItem.newBuilder().value(stateValue);
        if (key != null) {
            item.key(key);
        }
        return StateItem.PROTOBUF.toBytes(item.build());
    }

    /**
     * A single-leaf {@link StateProof} that {@code computeBlockRootHashFromPath} accepts: one
     * {@code state_item_leaf} path with {@code nextPathIndex = -1}, plus a signed block proof
     * carrying a non-empty (unchecked — the TssVerifier is stubbed) block signature.
     */
    private static byte[] singleLeafProof(@NonNull final Bytes leaf) {
        final var path =
                MerklePath.newBuilder().stateItemLeaf(leaf).nextPathIndex(-1).build();
        return proofOf(path);
    }

    /**
     * A multi-leaf {@link StateProof}, one path per leaf in order; use only with a stubbed {@link StateProofVerifier}.
     */
    private static byte[] multiLeafProof(@NonNull final Bytes... leaves) {
        final var paths = Arrays.stream(leaves)
                .map(leaf -> MerklePath.newBuilder()
                        .stateItemLeaf(leaf)
                        .nextPathIndex(-1)
                        .build())
                .toArray(MerklePath[]::new);
        return proofOf(paths);
    }

    private static byte[] proofOf(@NonNull final MerklePath... paths) {
        final var proof = StateProof.newBuilder()
                .paths(paths)
                .signedBlockProof(TssSignedBlockProof.newBuilder()
                        .blockSignature(Bytes.wrap(new byte[] {9, 9, 9, 9}))
                        .build())
                .build();
        return StateProof.PROTOBUF.toBytes(proof).toByteArray();
    }

    /** Gives the frame a default config, since {@link VerifyBundleCall} reads the block digest type from it. */
    private static void givenDefaultConfig(@NonNull final MessageFrame frame) {
        lenient().when(frame.getMessageFrameStack()).thenReturn(new ArrayDeque<>());
        lenient()
                .when(frame.getContextVariable(FrameUtils.CONFIG_CONTEXT_VARIABLE))
                .thenReturn(HederaTestConfigBuilder.createConfig());
    }
}
