// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.evm;

import static com.hedera.node.app.service.clpr.impl.verifier.evm.ProofBytes.checkedCopy;
import static com.hedera.node.app.service.clpr.impl.verifier.evm.ProofBytes.leftPad32;

import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.apache.tuweni.bytes.MutableBytes32;

/**
 * The proven storage of a peer's ClprService contract, and the CLPR data decoded from it.
 *
 * <p>A verifier proves each storage slot against the contract account's storage root, adds it with
 * {@link #addProvenSlot}, then decodes the data it needs. This class checks no proof: it trusts every slot it is given,
 * so only slots the caller has verified may be added.
 *
 * <p>The contract lays the {@code Channel} struct out the same way on every EVM chain (clpr-smart-contracts
 * {@code storage-layout.json}), so this decoding is shared by the EVM verifiers; only proving the storage is
 * chain-specific.
 *
 * <p>Not thread-safe: fill and decode it within a single verification.
 */
public final class ClprContractStorage {

    /**
     * Number of proven slots for an ACK-only bundle: the Channel slots, no message running hash.
     */
    public static final int CHANNEL_SLOTS = ChannelSlot.values().length;

    /**
     * Number of proven slots for a message-bearing bundle: the Channel slots plus the last message's running hash.
     */
    public static final int EXPECTED_SLOTS_WITH_MESSAGE = CHANNEL_SLOTS + 1;

    private static final String SOURCE = "ClprContractStorage";

    private static final int SLOT_VALUE_LENGTH = 32;

    /**
     * Method {@link #decodeQueueMetadata} tries message ids sequentially after the acknowledged one to find the
     * bundle's last message. Each costs one keccak256 hash, which the verify-bundle system contracts do not charge gas
     * for: the search is an interim solution until a bundle names its last message. The sender's ClprService queues a
     * new message only while {@code nextMessageId - ackedMessageId - 1} is below its {@code max_queue_depth}, but
     * queues replies without that check, so up to about twice {@code max_queue_depth} messages can be unacknowledged.
     * This covers every bundle of a sender whose {@code max_queue_depth} is at most half this value.
     */
    static final int MAX_LAST_MESSAGE_PROBES = 10_000;

    /**
     * Storage slot of the ClprService {@code _messageQueues} mapping, which holds each channel's message queue:
     * {@code mapping(bytes32 channelId => mapping(uint64 messageId => ClprTypes.MessageValue))}.
     */
    private static final byte MESSAGE_QUEUES_MAPPING_SLOT = 1;

    private static final int SLOT_KEY_LENGTH = 32;

    /**
     * Storage slots wrap modulo 2^256, as in the EVM.
     */
    private static final BigInteger SLOT_SPACE = BigInteger.ONE.shiftLeft(256);

    /**
     * Proven slot key (32 bytes) → value; insertion-ordered, so decoding never depends on hash order.
     */
    private final Map<Bytes, byte[]> provenSlots = new LinkedHashMap<>();

    /**
     * Adds a slot whose value the caller has proven against the contract account's storage root.
     *
     * @param slotKey the slot key, left-padded to 32 bytes if shorter
     * @param value32 the proven 32-byte value; 32 zero bytes for a slot proven absent
     * @throws ProofException if the key is longer than 32 bytes or the slot was already added
     */
    public void addProvenSlot(@NonNull final byte[] slotKey, @NonNull final byte[] value32) {
        Objects.requireNonNull(value32, "value32");
        final Bytes slotKey32 = Bytes.wrap(leftPad32(slotKey, "slotKey"));
        if (provenSlots.containsKey(slotKey32)) {
            throw new ProofException(
                    SOURCE, "duplicate proven slot 0x" + HexFormat.of().formatHex(slotKey32.toByteArray()));
        }
        provenSlots.put(slotKey32, value32.clone());
    }

