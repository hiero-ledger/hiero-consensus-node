// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.embedded.fakes;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.platform.event.EventCore;
import com.hedera.hapi.util.HapiUtils;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.support.translators.inputs.TransactionParts;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.List;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;
import org.hiero.consensus.main.model.ConsensusTransaction;
import org.hiero.consensus.main.model.Event;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.transaction.TransactionWrapper;

public class FakeEvent implements Event {

    /**
     * The default event birth round used for fake events, it is greater than zero to ensure that
     * it's greater than the default latest freeze round in state at genesis.
     */
    public static final long FAKE_EVENT_BIRTH_ROUND = 1L;

    private static final Bytes FAKE_SHA_384_SIGNATURE = Bytes.wrap(new byte[] {
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
        (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04, (byte) 0x05, (byte) 0x06, (byte) 0x07, (byte) 0x08,
    });

    private final NodeId creatorId;
    private final Instant timeCreated;
    private final EventCore eventCore;
    public final TransactionWrapper transaction;

    public FakeEvent(
            @NonNull final NodeId creatorId,
            @NonNull final Instant timeCreated,
            @NonNull final TransactionWrapper transaction) {
        this.creatorId = requireNonNull(creatorId);
        this.timeCreated = requireNonNull(timeCreated);
        this.transaction = requireNonNull(transaction);
        this.eventCore = EventCore.newBuilder()
                .creatorNodeId(creatorId.id())
                .timeCreated(HapiUtils.asTimestamp(timeCreated))
                .birthRound(FAKE_EVENT_BIRTH_ROUND)
                .build();
    }

    public FakeEvent(
            @NonNull final NodeId creatorId,
            @NonNull final Instant timeCreated,
            @NonNull final TransactionWrapper transaction,
            final long eventBirthRound) {
        this.creatorId = requireNonNull(creatorId);
        this.timeCreated = requireNonNull(timeCreated);
        this.transaction = requireNonNull(transaction);
        this.eventCore = EventCore.newBuilder()
                .creatorNodeId(creatorId.id())
                .timeCreated(HapiUtils.asTimestamp(timeCreated))
                .birthRound(eventBirthRound)
                .build();
    }

    @NonNull
    @Override
    public List<? extends ConsensusTransaction> getTransactions() {
        return List.of(transaction);
    }

    @NonNull
    @Override
    public Instant getTimeCreated() {
        return timeCreated;
    }

    @NonNull
    @Override
    public NodeId getCreatorId() {
        return creatorId;
    }

    @Override
    public long getBirthRound() {
        return eventCore.birthRound();
    }

    @NonNull
    @Override
    public List<EventDescriptorWrapper> getAllParents() {
        return List.of();
    }

    @NonNull
    @Override
    public EventCore getEventCore() {
        return eventCore;
    }

    @NonNull
    @Override
    public Bytes getSignature() {
        return FAKE_SHA_384_SIGNATURE;
    }

    @Override
    public boolean isPcesEvent() {
        return false;
    }

    @Override
    public void awaitPrehandleCompletion() {}

    @Override
    public void signalPrehandleCompletion() {}

    @NonNull
    public HederaFunctionality function() {
        return TransactionParts.from(transaction.getApplicationTransaction()).function();
    }

    @NonNull
    public Hash getHash() {
        return new Hash(Cryptography.DEFAULT_DIGEST_TYPE);
    }
}
