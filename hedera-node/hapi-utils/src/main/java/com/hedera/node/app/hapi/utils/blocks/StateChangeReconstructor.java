// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.blocks;

import com.hedera.hapi.block.stream.Block;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.output.MapChangeKey;
import com.hedera.hapi.block.stream.output.MapChangeValue;
import com.hedera.hapi.block.stream.output.SingletonUpdateChange;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.pbj.runtime.OneOf;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Retains supported entity values while translating a complete stream from genesis (or seeded
 * full updates). A production replay consumer should instead keep these values in its state store.
 * Instances are confined to one ordered replay and must never be shared between histories.
 */
public final class StateChangeReconstructor {
    private record Entry(int stateId, MapChangeKey key) {}

    private final Map<Entry, Object> maps = new HashMap<>();
    private final Map<Integer, Object> singletons = new HashMap<>();

    /**
     * Expands values for record/trace translation only. The returned block has different bytes;
     * its original proofs MUST NOT be checked against these bytes. Always verify the original block.
     */
    public Block fullValuesForTranslation(final Block block) {
        StateChangePartials.validateBlockPartials(block);
        final var items = new ArrayList<BlockItem>(block.items().size());
        for (final var item : block.items()) {
            items.add(
                    item.hasStateChanges()
                            ? item.copyBuilder()
                                    .stateChanges(reconstruct(item.stateChangesOrThrow()))
                                    .build()
                            : item);
        }
        return block.copyBuilder().items(items).build();
    }

    /** Applies changes in stream order and returns full-value equivalents. */
    public StateChanges reconstruct(final StateChanges changes) {
        final var output = new ArrayList<StateChange>(changes.stateChanges().size());
        for (final var change : changes.stateChanges()) {
            output.add(reconstruct(change));
        }
        return changes.copyBuilder().stateChanges(output).build();
    }

    /**
     * Applies one change, which must be the next in stream order for its state, and returns its full-value
     * equivalent. Changes to other states may be left out, since replay is tracked per state.
     */
    public StateChange reconstruct(final StateChange change) {
        StateChange full = change;
        if (change.hasMapUpdate()) {
            final var update = change.mapUpdateOrThrow();
            final var choice = update.valueOrThrow().valueChoice();
            final var entry = new Entry(change.stateId(), update.keyOrThrow());
            if (update.partial() || StateChangePartials.mapType(choice.kind().protoOrdinal()) != null) {
                final var value = StateChangePartials.applyMap(change.stateId(), maps.get(entry), update);
                maps.put(entry, value);
                full = change.copyBuilder()
                        .mapUpdate(update.copyBuilder()
                                .value(new MapChangeValue(new OneOf<>(
                                        choice.kind(),
                                        StateChangePartials.mapType(
                                                        choice.kind().protoOrdinal())
                                                .wireValue(value))))
                                .partial(false)
                                .clearedFields(List.of()))
                        .build();
            } else {
                maps.remove(entry);
            }
        } else if (change.hasMapDelete()) {
            maps.remove(new Entry(change.stateId(), change.mapDeleteOrThrow().keyOrThrow()));
        } else if (change.hasSingletonUpdate()) {
            final var update = change.singletonUpdateOrThrow();
            if (update.partial()
                    || StateChangePartials.singletonType(
                                    update.newValue().kind().protoOrdinal())
                            != null) {
                final var reconstructed =
                        reconstructSingletonUpdate(change.stateId(), singletons.get(change.stateId()), update);
                singletons.put(change.stateId(), BlockStreamUtils.singletonPutFor(reconstructed));
                full = change.copyBuilder().singletonUpdate(reconstructed).build();
            } else {
                singletons.remove(change.stateId());
            }
        } else if (change.hasStateRemove()) {
            maps.keySet().removeIf(entry -> entry.stateId() == change.stateId());
            singletons.remove(change.stateId());
        }
        return full;
    }

    /** Applies PBJ replay and preserves the block-stream value kind for extraction or translation. */
    static SingletonUpdateChange reconstructSingletonUpdate(
            final int stateId, @Nullable final Object prior, final SingletonUpdateChange update) {
        final var value = StateChangePartials.applySingleton(stateId, prior, update);
        if (!update.partial()) {
            return update;
        }
        final var type =
                StateChangePartials.singletonType(update.newValue().kind().protoOrdinal());
        return new SingletonUpdateChange(
                false,
                List.of(),
                new OneOf<>(update.newValue().kind(), type.wireValue(value)),
                update.getUnknownFields());
    }
}