    /**
     * Picks the Channel slots of {@code channelId32} out of the proven slots, decodes the channel's queue metadata from
     * them, and finds the bundle's last message. The slot keys are derived from the channel id, never taken from the
     * proof, so the decoded values are bound to that channel.
     *
     * <p>The proven slots must be the Channel slots, plus, for a bundle that carries messages, the running-hash slot of
     * its last message {@code L}: {@code _messageQueues[channelId][L].runningHashAfterProcessing}, at
     * {@code keccak256(uint256(L) ‖ keccak256(channelId ‖ uint256(1))) + 1}. The inner hash is the slot of the
     * channel's queue {@code _messageQueues[channelId]}, the outer one the slot of its {@code MessageValue} for message
     * {@code L}, whose first field is {@code payload}, and the running hash is the next field. A hash cannot be
     * inverted, so the slot of each message id tried is computed and looked up among the proven slots. The sender's
     * last queued message, {@code nextMessageId - 1}, is tried first, so a bundle that runs to the end of the queue is
     * found however far its start is from {@code ackedMessageId}. Then the ids from {@code ackedMessageId + 1} up are
     * tried, at most {@link #MAX_LAST_MESSAGE_PROBES} of them: a bundle carries only messages the sender has not seen
     * acknowledged. Both counters are read from the proven Channel slots.
     *
     * <p>The running hash of {@code L} is returned as proven: 32 zero bytes for a slot proven empty. The sender deletes
     * acknowledged messages, so on a conforming sender a slot is empty only when {@code L <= ackedMessageId}. A bundle
     * without messages that proves such a slot is still accepted; its running hash is never used. A bundle with
     * messages that proves one starts at or before {@code ackedMessageId}, so the verify-bundle calls reject it.
     *
     * <p>Solidity packs primitive fields starting at the LSB of a slot, so on a 32-byte big-endian storage word the
     * first-declared field sits at the right (high index of the byte array).
     *
     * @param channelId32 the 32-byte channel id
     * @return the queue metadata and the bundle's last message, whose id is 0 when every proven slot is a Channel slot
     * @throws ProofException           if the storage does not hold {@link #CHANNEL_SLOTS} or
     *                                  {@link #EXPECTED_SLOTS_WITH_MESSAGE} slots, none of them is a Channel slot of
     *                                  the channel, a Channel slot is missing, {@code ackedMessageId} is 2^63 or more,
     *                                  or the other slot is the running-hash slot of no message tried
     * @throws IllegalArgumentException if {@code channelId32} is not 32 bytes
     */
    @NonNull
    public ProvenQueueMetadata decodeQueueMetadata(@NonNull final byte[] channelId32) {
        final Map<ChannelSlot, Bytes> channelSlotKeys = ChannelSlot.keysOf(channelId32);
        requireChannelSlots(channelId32, channelSlotKeys);
        final Map<ChannelSlot, byte[]> channelSlotValues = new EnumMap<>(ChannelSlot.class);
        for (final Map.Entry<ChannelSlot, Bytes> slot : channelSlotKeys.entrySet()) {
            channelSlotValues.put(slot.getKey(), provenSlots.get(slot.getValue()));
        }
        // Slot +1: verifier(20) | status(1) | nextMessageId(8) — first declared field at LSB.
        // Byte layout (MSB→LSB): 3B padding | 8B nextMessageId | 1B status | 20B verifier.
        final byte[] statusSlot = checkedCopy(
                channelSlotValues.get(ChannelSlot.STATUS_AND_NEXT_MESSAGE_ID),
                SLOT_VALUE_LENGTH,
                "connStatusNextMsgIdSlot");
        final long nextMessageId = readUint64BigEndian(statusSlot, 3);
        final int status = statusSlot[11] & 0xFF;

        // Slot +2: ackedMessageId(8) | receivedMessageId(8) | nextExpectedReplyId(8) — first at LSB.
        // Byte layout (MSB→LSB): 8B padding | 8B nextExpectedReplyId | 8B receivedMessageId | 8B ackedMessageId.
        final byte[] receivedIdSlot = checkedCopy(
                channelSlotValues.get(ChannelSlot.RECEIVED_MESSAGE_ID), SLOT_VALUE_LENGTH, "connReceivedMsgIdSlot");
        final long receivedMessageId = readUint64BigEndian(receivedIdSlot, 16);
        final long ackedMessageId = readUint64BigEndian(receivedIdSlot, 24);
        // A conforming contract never acknowledges 2^63 messages; a larger uint64 would read as negative and pass the
        // verify-bundle calls' check that a bundle starts after it.
        if (ackedMessageId < 0) {
            throw new ProofException(
                    SOURCE, "ackedMessageId " + Long.toUnsignedString(ackedMessageId) + " exceeds 2^63 - 1");
        }

        // Slot +15: endpointManifestVersion (uint64) — a lone field in its own slot, LSB-packed (last 8 bytes).
        final byte[] manifestVersionSlot = checkedCopy(
                channelSlotValues.get(ChannelSlot.ENDPOINT_MANIFEST_VERSION),
                SLOT_VALUE_LENGTH,
                "endpointManifestVersionSlot");
        final long endpointManifestVersion = readUint64BigEndian(manifestVersionSlot, 24);

        final LastMessage lastMessage = hasLastMessageSlot()
                ? findLastMessage(channelId32, ackedMessageId, nextMessageId)
                : new LastMessage(0L, new byte[SLOT_VALUE_LENGTH]);
        return new ProvenQueueMetadata(
                nextMessageId,
                channelSlotValues.get(ChannelSlot.SENT_RUNNING_HASH),
                receivedMessageId,
                channelSlotValues.get(ChannelSlot.RECEIVED_RUNNING_HASH),
                status,
                ackedMessageId,
                lastMessage.id(),
                lastMessage.runningHash(),
                endpointManifestVersion);
    }

