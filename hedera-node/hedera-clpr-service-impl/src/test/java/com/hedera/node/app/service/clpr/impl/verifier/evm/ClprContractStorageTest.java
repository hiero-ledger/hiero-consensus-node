// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.evm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClprContractStorageTest {

    private static final HexFormat HEX = HexFormat.of();

    private static final byte[] CHANNEL_ID =
            HEX.parseHex("3c5b7a99b8d7f61534537291b0cfee0d2c4b6a89a8c7e60524436281a0bfdefd");

    // The Channel slot keys of CHANNEL_ID, from foundry: cast keccak $(cast abi-encode "f(bytes32,uint256)"
    // <channelId> 11), plus the offsets 1, 2, 4, 5 and 15.
    private static final byte[] STATUS_AND_NEXT_MESSAGE_ID_SLOT =
            HEX.parseHex("84a3a2a33f3a9d2d4bdfb74276b46bd8cfd61cb5498b54f182ee03cfbcbdedcf");
    private static final byte[] RECEIVED_MESSAGE_ID_SLOT =
            HEX.parseHex("84a3a2a33f3a9d2d4bdfb74276b46bd8cfd61cb5498b54f182ee03cfbcbdedd0");
    private static final byte[] SENT_RUNNING_HASH_SLOT =
            HEX.parseHex("84a3a2a33f3a9d2d4bdfb74276b46bd8cfd61cb5498b54f182ee03cfbcbdedd2");
    private static final byte[] RECEIVED_RUNNING_HASH_SLOT =
            HEX.parseHex("84a3a2a33f3a9d2d4bdfb74276b46bd8cfd61cb5498b54f182ee03cfbcbdedd3");
    private static final byte[] ENDPOINT_MANIFEST_VERSION_SLOT =
            HEX.parseHex("84a3a2a33f3a9d2d4bdfb74276b46bd8cfd61cb5498b54f182ee03cfbcbdeddd");

    // The slot of _messageQueues[CHANNEL_ID][41].runningHashAfterProcessing, from foundry: cast keccak $(cast
    // abi-encode "f(uint256,bytes32)" 41 $(cast keccak $(cast abi-encode "f(bytes32,uint256)" <channelId> 1))), plus 1.
    // The inner hash is the slot of the queue _messageQueues[CHANNEL_ID], the outer one the slot of its MessageValue
    // for message 41, which starts with payload; runningHashAfterProcessing is the next field.
    private static final byte[] MESSAGE_41_RUNNING_HASH_SLOT =
            HEX.parseHex("590a85c36b51e139a7e7424c1dbef9db66afed642cb44fb36e55b9eb510e2186");

    /** A slot outside the Channel struct, standing for the last message's running-hash slot. */
    private static final byte[] MESSAGE_SLOT =
            HEX.parseHex("0000000000000000000000000000000000000000000000000000000000000042");

    /** The peer's next outgoing message ID in {@link #queueStorage()}: it has queued messages up to 41. */
    private static final long NEXT_MESSAGE_ID = 42L;

    /** The highest message the peer has seen acknowledged in {@link #queueStorage()}. */
    private static final long ACKED_MESSAGE_ID = 16L;

    @Nested
    class AddProvenSlot {

        @Test
        @DisplayName("given a slot added twice, then addProvenSlot rejects the second one")
        void givenSlotAddedTwice_thenThrowsProofException() {
            final ClprContractStorage storage = new ClprContractStorage();
            storage.addProvenSlot(MESSAGE_SLOT, bytes(32, 1));

            assertThatThrownBy(() -> storage.addProvenSlot(MESSAGE_SLOT, bytes(32, 2)))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("duplicate proven slot 0x" + HEX.formatHex(MESSAGE_SLOT));
        }

        @Test
        @DisplayName("given a key shorter than 32 bytes, then addProvenSlot left-pads it to 32 bytes")
        void givenShortKey_thenLeftPadsIt() {
            final ClprContractStorage storage = new ClprContractStorage();
            storage.addProvenSlot(new byte[] {0x42}, bytes(32, 1));

            // The padded key is the same slot as MESSAGE_SLOT, so adding it again is a duplicate.
            assertThatThrownBy(() -> storage.addProvenSlot(MESSAGE_SLOT, bytes(32, 2)))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("duplicate proven slot");
        }

        @Test
        @DisplayName("given a 33-byte key, then addProvenSlot rejects it")
        void givenKeyLongerThan32Bytes_thenThrowsProofException() {
            final ClprContractStorage storage = new ClprContractStorage();

            assertThatThrownBy(() -> storage.addProvenSlot(new byte[33], bytes(32, 1)))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("slotKey is longer than 32 bytes (33)");
        }

        @Test
        @DisplayName("given the value changed after it was added, then the storage keeps the added value")
        void givenValueChangedAfterAdding_thenKeepsAddedValue() {
            final byte[] sent = bytes(32, 0x40);
            final ClprContractStorage storage =
                    storage(channelSlot0(1L, 3), channelSlot1(0L), sent, bytes(32, 0x50), manifestSlot(0L));
            final byte[] added = sent.clone();

            sent[0] ^= 1;

            assertThat(storage.decodeQueueMetadata(CHANNEL_ID).sentRunningHash())
                    .isEqualTo(added);
        }
    }

    @Nested
    class DecodeQueueMetadata {

        @Test
        @DisplayName(
                "given the channel's slots under the keys derived from its id, then decodeQueueMetadata reads every field")
        void givenChannelSlotsAtDerivedKeys_thenDecodesAllFields() {
            final byte[] sent = bytes(32, 0x40);
            final byte[] received = bytes(32, 0x50);
            final ClprContractStorage storage = storage(
                    channelSlot0(0x0102030405060708L, 3),
                    channelSlot1(0x1112131415161718L),
                    sent,
                    received,
                    manifestSlot(42L));

            final ProvenQueueMetadata metadata = storage.decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.nextMessageId()).isEqualTo(0x0102030405060708L);
            assertThat(metadata.status()).isEqualTo(3);
            assertThat(metadata.receivedMessageId()).isEqualTo(0x1112131415161718L);
            assertThat(metadata.sentRunningHash()).isEqualTo(sent);
            assertThat(metadata.receivedRunningHash()).isEqualTo(received);
            // proven from the offset-15 slot, never from relayed content
            assertThat(metadata.endpointManifestVersion()).isEqualTo(42L);
        }

        @Test
        @DisplayName("given the slots added in another order, then decodeQueueMetadata decodes the same metadata")
        void givenSlotsAddedInAnotherOrder_thenDecodesTheSameMetadata() {
            // The same slots as defaultStorage(), in reverse order.
            final ClprContractStorage storage = new ClprContractStorage();
            storage.addProvenSlot(ENDPOINT_MANIFEST_VERSION_SLOT, manifestSlot(1L));
            storage.addProvenSlot(RECEIVED_RUNNING_HASH_SLOT, bytes(32, 2));
            storage.addProvenSlot(SENT_RUNNING_HASH_SLOT, bytes(32, 1));
            storage.addProvenSlot(RECEIVED_MESSAGE_ID_SLOT, channelSlot1(0L));
            storage.addProvenSlot(STATUS_AND_NEXT_MESSAGE_ID_SLOT, channelSlot0(1L, 3));

            final ProvenQueueMetadata metadata = storage.decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata)
                    .usingRecursiveComparison()
                    .isEqualTo(defaultStorage().decodeQueueMetadata(CHANNEL_ID));
        }

        @ParameterizedTest(name = "{0} slots")
        @ValueSource(ints = {0, 4, 7})
        @DisplayName("given neither 5 nor 6 slots, then decodeQueueMetadata rejects the storage")
        void givenNeitherFiveNorSixSlots_thenThrowsProofException(final int slotCount) {
            assertThatThrownBy(() -> storageWithSlotCount(slotCount).decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("invalid contract storage: expected 5 or 6 slots, but found " + slotCount);
        }

        @Test
        @DisplayName("given the slots of another channel, then decodeQueueMetadata rejects them")
        void givenAnotherChannelId_thenThrowsProofException() {
            final byte[] otherChannelId = CHANNEL_ID.clone();
            otherChannelId[0] ^= 1;

            assertThatThrownBy(() -> defaultStorage().decodeQueueMetadata(otherChannelId))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining(
                            "incoming bundle does not belong to channel 0x" + HEX.formatHex(otherChannelId)
                                    + ": none of the proven storage slots is a slot of that channel");
        }

        @ParameterizedTest(name = "{0} other slot(s)")
        @ValueSource(ints = {1, 2})
        @DisplayName(
                "given other slots in place of the manifest-version slot, then decodeQueueMetadata rejects the storage")
        void givenOtherSlotsInPlaceOfManifestVersionSlot_thenThrowsProofException(final int otherSlotCount) {
            final ClprContractStorage storage = storageWithoutManifestVersionSlot();
            for (int i = 0; i < otherSlotCount; i++) {
                storage.addProvenSlot(new byte[] {(byte) (0x42 + i)}, bytes(32, 0x60 + i));
            }

            assertThatThrownBy(() -> storage.decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("proven storage is missing the channel's ENDPOINT_MANIFEST_VERSION slot");
        }

        @Test
        @DisplayName("given the queue's message counters, then decodeQueueMetadata reads the acked message id")
        void givenQueueCounters_thenDecodesAckedMessageId() {
            assertThat(queueStorage().decodeQueueMetadata(CHANNEL_ID).ackedMessageId())
                    .isEqualTo(ACKED_MESSAGE_ID);
        }

        @Test
        @DisplayName("given an acked message id of 2^63, then decodeQueueMetadata rejects the storage")
        void givenAckedMessageIdOf2Pow63_thenThrowsProofException() {
            // 2^63 is Long.MIN_VALUE when read as a signed long.
            final ClprContractStorage storage = queueStorage(NEXT_MESSAGE_ID, Long.MIN_VALUE);

            assertThatThrownBy(() -> storage.decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessage("ClprContractStorage: ackedMessageId 9223372036854775808 exceeds 2^63 - 1");
        }

        @Test
        @DisplayName("given a status byte of 0xFF, then decodeQueueMetadata reads it unsigned")
        void givenStatusByteFF_thenDecodesItUnsigned() {
            final ClprContractStorage storage =
                    storage(channelSlot0(0L, 0xFF), channelSlot1(0L), bytes(32, 1), bytes(32, 2), manifestSlot(0L));

            assertThat(storage.decodeQueueMetadata(CHANNEL_ID).status()).isEqualTo(255);
        }

        @Test
        @DisplayName("given fully packed slots, then decodeQueueMetadata ignores the bytes outside the decoded fields")
        void givenFullyPackedSlots_thenIgnoresBytesOutsideDecodedFields() {
            // Only the nextMessageId/status/receivedMessageId/ackedMessageId windows are read; verifier/reply bytes are
            // not.
            final byte[] slot0 = bytes(32, 0x80);
            putUint64(slot0, 3, 7L);
            slot0[11] = 2;
            final byte[] slot1 = bytes(32, 0x90);
            putUint64(slot1, 16, 9L);
            putUint64(slot1, 24, 5L);

            final ProvenQueueMetadata metadata = storage(slot0, slot1, bytes(32, 1), bytes(32, 2), manifestSlot(0L))
                    .decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.nextMessageId()).isEqualTo(7L);
            assertThat(metadata.status()).isEqualTo(2);
            assertThat(metadata.receivedMessageId()).isEqualTo(9L);
            assertThat(metadata.ackedMessageId()).isEqualTo(5L);
        }

        @Test
        @DisplayName("given a 31-byte channel id, then decodeQueueMetadata rejects it")
        void givenShortChannelId_thenThrowsIllegalArgumentException() {
            assertThatThrownBy(() -> defaultStorage().decodeQueueMetadata(new byte[31]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("channelId must be 32 bytes, got 31");
        }

        @Test
        @DisplayName("given a null channel id, then decodeQueueMetadata throws NullPointerException")
        void givenNullChannelId_thenThrowsNullPointerException() {
            assertThatThrownBy(() -> defaultStorage().decodeQueueMetadata(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("channelId");
        }
    }

    @Nested
    class DecodeLastMessage {

        /** A next message id far past the probe window after {@code ACKED_MESSAGE_ID}. */
        private static final long LONG_QUEUE_NEXT_MESSAGE_ID = 2L * ClprContractStorage.MAX_LAST_MESSAGE_PROBES;

        /** The last message the search tries after {@code ACKED_MESSAGE_ID}, other than the last queued one. */
        private static final long LAST_PROBED_MESSAGE_ID =
                ACKED_MESSAGE_ID + ClprContractStorage.MAX_LAST_MESSAGE_PROBES;

        @Test
        @DisplayName("given only the Channel slots, then decodeQueueMetadata returns no last message")
        void givenOnlyChannelSlots_thenReturnsNoLastMessage() {
            final ProvenQueueMetadata metadata = queueStorage().decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.lastBundleMessageId()).isZero();
            assertThat(metadata.lastMessageRunningHash()).isEqualTo(new byte[32]);
        }

        @Test
        @DisplayName(
                "given the running-hash slot of message 41 computed by foundry, then decodeQueueMetadata returns it")
        void givenRunningHashSlotOfMessage41FromFoundry_thenReturnsMessage41() {
            final byte[] runningHash = bytes(32, 0x60);
            final ClprContractStorage storage = queueStorage();
            storage.addProvenSlot(MESSAGE_41_RUNNING_HASH_SLOT, runningHash);

            final ProvenQueueMetadata metadata = storage.decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.lastBundleMessageId()).isEqualTo(41L);
            assertThat(metadata.lastMessageRunningHash()).isEqualTo(runningHash);
        }

        @ParameterizedTest
        @MethodSource("messagesTheSearchFinds")
        @DisplayName("given the running-hash slot of a message the search tries, then decodeQueueMetadata returns it")
        void givenRunningHashSlotOfAMessageTheSearchTries_thenReturnsItAndItsRunningHash(
                final long nextMessageId, final long ackedMessageId, final long messageId) {
            final byte[] runningHash = bytes(32, 0x60);
            final ClprContractStorage storage = queueStorage(nextMessageId, ackedMessageId);
            storage.addProvenSlot(messageRunningHashSlot(CHANNEL_ID, messageId), runningHash);

            final ProvenQueueMetadata metadata = storage.decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.lastBundleMessageId()).isEqualTo(messageId);
            assertThat(metadata.lastMessageRunningHash()).isEqualTo(runningHash);
        }

        static Stream<Arguments> messagesTheSearchFinds() {
            return Stream.of(
                    argumentSet(
                            "the first unacknowledged message",
                            NEXT_MESSAGE_ID,
                            ACKED_MESSAGE_ID,
                            ACKED_MESSAGE_ID + 1),
                    argumentSet("a message in the middle of the queue", NEXT_MESSAGE_ID, ACKED_MESSAGE_ID, 20L),
                    argumentSet("the last queued message", NEXT_MESSAGE_ID, ACKED_MESSAGE_ID, NEXT_MESSAGE_ID - 1),
                    argumentSet(
                            "the last message of the probe window",
                            LONG_QUEUE_NEXT_MESSAGE_ID,
                            ACKED_MESSAGE_ID,
                            LAST_PROBED_MESSAGE_ID),
                    argumentSet(
                            "the last queued message, beyond the probe window",
                            LONG_QUEUE_NEXT_MESSAGE_ID,
                            ACKED_MESSAGE_ID,
                            LONG_QUEUE_NEXT_MESSAGE_ID - 1),
                    argumentSet(
                            "the last queued message, already acknowledged",
                            NEXT_MESSAGE_ID,
                            NEXT_MESSAGE_ID - 1,
                            NEXT_MESSAGE_ID - 1));
        }

        @Test
        @DisplayName(
                "given the emptied slot of an acknowledged last message, then decodeQueueMetadata returns a zero hash")
        void givenEmptiedSlotOfAcknowledgedLastMessage_thenReturnsItWithZeroRunningHash() {
            // The sender deletes acknowledged messages, so the slot of message 41 is proven empty once 41 is acked.
            final ClprContractStorage storage = queueStorage(NEXT_MESSAGE_ID, NEXT_MESSAGE_ID - 1);
            storage.addProvenSlot(MESSAGE_41_RUNNING_HASH_SLOT, new byte[32]);

            final ProvenQueueMetadata metadata = storage.decodeQueueMetadata(CHANNEL_ID);

            assertThat(metadata.lastBundleMessageId()).isEqualTo(NEXT_MESSAGE_ID - 1);
            assertThat(metadata.lastMessageRunningHash()).isEqualTo(new byte[32]);
        }

        @ParameterizedTest
        @MethodSource("slotsOfNoMessageTheSearchTries")
        @DisplayName("given a slot that is no running-hash slot the search tries, then decodeQueueMetadata rejects it")
        void givenSlotOfNoMessageTheSearchTries_thenThrowsProofException(
                final long nextMessageId, final byte[] slotKey) {
            final ClprContractStorage storage = queueStorage(nextMessageId, ACKED_MESSAGE_ID);
            storage.addProvenSlot(slotKey, bytes(32, 0x60));

            assertThatThrownBy(() -> storage.decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessage("ClprContractStorage: no message running hash matches the proven last-message"
                            + " running-hash slot: tried last queued message " + (nextMessageId - 1) + " and up to "
                            + ClprContractStorage.MAX_LAST_MESSAGE_PROBES + " messages after acked message "
                            + ACKED_MESSAGE_ID + " (nextMessageId " + nextMessageId + ")");
        }

        static Stream<Arguments> slotsOfNoMessageTheSearchTries() {
            final byte[] otherChannelId = CHANNEL_ID.clone();
            otherChannelId[0] ^= 1;
            // The slot after runningHashAfterProcessing is connectorIdForReply, the next field of the same
            // MessageValue.
            final byte[] otherFieldOfLastQueuedMessage = word(
                    new BigInteger(1, messageRunningHashSlot(CHANNEL_ID, NEXT_MESSAGE_ID - 1)).add(BigInteger.ONE));
            return Stream.of(
                    argumentSet(
                            "an acknowledged message",
                            NEXT_MESSAGE_ID,
                            messageRunningHashSlot(CHANNEL_ID, ACKED_MESSAGE_ID)),
                    argumentSet(
                            "a message not queued yet",
                            NEXT_MESSAGE_ID,
                            messageRunningHashSlot(CHANNEL_ID, NEXT_MESSAGE_ID)),
                    argumentSet(
                            "a message past the probe window",
                            LONG_QUEUE_NEXT_MESSAGE_ID,
                            messageRunningHashSlot(CHANNEL_ID, LAST_PROBED_MESSAGE_ID + 1)),
                    argumentSet(
                            "another channel's last queued message",
                            NEXT_MESSAGE_ID,
                            messageRunningHashSlot(otherChannelId, NEXT_MESSAGE_ID - 1)),
                    argumentSet(
                            "another field of the last queued message", NEXT_MESSAGE_ID, otherFieldOfLastQueuedMessage),
                    argumentSet("a slot outside every message queue", NEXT_MESSAGE_ID, MESSAGE_SLOT));
        }

        @ParameterizedTest(name = "nextMessageId {0}")
        @ValueSource(longs = {0L, 1L})
        @DisplayName("given no message queued yet, then decodeQueueMetadata rejects the running-hash slot of message 0")
        void givenNoMessageQueuedYet_thenThrowsProofException(final long nextMessageId) {
            // Message ids start at 1, so no message is queued and the slot of message 0 is never written.
            final ClprContractStorage storage = queueStorage(nextMessageId, 0L);
            storage.addProvenSlot(messageRunningHashSlot(CHANNEL_ID, 0L), bytes(32, 0x60));

            assertThatThrownBy(() -> storage.decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("no message running hash matches the proven last-message running-hash slot:"
                            + " tried last queued message " + (nextMessageId - 1));
        }

        @Test
        @DisplayName(
                "given two running-hash slots in place of a Channel slot, then decodeQueueMetadata rejects the storage")
        void givenTwoRunningHashSlotsInPlaceOfAChannelSlot_thenThrowsProofException() {
            final ClprContractStorage storage = storageWithoutManifestVersionSlot();
            storage.addProvenSlot(messageRunningHashSlot(CHANNEL_ID, 20L), bytes(32, 0x60));
            storage.addProvenSlot(messageRunningHashSlot(CHANNEL_ID, 21L), bytes(32, 0x61));

            assertThatThrownBy(() -> storage.decodeQueueMetadata(CHANNEL_ID))
                    .isInstanceOf(ProofException.class)
                    .hasMessageContaining("proven storage is missing the channel's ENDPOINT_MANIFEST_VERSION slot");
        }
    }

    // ── helpers ──

    private static ClprContractStorage defaultStorage() {
        return storage(channelSlot0(1L, 3), channelSlot1(0L), bytes(32, 1), bytes(32, 2), manifestSlot(1L));
    }

    /**
     * A storage holding the CHANNEL_ID's Channel slots for a queue with {@link #NEXT_MESSAGE_ID} and
     * {@link #ACKED_MESSAGE_ID}.
     */
    private static ClprContractStorage queueStorage() {
        return queueStorage(NEXT_MESSAGE_ID, ACKED_MESSAGE_ID);
    }

    /** A storage holding the CHANNEL_ID's Channel slots for a queue with the given message ids. */
    private static ClprContractStorage queueStorage(final long nextMessageId, final long ackedMessageId) {
        final byte[] ackedAndReceivedMessageId = channelSlot1(0L);
        putUint64(ackedAndReceivedMessageId, 24, ackedMessageId);
        return storage(
                channelSlot0(nextMessageId, 3),
                ackedAndReceivedMessageId,
                bytes(32, 1),
                bytes(32, 2),
                manifestSlot(1L));
    }

    /** A storage holding the CHANNEL_ID's Channel slots, under their derived slot keys. */
    private static ClprContractStorage storage(
            final byte[] statusAndNextMessageId,
            final byte[] receivedMessageId,
            final byte[] sentRunningHash,
            final byte[] receivedRunningHash,
            final byte[] endpointManifestVersion) {
        final ClprContractStorage storage = new ClprContractStorage();
        storage.addProvenSlot(STATUS_AND_NEXT_MESSAGE_ID_SLOT, statusAndNextMessageId);
        storage.addProvenSlot(RECEIVED_MESSAGE_ID_SLOT, receivedMessageId);
        storage.addProvenSlot(SENT_RUNNING_HASH_SLOT, sentRunningHash);
        storage.addProvenSlot(RECEIVED_RUNNING_HASH_SLOT, receivedRunningHash);
        storage.addProvenSlot(ENDPOINT_MANIFEST_VERSION_SLOT, endpointManifestVersion);
        return storage;
    }

    /** A storage holding the CHANNEL_ID's Channel slots except the endpoint-manifest version slot. */
    private static ClprContractStorage storageWithoutManifestVersionSlot() {
        final ClprContractStorage storage = new ClprContractStorage();
        storage.addProvenSlot(STATUS_AND_NEXT_MESSAGE_ID_SLOT, channelSlot0(1L, 3));
        storage.addProvenSlot(RECEIVED_MESSAGE_ID_SLOT, channelSlot1(0L));
        storage.addProvenSlot(SENT_RUNNING_HASH_SLOT, bytes(32, 1));
        storage.addProvenSlot(RECEIVED_RUNNING_HASH_SLOT, bytes(32, 2));
        return storage;
    }

    /**
     * A storage holding {@code slotCount} slots: the CHANNEL_ID's Channel slots in declaration order, then slots
     * outside the Channel struct.
     */
    private static ClprContractStorage storageWithSlotCount(final int slotCount) {
        final byte[][] channelSlotKeys = {
            STATUS_AND_NEXT_MESSAGE_ID_SLOT,
            RECEIVED_MESSAGE_ID_SLOT,
            SENT_RUNNING_HASH_SLOT,
            RECEIVED_RUNNING_HASH_SLOT,
            ENDPOINT_MANIFEST_VERSION_SLOT
        };
        final ClprContractStorage storage = new ClprContractStorage();
        for (int i = 0; i < slotCount; i++) {
            final byte[] slotKey = i < channelSlotKeys.length ? channelSlotKeys[i] : new byte[] {(byte) (0x42 + i)};
            storage.addProvenSlot(slotKey, bytes(32, i + 1));
        }
        return storage;
    }

    /** Slot +1 layout (MSB→LSB): 3B padding | 8B nextMessageId | 1B status | 20B verifier. */
    private static byte[] channelSlot0(final long nextMessageId, final int status) {
        final byte[] slot = new byte[32];
        putUint64(slot, 3, nextMessageId);
        slot[11] = (byte) status;
        return slot;
    }

    /** Slot +2 layout (MSB→LSB): 8B padding | 8B nextExpectedReplyId | 8B receivedMessageId | 8B ackedMessageId. */
    private static byte[] channelSlot1(final long receivedMessageId) {
        final byte[] slot = new byte[32];
        putUint64(slot, 16, receivedMessageId);
        return slot;
    }

    /** Slot +15 layout: a lone uint64 at the LSB (last 8 bytes). */
    private static byte[] manifestSlot(final long version) {
        final byte[] slot = new byte[32];
        putUint64(slot, 24, version);
        return slot;
    }

    /**
     * The slot of {@code _messageQueues[channelId][messageId].runningHashAfterProcessing}, computed here rather than by
     * the class under test: {@code keccak256(channelId ‖ uint256(1))} is the slot of the queue
     * {@code _messageQueues[channelId]}, {@code keccak256(uint256(messageId) ‖ queue)} the slot of its
     * {@code MessageValue} for the message, which starts with {@code payload}, and the running hash is the next field.
     */
    private static byte[] messageRunningHashSlot(final byte[] channelId, final long messageId) {
        final byte[] queueKey = new byte[64];
        System.arraycopy(channelId, 0, queueKey, 0, 32);
        queueKey[63] = 1;
        final byte[] entryKey = new byte[64];
        putUint64(entryKey, 24, messageId);
        System.arraycopy(MiscCryptoUtils.keccak256DigestOf(queueKey), 0, entryKey, 32, 32);
        return word(new BigInteger(1, MiscCryptoUtils.keccak256DigestOf(entryKey)).add(BigInteger.ONE));
    }

    /** {@code value} modulo 2^256 as a 32-byte big-endian word. */
    private static byte[] word(final BigInteger value) {
        final byte[] raw = value.toByteArray();
        final byte[] word = new byte[32];
        final int length = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - length, word, 32 - length, length);
        return word;
    }

    private static void putUint64(final byte[] slot, final int offset, final long value) {
        ByteBuffer.wrap(slot, offset, 8).putLong(value);
    }

    private static byte[] bytes(final int length, final int seed) {
        final byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) (seed + i * 31);
        }
        return out;
    }
}
