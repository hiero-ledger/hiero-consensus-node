// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl;

import static com.hedera.hapi.block.stream.output.StateChange.ChangeOperationOneOfType.MAP_DELETE;
import static com.hedera.hapi.block.stream.output.StateChange.ChangeOperationOneOfType.MAP_UPDATE;
import static com.hedera.hapi.block.stream.output.StateChange.ChangeOperationOneOfType.QUEUE_POP;
import static com.hedera.hapi.block.stream.output.StateChange.ChangeOperationOneOfType.QUEUE_PUSH;
import static com.hedera.hapi.block.stream.output.StateChange.ChangeOperationOneOfType.SINGLETON_UPDATE;
import static com.hedera.node.app.service.clpr.impl.schemas.V0800ClprSchema.CHANNEL_INDEX_NUMS_STATE_ID;
import static com.swirlds.state.StateChangeListener.StateType.MAP;
import static com.swirlds.state.StateChangeListener.StateType.QUEUE;
import static com.swirlds.state.StateChangeListener.StateType.SINGLETON;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.hapi.block.stream.output.MapChangeKey;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateIdentifier;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.HookId;
import com.hedera.hapi.node.base.NftID;
import com.hedera.hapi.node.base.PendingAirdropId;
import com.hedera.hapi.node.base.ScheduleID;
import com.hedera.hapi.node.base.TimestampSeconds;
import com.hedera.hapi.node.base.TokenID;
import com.hedera.hapi.node.base.TopicID;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifestConstruction;
import com.hedera.hapi.node.state.clpr.ClprMessageKey;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.common.EntityIDPair;
import com.hedera.hapi.node.state.common.EntityNumber;
import com.hedera.hapi.node.state.consensus.Topic;
import com.hedera.hapi.node.state.contract.Bytecode;
import com.hedera.hapi.node.state.contract.SlotKey;
import com.hedera.hapi.node.state.contract.SlotValue;
import com.hedera.hapi.node.state.file.File;
import com.hedera.hapi.node.state.hints.HintsKeySet;
import com.hedera.hapi.node.state.hints.HintsPartyId;
import com.hedera.hapi.node.state.hints.PreprocessingVote;
import com.hedera.hapi.node.state.hints.PreprocessingVoteId;
import com.hedera.hapi.node.state.history.ConstructionNodeId;
import com.hedera.hapi.node.state.history.HintsKeyProvenance;
import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.hapi.node.state.history.HintsKeyWitnessRecord;
import com.hedera.hapi.node.state.history.RecordedHistorySignature;
import com.hedera.hapi.node.state.hooks.EvmHookSlotKey;
import com.hedera.hapi.node.state.hooks.EvmHookState;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.primitives.ProtoLong;
import com.hedera.hapi.node.state.primitives.ProtoString;
import com.hedera.hapi.node.state.schedule.Schedule;
import com.hedera.hapi.node.state.schedule.ScheduleList;
import com.hedera.hapi.node.state.schedule.ScheduledCounts;
import com.hedera.hapi.node.state.schedule.ScheduledOrder;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.state.token.AccountPendingAirdrop;
import com.hedera.hapi.node.state.token.Nft;
import com.hedera.hapi.node.state.token.Token;
import com.hedera.hapi.node.state.token.TokenRelation;
import com.hedera.hapi.node.state.tss.TssMessageMapKey;
import com.hedera.hapi.node.state.tss.TssVoteMapKey;
import com.hedera.hapi.platform.state.NodeId;
import com.hedera.hapi.services.auxiliary.tss.TssMessageTransactionBody;
import com.hedera.hapi.services.auxiliary.tss.TssVoteTransactionBody;
import com.hedera.node.app.hapi.utils.blocks.BlockStreamUtils;
import com.hedera.node.app.history.schemas.V0790HistorySchema;
import com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ImmediateStateChangeListenerTest {

    private static final int STATE_ID = 1;
    private static final AccountID KEY = AccountID.newBuilder().accountNum(1234).build();
    private static final Account VALUE = Account.newBuilder().accountId(KEY).build();
    public static final ProtoBytes PROTO_BYTES = new ProtoBytes(Bytes.wrap(new byte[] {1, 2, 3}));
    private ImmediateStateChangeListener listener;

    @BeforeEach
    void setUp() {
        listener = new ImmediateStateChangeListener();
    }

    @Test
    void testGetStateChanges() {
        listener.mapUpdateChange(STATE_ID, KEY, VALUE);

        List<StateChange> stateChanges = listener.getStateChanges();
        assertEquals(1, stateChanges.size());
    }

    @Test
    void stateChangesRetainTypeGroupingAndOrderWithinEachType() {
        final int singletonId = V0780ClprSchema.ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID;
        listener.singletonUpdateChange(singletonId, ClprEndpointManifestConstruction.DEFAULT);
        listener.queuePushChange(STATE_ID, PROTO_BYTES);
        listener.mapUpdateChange(STATE_ID, KEY, VALUE);
        listener.singletonUpdateChange(
                singletonId,
                ClprEndpointManifestConstruction.newBuilder().constructionId(1).build());
        listener.mapDeleteChange(STATE_ID, KEY);
        listener.queuePopChange(STATE_ID);

        final var changes = listener.getStateChanges();
        assertEquals(
                List.of(MAP_UPDATE, MAP_DELETE, QUEUE_PUSH, QUEUE_POP, SINGLETON_UPDATE, SINGLETON_UPDATE),
                changes.stream().map(change -> change.changeOperation().kind()).toList());
        assertEquals(
                0L,
                changes.get(4)
                        .singletonUpdateOrThrow()
                        .clprEndpointManifestConstructionValueOrThrow()
                        .constructionId());
        assertEquals(
                1L,
                changes.get(5)
                        .singletonUpdateOrThrow()
                        .clprEndpointManifestConstructionValueOrThrow()
                        .constructionId());
    }

    @Test
    void testResetStateChanges() {
        listener.mapUpdateChange(STATE_ID, KEY, VALUE);
        listener.reset(null);

        List<StateChange> stateChanges = listener.getStateChanges();
        assertTrue(stateChanges.isEmpty());
    }

    @Test
    void testMapUpdateChange() {
        listener.mapUpdateChange(STATE_ID, KEY, VALUE);

        StateChange stateChange = listener.getStateChanges().getFirst();
        assertEquals(MAP_UPDATE, stateChange.changeOperation().kind());
        assertEquals(STATE_ID, stateChange.stateId());
        assertEquals(KEY, stateChange.mapUpdate().key().accountIdKey());
        assertEquals(VALUE, stateChange.mapUpdate().value().accountValue());
    }

    @Test
    void testMapDeleteChange() {
        listener.mapDeleteChange(STATE_ID, KEY);

        StateChange stateChange = listener.getStateChanges().getFirst();
        assertEquals(MAP_DELETE, stateChange.changeOperation().kind());
        assertEquals(STATE_ID, stateChange.stateId());
        assertEquals(KEY, stateChange.mapDelete().key().accountIdKey());
    }

    @ParameterizedTest
    @EnumSource(MapChangeKey.KeyChoiceOneOfType.class)
    void allMapChangeKeysAreValid(MapChangeKey.KeyChoiceOneOfType type) {
        final MapUpdateScenario<?, ?> scenario = switch (type) {
            case UNSET -> null;

            case ACCOUNT_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_ACCOUNTS.protoOrdinal(), AccountID.DEFAULT, Account.DEFAULT);

            case TOKEN_RELATIONSHIP_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_TOKEN_RELS.protoOrdinal(),
                        new EntityIDPair(AccountID.DEFAULT, TokenID.DEFAULT),
                        TokenRelation.DEFAULT);

            case ENTITY_NUMBER_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_BYTECODE.protoOrdinal(), new EntityNumber(1L), Bytecode.DEFAULT);

            case FILE_ID_KEY ->
                new MapUpdateScenario<>(StateIdentifier.STATE_ID_FILES.protoOrdinal(), FileID.DEFAULT, File.DEFAULT);

            case NFT_ID_KEY ->
                new MapUpdateScenario<>(StateIdentifier.STATE_ID_NFTS.protoOrdinal(), NftID.DEFAULT, Nft.DEFAULT);

            case PROTO_BYTES_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_ALIASES.protoOrdinal(),
                        new ProtoBytes(Bytes.wrap("alias")),
                        new ProtoString("value"));

            case PROTO_LONG_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_ENTITY_ID.protoOrdinal(),
                        new ProtoLong(123_456L),
                        new ProtoString("value"));

            case PROTO_STRING_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_LEDGER_ID.protoOrdinal(),
                        new ProtoString("key"),
                        new ProtoString("value"));

            case SCHEDULE_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_SCHEDULES_BY_ID.protoOrdinal(), ScheduleID.DEFAULT, Schedule.DEFAULT);

            case SCHEDULED_ORDER_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_SCHEDULED_ORDERS.protoOrdinal(),
                        ScheduledOrder.DEFAULT,
                        ScheduleList.DEFAULT);

            case TIMESTAMP_SECONDS_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_SCHEDULED_COUNTS.protoOrdinal(),
                        new TimestampSeconds(0L),
                        ScheduledCounts.DEFAULT);

            case SLOT_KEY_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_STORAGE.protoOrdinal(), SlotKey.DEFAULT, SlotValue.DEFAULT);

            case CONTRACT_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_BYTECODE.protoOrdinal(), ContractID.DEFAULT, Bytecode.DEFAULT);

            case TOKEN_ID_KEY ->
                new MapUpdateScenario<>(StateIdentifier.STATE_ID_TOKENS.protoOrdinal(), TokenID.DEFAULT, Token.DEFAULT);

            case TOPIC_ID_KEY ->
                new MapUpdateScenario<>(StateIdentifier.STATE_ID_TOPICS.protoOrdinal(), TopicID.DEFAULT, Topic.DEFAULT);

            case PENDING_AIRDROP_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_PENDING_AIRDROPS.protoOrdinal(),
                        PendingAirdropId.DEFAULT,
                        AccountPendingAirdrop.DEFAULT);

            case TSS_MESSAGE_MAP_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_TSS_MESSAGES.protoOrdinal(),
                        TssMessageMapKey.DEFAULT,
                        TssMessageTransactionBody.DEFAULT);

            case TSS_VOTE_MAP_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_TSS_VOTES.protoOrdinal(),
                        TssVoteMapKey.DEFAULT,
                        TssVoteTransactionBody.DEFAULT);

            case HINTS_PARTY_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_HINTS_KEY_SETS.protoOrdinal(),
                        HintsPartyId.DEFAULT,
                        HintsKeySet.DEFAULT);

            case PREPROCESSING_VOTE_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_PREPROCESSING_VOTES.protoOrdinal(),
                        PreprocessingVoteId.DEFAULT,
                        PreprocessingVote.DEFAULT);

            case NODE_ID_KEY ->
                new MapUpdateScenario<>(StateIdentifier.STATE_ID_NODES.protoOrdinal(), NodeId.DEFAULT, Node.DEFAULT);

            case CONSTRUCTION_NODE_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_HISTORY_SIGNATURES.protoOrdinal(),
                        ConstructionNodeId.DEFAULT,
                        RecordedHistorySignature.DEFAULT);

            case HOOK_ID_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_EVM_HOOK_STATES.protoOrdinal(), HookId.DEFAULT, EvmHookState.DEFAULT);

            case EVM_HOOK_SLOT_KEY ->
                new MapUpdateScenario<>(
                        StateIdentifier.STATE_ID_EVM_HOOK_STORAGE.protoOrdinal(),
                        EvmHookSlotKey.DEFAULT,
                        SlotValue.DEFAULT);

            case CLPR_MESSAGE_KEY ->
                new MapUpdateScenario<>(
                        V0780ClprSchema.MESSAGE_QUEUE_STATE_ID, ClprMessageKey.DEFAULT, ClprMessageValue.DEFAULT);

            case CLPR_CONNECTOR_KEY ->
                new MapUpdateScenario<>(
                        V0780ClprSchema.CONNECTORS_STATE_ID, ClprConnectorKey.DEFAULT, ClprConnector.DEFAULT);
        };
        if (scenario != null) {
            assertDoesNotThrow(() -> listener.mapUpdateChange(scenario.stateId, scenario.key, scenario.value));
        }
    }

    private record MapUpdateScenario<K, V>(int stateId, K key, V value) {}

    @Test
    void targetTypeIsMapAndQueue() {
        assertEquals(Set.of(MAP, QUEUE, SINGLETON), listener.stateTypes());
    }

    @Test
    void testQueuePushChange() {
        listener.queuePushChange(STATE_ID, PROTO_BYTES);

        StateChange stateChange = listener.getStateChanges().getFirst();
        assertEquals(QUEUE_PUSH, stateChange.changeOperation().kind());
        assertEquals(STATE_ID, stateChange.stateId());
        assertEquals(PROTO_BYTES.value(), stateChange.queuePush().protoBytesElement());
    }

    @Test
    void provenanceQueueChangesCanBeReplayedWithoutLosingFields() throws Exception {
        final var provenance = HintsKeyProvenance.newBuilder()
                .sourceHintsConstructionId(1L)
                .targetHintsConstructionId(2L)
                .historyConstructionId(3L)
                .sourceVerificationKey(com.hedera.pbj.runtime.io.buffer.Bytes.wrap("old"))
                .targetVerificationKey(com.hedera.pbj.runtime.io.buffer.Bytes.wrap("new"))
                .signature(com.hedera.pbj.runtime.io.buffer.Bytes.wrap("signature"))
                .build();
        listener.queuePushChange(V0790HistorySchema.HINTS_KEY_PROVENANCE_STATE_ID, provenance);
        final var change = listener.getStateChanges().getFirst();
        final var restored = StateChange.PROTOBUF.parse(StateChange.PROTOBUF.toBytes(change));
        assertEquals(V0790HistorySchema.HINTS_KEY_PROVENANCE_STATE_ID, restored.stateId());
        assertEquals(provenance, BlockStreamUtils.queuePushFor(restored.queuePushOrThrow()));
    }

    @Test
    void witnessMapChangesCanBeReplayedWithoutLosingFields() throws Exception {
        final var key = new ProtoLong(2L);
        final var record = HintsKeyWitnessRecord.newBuilder()
                .provenance(HintsKeyProvenance.newBuilder()
                        .sourceHintsConstructionId(1L)
                        .targetHintsConstructionId(2L)
                        .targetVerificationKey(com.hedera.pbj.runtime.io.buffer.Bytes.wrap("new"))
                        .build())
                .activationTime(com.hedera.hapi.node.base.Timestamp.newBuilder()
                        .seconds(123)
                        .build())
                .witness(HintsKeyWitness.newBuilder()
                        .targetHintsConstructionId(2L)
                        .timestamp(com.hedera.hapi.node.base.Timestamp.newBuilder()
                                .seconds(124)
                                .build())
                        .siblingHash(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(new byte[32]))
                        .signature(com.hedera.pbj.runtime.io.buffer.Bytes.wrap("signature"))
                        .build())
                .build();
        final int stateId = com.hedera.node.app.history.schemas.V0800HistorySchema.HINTS_KEY_WITNESSES_STATE_ID;
        listener.mapUpdateChange(stateId, key, record);
        final var restored = StateChange.PROTOBUF.parse(
                StateChange.PROTOBUF.toBytes(listener.getStateChanges().getFirst()));
        assertEquals(stateId, restored.stateId());
        assertEquals(key, BlockStreamUtils.mapKeyFor(restored.mapUpdateOrThrow().keyOrThrow()));
        assertEquals(
                record, BlockStreamUtils.mapValueFor(restored.mapUpdateOrThrow().valueOrThrow()));
    }

    @Test
    void clprChannelIndexNumMapChangesCanBeReplayed() throws Exception {
        final var key = new ProtoBytes(Bytes.wrap(new byte[32]));
        final var indexNum = new ProtoLong(7L);
        listener.mapUpdateChange(CHANNEL_INDEX_NUMS_STATE_ID, key, indexNum);
        final var restored = StateChange.PROTOBUF.parse(
                StateChange.PROTOBUF.toBytes(listener.getStateChanges().getFirst()));
        assertEquals(CHANNEL_INDEX_NUMS_STATE_ID, restored.stateId());
        assertEquals(key, BlockStreamUtils.mapKeyFor(restored.mapUpdateOrThrow().keyOrThrow()));
        assertEquals(
                indexNum,
                BlockStreamUtils.mapValueFor(restored.mapUpdateOrThrow().valueOrThrow()));
    }

    @Test
    void testQueuePopChange() {
        listener.queuePopChange(STATE_ID);

        StateChange stateChange = listener.getStateChanges().getFirst();
        assertEquals(QUEUE_POP, stateChange.changeOperation().kind());
        assertEquals(STATE_ID, stateChange.stateId());
    }
}