    /**
     * Checks that the proven slots are the Channel slots of {@code channelId32}, plus at most one other slot.
     *
     * @param channelId32     the 32-byte channel id
     * @param channelSlotKeys the Channel slot keys of {@code channelId32}
     * @throws ProofException if the storage does not hold {@link #CHANNEL_SLOTS} or
     *                        {@link #EXPECTED_SLOTS_WITH_MESSAGE} slots, none of them is a Channel slot of the channel,
     *                        or a Channel slot is missing
     */
    private void requireChannelSlots(
            @NonNull final byte[] channelId32, @NonNull final Map<ChannelSlot, Bytes> channelSlotKeys) {
        if (provenSlots.size() != CHANNEL_SLOTS && provenSlots.size() != EXPECTED_SLOTS_WITH_MESSAGE) {
            throw new ProofException(
                    SOURCE,
                    "invalid contract storage: expected " + CHANNEL_SLOTS + " or " + EXPECTED_SLOTS_WITH_MESSAGE
                            + " slots, but found " + provenSlots.size());
        }
        // The slot keys are derived from the channel id, so a proof of another channel's storage has none of them.
        if (channelSlotKeys.values().stream().noneMatch(provenSlots::containsKey)) {
            throw new ProofException(
                    SOURCE,
                    "incoming bundle does not belong to channel 0x"
                            + HexFormat.of().formatHex(channelId32)
                            + ": none of the proven storage slots is a slot of that channel");
        }
        for (final Map.Entry<ChannelSlot, Bytes> slot : channelSlotKeys.entrySet()) {
            if (!provenSlots.containsKey(slot.getValue())) {
                throw new ProofException(SOURCE, "proven storage is missing the channel's " + slot.getKey() + " slot");
            }
        }
    }

    /**
     * Returns whether the storage holds a slot besides the Channel slots: the running-hash slot of the bundle's last
     * message. {@link #requireChannelSlots} has checked that there is at most one.
     */
    private boolean hasLastMessageSlot() {
        return provenSlots.size() > CHANNEL_SLOTS;
    }

    /**
     * Returns the message of {@code channelId32} whose running-hash slot is proven, trying {@code nextMessageId - 1}
     * first, then at most {@link #MAX_LAST_MESSAGE_PROBES} ids from {@code ackedMessageId + 1}.
     *
     * @throws ProofException if none of the ids tried has a proven running-hash slot
     */
    @NonNull
    private LastMessage findLastMessage(
            @NonNull final byte[] channelId32, final long ackedMessageId, final long nextMessageId) {
        final byte[] queueBase = messageQueueBase(channelId32);
        final long lastQueuedMessageId = nextMessageId - 1;
        if (lastQueuedMessageId > 0) {
            final byte[] runningHash = provenRunningHash(queueBase, lastQueuedMessageId);
            if (runningHash != null) {
                return new LastMessage(lastQueuedMessageId, runningHash);
            }
        }
        final long firstUnackedMessageId = ackedMessageId + 1;
        final long end = Math.min(nextMessageId, firstUnackedMessageId + MAX_LAST_MESSAGE_PROBES);
        for (long messageId = Math.max(firstUnackedMessageId, 1); messageId < end; messageId++) {
            final byte[] runningHash = provenRunningHash(queueBase, messageId);
            if (runningHash != null) {
                return new LastMessage(messageId, runningHash);
            }
        }
        throw new ProofException(
                SOURCE,
                "no message running hash matches the proven last-message running-hash slot: tried last queued message "
                        + lastQueuedMessageId + " and up to " + MAX_LAST_MESSAGE_PROBES
                        + " messages after acked message "
                        + ackedMessageId + " (nextMessageId " + nextMessageId + ")");
    }

    /**
     * Returns the slot of the message queue of {@code channelId32}, {@code _messageQueues[channelId]}:
     * {@code keccak256(channelId ‖ uint256(1))}, where 1 is the slot of the {@code _messageQueues} mapping.
     */
    @NonNull
    private static byte[] messageQueueBase(@NonNull final byte[] channelId32) {
        final byte[] mappingKey = new byte[2 * SLOT_KEY_LENGTH];
        System.arraycopy(channelId32, 0, mappingKey, 0, SLOT_KEY_LENGTH);
        mappingKey[mappingKey.length - 1] = MESSAGE_QUEUES_MAPPING_SLOT;
        return MiscCryptoUtils.keccak256DigestOf(mappingKey);
    }

    /**
     * Returns the proven running hash of message {@code messageId}, where {@code queueBase} is the slot of the
     * channel's queue, or {@code null} when its running-hash slot was not proven.
     */
    @Nullable
    private byte[] provenRunningHash(@NonNull final byte[] queueBase, final long messageId) {
        return provenSlots.get(messageRunningHashSlot(queueBase, messageId));
    }

