// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr.ethereum;

import static com.hedera.services.bdd.suites.clpr.ethereum.SyncCommitteeProofs.serializePayload;
import static com.hedera.services.bdd.suites.clpr.ethereum.SyncCommitteeProofs.sha256;

import com.google.protobuf.ByteString;
import com.hederahashgraph.api.proto.java.ClprBundleContent;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import com.hederahashgraph.api.proto.java.ClprQueueMetadata;
import java.util.List;

/**
 * The peer's outbound queue on one channel, as a relay sees it: the messages the peer has queued for us, with ids
 * from 1. It builds the bundles the relay sends to drain the queue, which {@link SyncCommitteeProofs} proves, and the
 * running hash the receiving channel records after each message.
 */
public final class PeerMessageQueue {

    /** The running hash before the first message. */
    private static final byte[] EMPTY_RUNNING_HASH = new byte[32];

    private final byte[] channelId;
    private final List<ClprMessagePayload> messages;

    /**
     * A queue on channel {@code channelId} holding {@code messages}.
     *
     * @param channelId the 32-byte channel ID
     * @param messages the queued messages, message 1 first
     */
    public PeerMessageQueue(final byte[] channelId, final List<ClprMessagePayload> messages) {
        this.channelId = channelId.clone();
        this.messages = List.copyOf(messages);
    }

    /**
     * A valid bundle carrying the messages from {@code firstMessageId} to the end of the queue.
     *
     * @see #bundleForMessageRange(long, long)
     */
    public byte[] bundleForMessageRange(final long firstMessageId) {
        return bundleForMessageRange(firstMessageId, messages.size());
    }

    /**
     * A valid bundle carrying messages {@code firstMessageId} to {@code lastMessageId}, inclusive, from a peer that has
     * not seen any of its messages acknowledged.
     *
     * @see #bundleForMessageRange(long, long, long)
     */
    public byte[] bundleForMessageRange(final long firstMessageId, final long lastMessageId) {
        return bundleForMessageRange(firstMessageId, lastMessageId, 0L);
    }

    /**
     * A bundle carrying messages {@code firstMessageId} to {@code lastMessageId}, inclusive, from a peer that has seen
     * its messages up to {@code ackedMessageId} acknowledged. The proof is valid; the verify-bundle call rejects the
     * bundle when {@code firstMessageId <= ackedMessageId}.
     *
     * <p>Its metadata describes the whole queue, as the relay reports it: {@code nextMessageId} is the id after the
     * last queued message and {@code sentRunningHash} the running hash after it, with nothing received from us. Its
     * proof carries the running-hash slot of {@code lastMessageId}, so when the bundle stops before the end of the
     * queue, as one capped by {@code max_messages_per_bundle} does, the verifier scopes the metadata to that message.
     *
     * @throws IllegalArgumentException unless {@code 1 <= firstMessageId <= lastMessageId <= } the number of queued
     *     messages
     */
    public byte[] bundleForMessageRange(
            final long firstMessageId, final long lastMessageId, final long ackedMessageId) {
        if (firstMessageId < 1 || firstMessageId > lastMessageId || lastMessageId > messages.size()) {
            throw new IllegalArgumentException("message range [" + firstMessageId + ", " + lastMessageId
                    + "] is not within the queued messages [1, " + messages.size() + "]");
        }
        final var metadata = ClprQueueMetadata.newBuilder()
                .setNextMessageId(messages.size() + 1L)
                .setReceivedMessageId(0L)
                .setStatus(ClprChannelStatus.ACTIVE)
                .setSentRunningHash(ByteString.copyFrom(runningHashAfter(messages.size())))
                .setReceivedRunningHash(ByteString.copyFrom(EMPTY_RUNNING_HASH))
                .build();
        final var content = ClprBundleContent.newBuilder()
                .setMetadata(metadata)
                // The range check above keeps both ids within the queue's int-sized list.
                .addAllMessages(messages.subList((int) firstMessageId - 1, (int) lastMessageId))
                .build();
        return SyncCommitteeProofs.bundlePayloadEndingAt(
                channelId, content, ackedMessageId, lastMessageId, runningHashAfter(lastMessageId));
    }

    /**
     * The running hash after message {@code messageId}, as the receiving channel records it: the messages up to it
     * folded from 32 zero bytes, each as {@code runningHash = sha256(runningHash ‖ sha256(payload))}.
     */
    public byte[] runningHashAfter(final long messageId) {
        byte[] runningHash = EMPTY_RUNNING_HASH;
        for (final ClprMessagePayload message : messages.subList(0, Math.toIntExact(messageId))) {
            runningHash = sha256(runningHash, sha256(serializePayload(message)));
        }
        return runningHash;
    }
}