    /**
     * Returns the slot of {@code _messageQueues[channelId][messageId].runningHashAfterProcessing}, where
     * {@code queueBase} is the slot of the channel's queue {@code _messageQueues[channelId]}:
     * {@code keccak256(uint256(messageId) ‖ queueBase)} is the slot of the queue's {@code MessageValue} for that
     * message, which starts with its first field, {@code payload}, and the running hash is the next field, in the next
     * slot.
     */
    @NonNull
    private static Bytes messageRunningHashSlot(@NonNull final byte[] queueBase, final long messageId) {
        final byte[] entryKey = new byte[2 * SLOT_KEY_LENGTH];
        ByteBuffer.wrap(entryKey, SLOT_KEY_LENGTH - Long.BYTES, Long.BYTES).putLong(messageId);
        System.arraycopy(queueBase, 0, entryKey, SLOT_KEY_LENGTH, SLOT_KEY_LENGTH);
        final byte[] slot = MiscCryptoUtils.keccak256DigestOf(entryKey);
        // findLastMessage calls this for every id it tries, so the next slot is computed in place rather than with
        // BigInteger. increment() wraps at 2^256, as EVM slots do.
        MutableBytes32.wrap(slot).increment();
        return Bytes.wrap(slot);
    }

    /**
     * Reads 8 bytes from {@code buf} starting at {@code offset} as a big-endian unsigned long.
     */
    private static long readUint64BigEndian(final byte[] buf, final int offset) {
        return ByteBuffer.wrap(buf, offset, 8).getLong();
    }

    /**
     * The bundle's last message: its id and its proven running hash.
     */
    private record LastMessage(long id, @NonNull byte[] runningHash) {}

    /**
     * The storage slots of a ClprService {@code Channel} struct that a bundle proves. Each constant is one 32-byte
     * slot, at its offset from the struct's base slot {@code keccak256(channelId ‖ uint256(11))}, where 11 is the slot
     * of the {@code _channels} mapping. Mirrors {@code ClprEvmBundleVerifier._channelMetadataSlots} in
     * clpr-smart-contracts.
     */
    private enum ChannelSlot {
        /**
         * {@code verifier | status | nextMessageId}, packed.
         */
        STATUS_AND_NEXT_MESSAGE_ID(1),
        /**
         * {@code ackedMessageId | receivedMessageId | nextExpectedReplyId}, packed.
         */
        RECEIVED_MESSAGE_ID(2),
        /**
         * {@code sentRunningHash}.
         */
        SENT_RUNNING_HASH(4),
        /**
         * {@code receivedRunningHash}.
         */
        RECEIVED_RUNNING_HASH(5),
        /**
         * {@code endpointManifestVersion}.
         */
        ENDPOINT_MANIFEST_VERSION(15);

        /**
         * Storage slot of the ClprService {@code _channels} mapping.
         */
        private static final byte CHANNELS_MAPPING_SLOT = 11;

        private static final int CHANNEL_ID_LENGTH = 32;

        private final int offset;

        ChannelSlot(final int offset) {
            this.offset = offset;
        }

        /**
         * Returns the 32-byte storage slot key of every Channel slot of {@code channelId32}, in declaration order.
         *
         * @throws IllegalArgumentException if {@code channelId32} is not 32 bytes
         */
        @NonNull
        static Map<ChannelSlot, Bytes> keysOf(@NonNull final byte[] channelId32) {
            final byte[] mappingKey = new byte[2 * CHANNEL_ID_LENGTH];
            System.arraycopy(
                    checkedCopy(channelId32, CHANNEL_ID_LENGTH, "channelId"), 0, mappingKey, 0, CHANNEL_ID_LENGTH);
            mappingKey[mappingKey.length - 1] = CHANNELS_MAPPING_SLOT;
            final BigInteger channelBase = new BigInteger(1, MiscCryptoUtils.keccak256DigestOf(mappingKey));
            final Map<ChannelSlot, Bytes> keys = new EnumMap<>(ChannelSlot.class);
            for (final ChannelSlot slot : values()) {
                keys.put(slot, Bytes.wrap(slot.keyFrom(channelBase)));
            }
            return keys;
        }

        /**
         * This slot's key: {@code channelBase + offset}, modulo 2^256, as 32 big-endian bytes.
         */
        @NonNull
        private byte[] keyFrom(@NonNull final BigInteger channelBase) {
            final byte[] key =
                    channelBase.add(BigInteger.valueOf(offset)).mod(SLOT_SPACE).toByteArray();
            // toByteArray() prepends a zero sign byte to values >= 2^255.
            return leftPad32(key.length > SLOT_KEY_LENGTH ? Arrays.copyOfRange(key, 1, key.length) : key, name());
        }
    }
}
