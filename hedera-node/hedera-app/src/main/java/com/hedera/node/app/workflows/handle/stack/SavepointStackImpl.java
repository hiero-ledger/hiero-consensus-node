// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.stack;

import static com.hedera.hapi.node.base.HederaFunctionality.ATOMIC_BATCH;
import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_SUBMIT_BUNDLE;
import static com.hedera.hapi.node.base.HederaFunctionality.HOOK_DISPATCH;
import static com.hedera.hapi.node.base.HederaFunctionality.SCHEDULE_CREATE;
import static com.hedera.hapi.node.base.HederaFunctionality.SCHEDULE_SIGN;
import static com.hedera.hapi.node.base.ResponseCodeEnum.NO_SCHEDULING_ALLOWED_AFTER_SCHEDULED_RECURSION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.RECURSIVE_SCHEDULING_LIMIT_REACHED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.REVERTED_SUCCESS;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.BATCH_INNER;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.CHILD;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.NODE;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.PRECEDING;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.SCHEDULED;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior.IRREVERSIBLE;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior.REMOVABLE;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior.REVERSIBLE;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.NOOP_SIGNED_TX_CUSTOMIZER;
import static com.hedera.node.app.throttle.schemas.V0490CongestionThrottleSchema.CONGESTION_LEVEL_STARTS_STATE_ID;
import static com.hedera.node.app.throttle.schemas.V0490CongestionThrottleSchema.THROTTLE_USAGE_SNAPSHOTS_STATE_ID;
import static com.hedera.node.app.workflows.handle.stack.savepoints.AbstractSavepoint.SUCCESSES;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.BOTH;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.state.congestion.CongestionLevelStarts;
import com.hedera.hapi.node.state.throttles.ThrottleUsageSnapshots;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.node.app.blocks.impl.BlockStreamBuilder;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.blocks.impl.PairedStreamBuilder;
import com.hedera.node.app.spi.records.RecordSource;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.app.state.ReadonlyStatesWrapper;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.state.WrappedState;
import com.hedera.node.app.state.recordcache.BlockRecordSource;
import com.hedera.node.app.state.recordcache.LegacyListRecordSource;
import com.hedera.node.app.throttle.CongestionThrottleService;
import com.hedera.node.app.workflows.handle.HandleOutput;
import com.hedera.node.app.workflows.handle.record.RecordStreamBuilder;
import com.hedera.node.app.workflows.handle.stack.savepoints.BuilderSinkImpl;
import com.hedera.node.app.workflows.handle.stack.savepoints.FirstChildSavepoint;
import com.hedera.node.app.workflows.handle.stack.savepoints.FirstRootSavepoint;
import com.hedera.node.app.workflows.handle.stack.savepoints.FollowingSavepoint;
import com.hedera.node.config.types.StreamMode;
import com.swirlds.state.State;
import com.swirlds.state.spi.ReadableStates;
import com.swirlds.state.spi.WritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.hiero.base.crypto.Hash;

/**
 * A stack of savepoints scoped to a dispatch. Each savepoint captures the state of the {@link State} at the time
 * the savepoint was created and all the changes made to the state from the time savepoint was created, along with all
 * the stream builders created in the savepoint.
 */
public class SavepointStackImpl implements HandleContext.SavepointStack, State {
    private final State state;
    private final Deque<Savepoint> stack = new ArrayDeque<>();
    private final Map<String, WritableStatesStack> writableStatesMap = new HashMap<>();

    /**
     * Receives the anchors held by savepoints that were rolled back, so work applied outside the state on behalf of
     * the changes in those savepoints can be undone.
     */
    @FunctionalInterface
    public interface RollbackObserver {
        /**
         * Called once per rollback, after the savepoints are discarded.
         *
         * @param stack the stack the rollback was performed on, which now shows the state without the discarded changes
         * @param anchors the anchors the discarded savepoints held, in the order they were anchored
         */
        void onRollback(@NonNull SavepointStackImpl stack, @NonNull List<Object> anchors);
    }

    private record Anchor(@NonNull Object value, @NonNull RollbackObserver observer) {}

    // The anchors held by each savepoint of this stack; created on first use, as few transactions anchor anything
    @Nullable
    private Map<Savepoint, List<Anchor>> anchorsBySavepoint;
    /**
     * The stream builder for the transaction whose dispatch created this stack.
     */
    private final StreamBuilder baseBuilder;
    // For the root stack of a user dispatch, the final sink of all created stream builders; otherwise null,
    // because child stacks flush their builders into the savepoint at the top of their parent stack
    @Nullable
    private final BuilderSink builderSink;

    /**
     * For the root stack of a user dispatch, the transaction id of the batch inner transaction that dispatched each
     * builder still needing an id when {@link #buildHandleOutput(Instant, ExchangeRateSet, Long)} runs; null until
     * some builder is dispatched within a batch inner transaction, and always null for a child stack, which records
     * its builders' owners in the root stack.
     * <p>
     * These owners have to be recorded when the dispatch happens: a {@link TransactionCategory#PRECEDING} builder
     * reaches the root sink either before or after its own inner transaction, depending on whether its dispatch
     * escapes an enclosing savepoint, so position does not identify it.
     */
    @Nullable
    private Map<StreamBuilder, TransactionID> batchInnerIdsByBuilder;

    // Values attached to this stack, also visible to the stacks of the dispatches made from it
    @Nullable
    private Map<Class<?>, Object> attachments;

    @Nullable
    private final ImmediateStateChangeListener immediateStateChangeListener;

    @Nullable
    private final BoundaryStateChangeListener boundaryStateChangeListener;

    private final StreamMode streamMode;

    private final BooleanSupplier blockStreamOutputSuppressed;
    // Per-dispatch trace-data cap; inherited by child stacks so batched/scheduled calls enforce the same limit
    private final int maxSerializedTraceDataBytes;

    private int numPresetIds;
    private int noncesPerPresetId;
    private boolean presetIdsAllowed;

    /**
     * Constructs the root {@link SavepointStackImpl} for the given state at the start of handling a user transaction.
     *
     * @param state the state
     * @param maxBuildersBeforeUser the maximum number of preceding builders with available consensus times
     * @param maxBuildersAfterUser the maximum number of following builders with available consensus times
     * @param boundaryStateChangeListener the listener for the round state changes
     * @param immediateStateChangeListener the listener for the key/value state changes
     * @param streamMode the stream mode
     * @param maxSerializedTraceDataBytes the maximum estimated serialized contract trace data size in bytes
     * @return the root {@link SavepointStackImpl}
     */
    public static SavepointStackImpl newRootStack(
            @NonNull final State state,
            final int maxBuildersBeforeUser,
            final int maxBuildersAfterUser,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final ImmediateStateChangeListener immediateStateChangeListener,
            @NonNull final StreamMode streamMode,
            final int maxSerializedTraceDataBytes) {
        return newRootStack(
                state,
                maxBuildersBeforeUser,
                maxBuildersAfterUser,
                boundaryStateChangeListener,
                immediateStateChangeListener,
                streamMode,
                maxSerializedTraceDataBytes,
                () -> false);
    }

    /**
     * Constructs the root stack with a supplier indicating whether preview block output is suppressed.
     *
     * @param state the state
     * @param maxBuildersBeforeUser the maximum number of preceding builders with available consensus times
     * @param maxBuildersAfterUser the maximum number of following builders with available consensus times
     * @param boundaryStateChangeListener the listener for the round state changes
     * @param immediateStateChangeListener the listener for the key/value state changes
     * @param streamMode the stream mode
     * @param maxSerializedTraceDataBytes the maximum estimated serialized contract trace data size in bytes
     * @param blockStreamOutputSuppressed supplies whether block output is suppressed for the current block
     * @return the root {@link SavepointStackImpl}
     */
    public static SavepointStackImpl newRootStack(
            @NonNull final State state,
            final int maxBuildersBeforeUser,
            final int maxBuildersAfterUser,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final ImmediateStateChangeListener immediateStateChangeListener,
            @NonNull final StreamMode streamMode,
            final int maxSerializedTraceDataBytes,
            @NonNull final BooleanSupplier blockStreamOutputSuppressed) {
        return new SavepointStackImpl(
                state,
                maxBuildersBeforeUser,
                maxBuildersAfterUser,
                boundaryStateChangeListener,
                immediateStateChangeListener,
                streamMode,
                maxSerializedTraceDataBytes,
                blockStreamOutputSuppressed);
    }

    /**
     * Constructs a new child {@link SavepointStackImpl} for the given state, where the child dispatch has the given
     * reversing behavior, transaction category, and record customizer.
     *
     * @param root              the state on which the child dispatch is based
     * @param reversingBehavior the reversing behavior for the initial dispatch
     * @param category          the transaction category
     * @param customizer        the record customizer
     * @param streamMode        the stream mode
     * @return the child {@link SavepointStackImpl}
     */
    public static SavepointStackImpl newChildStack(
            @NonNull final SavepointStackImpl root,
            @NonNull final StreamBuilder.ReversingBehavior reversingBehavior,
            @NonNull final TransactionCategory category,
            @NonNull final StreamBuilder.SignedTxCustomizer customizer,
            @NonNull final StreamMode streamMode) {
        return new SavepointStackImpl(root, reversingBehavior, category, customizer, streamMode);
    }

    /**
     * Constructs a new root {@link SavepointStackImpl} with the given root state.
     *
     * @param state                         the state
     * @param maxBuildersBeforeUser         the maximum number of preceding builders to create
     * @param maxBuildersAfterUser          the maximum number of following builders to create
     * @param boundaryStateChangeListener   the listener for the round state changes
     * @param immediateStateChangeListener  the listener for the key-value state changes
     * @param streamMode                    the stream mode
     */
    private SavepointStackImpl(
            @NonNull final State state,
            final int maxBuildersBeforeUser,
            final int maxBuildersAfterUser,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final ImmediateStateChangeListener immediateStateChangeListener,
            @NonNull final StreamMode streamMode,
            final int maxSerializedTraceDataBytes,
            @NonNull final BooleanSupplier blockStreamOutputSuppressed) {
        this.state = requireNonNull(state);
        this.immediateStateChangeListener = requireNonNull(immediateStateChangeListener);
        this.boundaryStateChangeListener = requireNonNull(boundaryStateChangeListener);
        this.streamMode = requireNonNull(streamMode);
        this.blockStreamOutputSuppressed = requireNonNull(blockStreamOutputSuppressed);
        this.maxSerializedTraceDataBytes = maxSerializedTraceDataBytes;
        builderSink = new BuilderSinkImpl(maxBuildersBeforeUser, maxBuildersAfterUser + 1);
        presetIdsAllowed = true;
        // The +1 puts preset nonces strictly past the largest offset buildHandleOutput() can assign
        noncesPerPresetId = maxBuildersBeforeUser + maxBuildersAfterUser + 1;
        setupFirstSavepoint(USER);
        baseBuilder = createBaseBuilder(REVERSIBLE, USER, NOOP_SIGNED_TX_CUSTOMIZER);
    }

    /**
     * Constructs a new child {@link SavepointStackImpl} with the given parent stack and the provided
     * characteristics of the dispatch.
     *
     * @param parent            the parent stack
     * @param reversingBehavior the reversing behavior of the dispatch
     * @param category          the category of the dispatch
     * @param customizer        the record customizer for the dispatch
     * @param streamMode        the stream mode
     */
    private SavepointStackImpl(
            @NonNull final SavepointStackImpl parent,
            @NonNull final StreamBuilder.ReversingBehavior reversingBehavior,
            @NonNull final TransactionCategory category,
            @NonNull final StreamBuilder.SignedTxCustomizer customizer,
            @NonNull final StreamMode streamMode) {
        requireNonNull(reversingBehavior);
        requireNonNull(customizer);
        requireNonNull(category);
        this.streamMode = requireNonNull(streamMode);
        this.blockStreamOutputSuppressed = parent.blockStreamOutputSuppressed;
        this.state = requireNonNull(parent);
        this.maxSerializedTraceDataBytes = parent.maxSerializedTraceDataBytes;
        this.builderSink = null;
        this.immediateStateChangeListener = null;
        this.boundaryStateChangeListener = null;
        setupFirstSavepoint(category);
        baseBuilder = createBaseBuilder(reversingBehavior, category, customizer);
        trackAnyEnclosingBatchInner(baseBuilder);
        presetIdsAllowed = false;
    }

    @Override
    public void createSavepoint() {
        stack.push(new FollowingSavepoint(new WrappedState(peek().state()), peek()));
    }

    @Override
    public void createSavepoint(final int maxChildRecords) {
        stack.push(new FollowingSavepoint(new WrappedState(peek().state()), peek(), maxChildRecords));
    }

    @Override
    public int childRecordCapacity() {
        return peek().followingCapacity();
    }

    @Override
    public void commit() {
        if (stack.size() <= 1) {
            throw new IllegalStateException("The savepoint stack is empty");
        }
        final var committed = stack.pop();
        committed.commit();
        // The committed changes now belong to the savepoint beneath, and so do the anchors that follow them
        adoptAnchors(takeAnchorsOf(committed));
    }

    @Override
    public void rollback() {
        if (stack.size() <= 1) {
            throw new IllegalStateException("The savepoint stack is empty");
        }
        final var discarded = stack.pop();
        discarded.rollback();
        notifyRolledBack(takeAnchorsOf(discarded));
    }

    /**
     * Anchors the given value to the changes in the current savepoint of this stack. The anchor follows those changes:
     * committing the savepoint moves it to the savepoint beneath, and committing the full stack moves it to the
     * current savepoint of the parent stack, or drops it if this is a root stack. If a savepoint holding the anchor is
     * rolled back, the observer is called with every anchor that rollback discarded and the anchor is dropped.
     *
     * @param value the value to anchor
     * @param observer the observer to call if the changes are rolled back
     */
    public void anchorToCurrentSavepoint(@NonNull final Object value, @NonNull final RollbackObserver observer) {
        requireNonNull(value);
        requireNonNull(observer);
        adoptAnchors(List.of(new Anchor(value, observer)));
    }

    private void adoptAnchors(@NonNull final List<Anchor> anchors) {
        if (anchors.isEmpty()) {
            return;
        }
        if (anchorsBySavepoint == null) {
            anchorsBySavepoint = new IdentityHashMap<>();
        }
        anchorsBySavepoint.computeIfAbsent(peek(), k -> new ArrayList<>()).addAll(anchors);
    }

    private List<Anchor> takeAnchorsOf(@NonNull final Savepoint savepoint) {
        if (anchorsBySavepoint == null) {
            return List.of();
        }
        final var anchors = anchorsBySavepoint.remove(savepoint);
        return anchors == null ? List.of() : anchors;
    }

    /**
     * Calls each observer of the given discarded anchors once, with its anchors in the order they were anchored. Every
     * observer is called even if an earlier one fails; the first failure is rethrown with later ones suppressed.
     */
    private void notifyRolledBack(@NonNull final List<Anchor> discarded) {
        if (discarded.isEmpty()) {
            return;
        }
        final Map<RollbackObserver, List<Object>> valuesByObserver = new LinkedHashMap<>();
        for (final var anchor : discarded) {
            valuesByObserver
                    .computeIfAbsent(anchor.observer(), k -> new ArrayList<>())
                    .add(anchor.value());
        }
        RuntimeException firstFailure = null;
        for (final var entry : valuesByObserver.entrySet()) {
            try {
                entry.getKey().onRollback(this, entry.getValue());
            } catch (final RuntimeException e) {
                if (firstFailure == null) {
                    firstFailure = e;
                } else {
                    firstFailure.addSuppressed(e);
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    @Override
    public void rollbackPreservingThrottleUsage() {
        // Child finalization saved these together. Read its exact charges (including exemptions and refunds)
        // before popping the callback, then publish them where the next child will reload its throttles.
        final var throttles = getWritableStates(CongestionThrottleService.NAME);
        final var usage = throttles.<ThrottleUsageSnapshots>getSingleton(THROTTLE_USAGE_SNAPSHOTS_STATE_ID);
        final var congestion = throttles.<CongestionLevelStarts>getSingleton(CONGESTION_LEVEL_STARTS_STATE_ID);
        final var finalizedUsage = requireNonNull(usage.get());
        final var finalizedCongestion = requireNonNull(congestion.get());
        rollback();
        usage.put(finalizedUsage);
        congestion.put(finalizedCongestion);
    }

    @Override
    public int depth() {
        return stack.size();
    }

    /**
     * Commits all state changes captured in this stack, without capturing the details
     * for the block stream.
     *
     * @throws NullPointerException if called on the root stack
     */
    public void commitFullStack() {
        commitTransaction(baseBuilder);
    }

    /**
     * Commits all state changes captured in this stack; and captures the details for
     * the block stream, correlated to the given builder.
     *
     * @param builder the builder to correlate the state changes to
     */
    public void commitTransaction(@NonNull final StreamBuilder builder) {
        requireNonNull(builder);
        if (streamMode != RECORDS && immediateStateChangeListener != null) {
            immediateStateChangeListener.reset(logicallyIdenticalValueTestFor(builder));
        }
        // Savepoints are committed from the newest to the oldest, so collect the anchors from the oldest to the newest
        final List<Anchor> anchors = new ArrayList<>();
        for (final var it = stack.descendingIterator(); it.hasNext(); ) {
            anchors.addAll(takeAnchorsOf(it.next()));
        }
        while (!stack.isEmpty()) {
            final var savepoint = stack.pop();
            // If this is a root stack, track the collected node fees for the block
            if (boundaryStateChangeListener != null && stack.isEmpty()) {
                boundaryStateChangeListener.trackCollectedNodeFees(savepoint.getNodeFeesCollected());
            }
            savepoint.commit();
        }
        if (streamMode != RECORDS && immediateStateChangeListener != null) {
            builder.stateChanges(immediateStateChangeListener.getStateChanges());
        }
        setupFirstSavepoint(baseBuilder.category());
        // The committed changes now belong to the current savepoint of the parent stack, and so do the anchors that
        // follow them; the changes of a root stack are final, so nothing can discard them any more
        if (state instanceof SavepointStackImpl parentStack) {
            parentStack.adoptAnchors(anchors);
        }
    }

    /**
     * Includes the tests of immediately scheduled dispatches when their writes reach the scheduling parent's root
     * listener. Other transaction types retain their own predicate and tracing policy. A key is identical only if
     * none of the successful implicit traces changed its logical value; if explicit writes are also present, their
     * tests are unavailable, so conservatively leave all updates non-identical.
     */
    private @Nullable Predicate<Object> logicallyIdenticalValueTestFor(@NonNull final StreamBuilder builder) {
        var test = builder.logicallyIdenticalValueTest();
        if (builder.functionality() != SCHEDULE_CREATE && builder.functionality() != SCHEDULE_SIGN) {
            return test;
        }
        // Only inspect pending savepoints: builders in the root sink have already had their state changes committed.
        final List<StreamBuilder> pendingBuilders = new ArrayList<>();
        for (final var savepoint : stack) {
            savepoint.forEachOtherBuilder(pendingBuilders::add, StreamBuilder.class, builder);
        }
        for (final var other : pendingBuilders) {
            if (!SUCCESSES.contains(other.status())) {
                continue;
            }
            final var otherTest = other.logicallyIdenticalValueTest();
            if (otherTest != null) {
                test = test == null ? otherTest : test.and(otherTest);
            } else if (other instanceof BlockStreamBuilder blockBuilder && blockBuilder.hasExplicitContractSlotWrites()
                    || other instanceof PairedStreamBuilder pairedBuilder
                            && pairedBuilder.blockStreamBuilder().hasExplicitContractSlotWrites()) {
                return null;
            }
        }
        return test;
    }

    /**
     * Rolls back all state changes captured in this stack.
     */
    public void rollbackFullStack() {
        final List<Anchor> discarded = new ArrayList<>();
        for (final var it = stack.descendingIterator(); it.hasNext(); ) {
            discarded.addAll(takeAnchorsOf(it.next()));
        }
        while (!stack.isEmpty()) {
            stack.pop().rollback();
        }
        // Rolling back is idempotent for stream builders; so make certain here that we do it for our base builder
        // (if we were used to persist stake-period changes, it will have already been "flushed" into our sink)
        baseBuilder.nullOutSideEffectFields();
        if (SUCCESSES.contains(baseBuilder.status())) {
            baseBuilder.status(REVERTED_SUCCESS);
        }
        setupFirstSavepoint(baseBuilder.category());
        notifyRolledBack(discarded);
    }

    /**
     * Returns true when this stack's base builder should be finalized with staking rewards; that is, when
     * the stack is for a top-level transaction (either a user transaction or a triggered execution like an
     * expiring scheduled transaction with {@code wait_for_expiry=true}).
     *
     * <p>A scheduled transaction executed immediately as a child of its {@code ScheduleCreate} or
     * {@code ScheduleSign} does not qualify; its parent settles the rewards for every account it touched.
     */
    public boolean permitsStakingRewards() {
        return builderSink != null;
    }

    /**
     * Returns the root {@link ReadableStates} for the given service name.
     *
     * @param serviceName the name of the service
     * @return the root {@link ReadableStates} for the given service name
     */
    @NonNull
    public ReadableStates rootStates(@NonNull final String serviceName) {
        return state.getReadableStates(serviceName);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The {@link ReadableStates} instances returned from this method are based on the {@link WritableStates} instances
     * for the same service name. This means that any modifications to the {@link WritableStates} will be reflected
     * in the {@link ReadableStates} instances returned from this method.
     * <p>
     * Unlike other {@link State} implementations, the returned {@link ReadableStates} of this implementation
     * must only be used in the handle workflow.
     */
    @Override
    @NonNull
    public ReadableStates getReadableStates(@NonNull String serviceName) {
        return new ReadonlyStatesWrapper(getWritableStates(serviceName));
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method guarantees that the same {@link WritableStates} instance is returned for the same {@code serviceName}
     * to ensure all modifications to a {@link WritableStates} are kept together.
     */
    @Override
    @NonNull
    public WritableStates getWritableStates(@NonNull final String serviceName) {
        if (stack.isEmpty()) {
            throw new IllegalStateException("The stack has already been committed");
        }
        return writableStatesMap.computeIfAbsent(serviceName, s -> new WritableStatesStack(this, s));
    }

    @NonNull
    @Override
    public <T extends StreamBuilder> T getBaseBuilder(@NonNull Class<T> recordBuilderClass) {
        requireNonNull(recordBuilderClass, "recordBuilderClass must not be null");
        return castBuilder(baseBuilder, recordBuilderClass);
    }

    @NonNull
    @Override
    public <T> T addChildRecordBuilder(
            @NonNull Class<T> recordBuilderClass, @NonNull final HederaFunctionality functionality) {
        requireNonNull(functionality);
        final var result = createReversibleChildBuilder().functionality(functionality);
        return castBuilder(result, recordBuilderClass);
    }

    @NonNull
    @Override
    public <T> T addRemovableChildRecordBuilder(
            @NonNull Class<T> recordBuilderClass, @NonNull final HederaFunctionality functionality) {
        requireNonNull(functionality);
        final var result = createRemovableChildBuilder().functionality(functionality);
        return castBuilder(result, recordBuilderClass);
    }

    public static <T> T castBuilder(@NonNull final StreamBuilder builder, @NonNull final Class<T> builderClass) {
        if (!builderClass.isInstance(builder)) {
            throw new IllegalArgumentException("Not a valid record builder class");
        }
        return builderClass.cast(builder);
    }

    /**
     * May only be called on the root stack to determine if this stack has capacity to create more system records
     * as preceding dispatches.
     *
     * @return whether there are more system records to be created
     * @throws NullPointerException if called on a non-root stack
     */
    public boolean rootHasPrecedingCapacity() {
        return requireNonNull(builderSink).precedingCapacity()
                > requireNonNull(stack.peekFirst()).numPreceding();
    }

    /**
     * Whether this stack has accumulated any stream builders other than its base builder; important to know when
     * determining the record finalization work to be done.
     *
     * @return whether this stack has any stream builders other than the base builder
     */
    public boolean hasNonBaseStreamBuilder() {
        if (builderSink != null && builderSink.hasBuilderOtherThan(baseBuilder)) {
            return true;
        }
        for (final var savepoint : stack) {
            if (savepoint.hasBuilderOtherThan(baseBuilder)) {
                return true;
            }
        }
        return false;
    }

    /**
     * For each stream builder in this stack other than the designated base builder, invokes the given consumer
     * with the builder cast to the given type.
     *
     * @param builderClass the type to cast the builders to
     * @param consumer     the consumer to invoke
     * @param <T>          the type to cast the builders to
     */
    public <T> void forEachNonBaseBuilder(@NonNull final Class<T> builderClass, @NonNull final Consumer<T> consumer) {
        requireNonNull(builderClass);
        requireNonNull(consumer);
        if (builderSink != null) {
            builderSink.forEachOtherBuilder(consumer, builderClass, baseBuilder);
        }
        for (var savepoint : stack) {
            savepoint.forEachOtherBuilder(consumer, builderClass, baseBuilder);
        }
    }

    @Override
    public void onRollback(@NonNull final Runnable action) {
        requireNonNull(action);
        peek().onRollback(action);
    }

    @Override
    public <T> void attach(@NonNull final Class<T> type, @NonNull final T value) {
        requireNonNull(type);
        requireNonNull(value);
        if (attachments == null) {
            attachments = new HashMap<>();
        }
        if (attachments.putIfAbsent(type, value) != null) {
            throw new IllegalStateException("A " + type.getSimpleName() + " is already attached to this stack");
        }
    }

    @Override
    public void detach(@NonNull final Class<?> type) {
        requireNonNull(type);
        if (attachments != null) {
            attachments.remove(type);
        }
    }

    @Override
    @Nullable
    public <T> T findInLineage(@NonNull final Class<T> type) {
        requireNonNull(type);
        final var value = attachments == null ? null : attachments.get(type);
        if (value != null) {
            return type.cast(value);
        }
        // A child stack also sees the values attached to the stacks of the dispatches that enclose it
        return state instanceof SavepointStackImpl parent ? parent.findInLineage(type) : null;
    }

    /**
     * Returns a transaction ID that can safely assigned to a child in this stack's context without
     * waiting to the end of the transaction.
     *
     * @param isLastAllowed whether the stack should refuse to create more preset ids after this one
     * @return the next expected transaction ID
     * @throws HandleException      if the last allowed preset id was already created, or if the nonce
     *                              changed from negative to positive, indicating there are no more nonces left for the base id
     * @throws NullPointerException if this is called before the base builder was given an id
     */
    public TransactionID nextPresetTxnId(final boolean isLastAllowed) {
        // The owner has to be resolved here, on the frame the request was made from; the recursion below reaches the
        // root stack, from which the enclosing batch inner transaction is no longer visible
        return nextPresetTxnId(isLastAllowed, enclosingBatchInnerTxnId());
    }

    /**
     * Returns the next preset transaction id, taking its payer and valid start from the given owner when the request
     * was made inside an atomic batch inner transaction, and its nonce from this stack's top-level transaction.
     *
     * <p>The nonce stays anchored on the top-level transaction even when the identity does not, which is what keeps
     * preset nonces clear of the sequential ones: {@link #buildHandleOutput(Instant, ExchangeRateSet, Long)} assigns
     * {@code topLevelNonce + offset} for an offset strictly less than {@code noncesPerPresetId}, so a preset nonce of
     * {@code topLevelNonce + k * noncesPerPresetId} always falls beyond every one of them. Keep both anchored here.
     *
     * @param isLastAllowed whether the stack should refuse to create more preset ids after this one
     * @param ownerId the batch inner transaction the request was made within, or null if there was none
     * @return the next expected transaction ID
     */
    private TransactionID nextPresetTxnId(final boolean isLastAllowed, @Nullable final TransactionID ownerId) {
        // Child stacks always delegate such requests to their parent
        if (state instanceof SavepointStackImpl parent) {
            return parent.nextPresetTxnId(isLastAllowed, ownerId);
        }
        if (!presetIdsAllowed) {
            throw new HandleException(NO_SCHEDULING_ALLOWED_AFTER_SCHEDULED_RECURSION);
        }
        numPresetIds++;
        if (isLastAllowed) {
            presetIdsAllowed = false;
        }
        final var topLevelId = requireNonNull(baseBuilder.transactionID());
        final var baseId = ownerId != null ? ownerId : topLevelId;
        final var presetNonce = topLevelId.nonce() + numPresetIds * noncesPerPresetId;
        if (topLevelId.nonce() < 0 && presetNonce >= 0) {
            throw new HandleException(RECURSIVE_SCHEDULING_LIMIT_REACHED);
        }
        return baseId.copyBuilder().nonce(presetNonce).build();
    }

    /**
     * Returns the {@link TransactionCategory} of the transaction that created this stack.
     *
     * @return the transaction category
     */
    public TransactionCategory txnCategory() {
        return baseBuilder.category();
    }

    /**
     * Creates a new stream builder for a removable child in the active savepoint.
     *
     * @return the new stream builder
     */
    public StreamBuilder createRemovableChildBuilder() {
        return trackAnyEnclosingBatchInner(
                peek().createNonBaseBuilder(REMOVABLE, CHILD, NOOP_SIGNED_TX_CUSTOMIZER, streamMode));
    }

    /**
     * Creates a new stream builder for a reversible child in the active savepoint.
     *
     * @return the new stream builder
     */
    public StreamBuilder createReversibleChildBuilder() {
        return trackAnyEnclosingBatchInner(
                peek().createNonBaseBuilder(REVERSIBLE, CHILD, NOOP_SIGNED_TX_CUSTOMIZER, streamMode));
    }

    /**
     * Creates a new stream builder for an irreversible preceding transaction in the active savepoint.
     *
     * @return the new stream builder
     */
    public StreamBuilder createIrreversiblePrecedingBuilder() {
        return trackAnyEnclosingBatchInner(
                peek().createNonBaseBuilder(IRREVERSIBLE, PRECEDING, NOOP_SIGNED_TX_CUSTOMIZER, streamMode));
    }

    /**
     * Returns the top savepoint without removing it from the stack.
     *
     * @return the top savepoint
     * @throws IllegalStateException if the stack has been committed already
     */
    public @NonNull Savepoint peek() {
        if (stack.isEmpty()) {
            throw new IllegalStateException("The stack has already been committed");
        }
        return stack.peek();
    }

    private static boolean isEvmExecution(final StreamBuilder builder) {
        return switch (builder.functionality()) {
            case CONTRACT_CALL, CONTRACT_CREATE, ETHEREUM_TRANSACTION, HOOK_DISPATCH -> true;
            case null, default -> false;
        };
    }

    /**
     * Selects explicit written values for this EVM dispatch and its enclosing EVM executions. Called after the
     * child builder is initialized, before executing it, so trace limits include these values before any commit.
     * Intermediate native dispatches (such as ScheduleSign or CryptoTransfer) do not break EVM ancestry.
     */
    public void configureEvmTraceForNestedDispatch() {
        if (streamMode == RECORDS || !isEvmExecution(baseBuilder)) {
            return;
        }
        boolean nested = false;
        State ancestor = state;
        while (ancestor instanceof SavepointStackImpl enclosing) {
            if (isEvmExecution(enclosing.baseBuilder)) {
                blockBuilderOf(enclosing.baseBuilder).retainEvmScopeDetails();
                nested = true;
            }
            ancestor = enclosing.state;
        }
        if (nested) {
            blockBuilderOf(baseBuilder).retainEvmScopeDetails();
        }
    }

    private static BlockStreamBuilder blockBuilderOf(final StreamBuilder builder) {
        return builder instanceof PairedStreamBuilder paired
                ? paired.blockStreamBuilder()
                : (BlockStreamBuilder) builder;
    }

    /**
     * Builds the {@link BlockRecordSource} and/or {@link RecordSource} for this user transaction. This is only used in
     * {@link com.hedera.node.app.workflows.standalone.TransactionExecutor}
     *
     * @param consensusTime consensus time of the transaction
     * @param exchangeRates the active exchange rates
     * @return the source of records and/or blocks for the transaction
     */
    public HandleOutput buildHandleOutput(
            @NonNull final Instant consensusTime, @NonNull final ExchangeRateSet exchangeRates) {
        return buildHandleOutput(consensusTime, exchangeRates, null);
    }

    /**
     * Builds the {@link BlockRecordSource} and/or {@link RecordSource} for this user transaction.
     *
     * @param consensusTime consensus time of the transaction
     * @param exchangeRates the active exchange rates
     * @param blockNumber the block number for the produced records, if known
     * @return the source of records and/or blocks for the transaction
     */
    public HandleOutput buildHandleOutput(
            @NonNull final Instant consensusTime,
            @NonNull final ExchangeRateSet exchangeRates,
            @Nullable final Long blockNumber) {
        final List<BlockStreamBuilder.Output> outputs = streamMode != RECORDS ? new LinkedList<>() : null;
        final List<SingleTransactionRecord> records = streamMode != BLOCKS ? new ArrayList<>() : null;
        final List<RecordSource.IdentifiedReceipt> receipts = streamMode != BLOCKS ? new ArrayList<>() : null;
        final boolean suppressBlockOutput = streamMode == BOTH && blockStreamOutputSuppressed.getAsBoolean();

        var lastAssignedConsenusTime = consensusTime;
        final var builders = requireNonNull(builderSink).allBuilders();
        TransactionID.Builder idBuilder = null;
        int indexOfParentBuilder = 0;
        int topLevelNonce = 0;
        boolean grouped = false;
        boolean isBatch = false;
        final int n = builders.size();
        for (int i = 0; i < n; i++) {
            final var builder = builders.get(i);
            final var category = builder.category();
            if (category == USER || category == NODE) {
                indexOfParentBuilder = i;
                topLevelNonce = builder.transactionID().nonce();
                idBuilder = builder.transactionID().copyBuilder();
                isBatch = builder.functionality() == ATOMIC_BATCH;
                grouped = isBatch || builder.functionality() == CLPR_SUBMIT_BUNDLE;
                break;
            }
        }

        int nextNonceOffset = 1;
        var parentConsensusTime = consensusTime;
        for (int i = 0; i < n; i++) {
            final var builder = builders.get(i);
            grouped |= builder.functionality() == HOOK_DISPATCH;
            final var nonceOffset = switch (builder.category()) {
                case USER, SCHEDULED, NODE, BATCH_INNER -> 0;
                case PRECEDING, CHILD -> nextNonceOffset++;
            };
            final var txnId = builder.transactionID();
            // If the builder does not already have a transaction id, then complete with the next nonce offset;
            // attributing it to the batch inner transaction that dispatched it, if there was one, and otherwise
            // to this stack's top-level transaction
            if (txnId == null || TransactionID.DEFAULT.equals(txnId)) {
                final var batchInnerId = batchInnerIdsByBuilder == null ? null : batchInnerIdsByBuilder.get(builder);
                final var baseIdBuilder = batchInnerId != null ? batchInnerId.copyBuilder() : requireNonNull(idBuilder);
                builder.transactionID(
                                baseIdBuilder.nonce(topLevelNonce + nonceOffset).build())
                        .syncBodyIdFromRecordId();
            }
            final var consensusNow = consensusTime.plusNanos((long) i - indexOfParentBuilder);
            lastAssignedConsenusTime = consensusNow;
            builder.consensusTimestamp(consensusNow);

            if (i > indexOfParentBuilder) {
                switch (builder.category()) {
                    // In the block stream, we _do_ set a triggered tx's parent consensus time to the scheduling
                    // transaction that triggered it; noop for streamMode=RECORDS, c.f. RecordStreamBuilder
                    case SCHEDULED -> builder.exchangeRate(exchangeRates).triggeringParentConsensus(consensusTime);
                    case BATCH_INNER -> {
                        builder.parentConsensus(consensusTime).exchangeRate(null);
                        parentConsensusTime = consensusNow;
                    }
                    case PRECEDING -> builder.parentConsensus(consensusTime).exchangeRate(null);
                    case CHILD -> builder.parentConsensus(parentConsensusTime).exchangeRate(null);
                }
            }
            if (streamMode == BLOCKS) {
                builder.blockNumber(blockNumber);
            }

            switch (streamMode) {
                case RECORDS -> {
                    final var nextRecord = ((RecordStreamBuilder) builder).build();
                    records.add(nextRecord);
                    receipts.add(new RecordSource.IdentifiedReceipt(
                            nextRecord.transactionRecord().transactionIDOrThrow(),
                            nextRecord.transactionRecord().receiptOrThrow()));
                }
                case BLOCKS -> {
                    // Scheduled EVM executions share the parent's committed writes, but scheduling alone must not
                    // enable intermediate trace fields that are only needed for grouped execution.
                    final var sharedStateChanges =
                            grouped || builder.category() == SCHEDULED ? baseBuilder.getStateChanges() : null;
                    requireNonNull(outputs)
                            .add(((BlockStreamBuilder) builder)
                                    .build(builder == baseBuilder, sharedStateChanges, grouped));
                }
                case BOTH -> {
                    final var pairedBuilder = (PairedStreamBuilder) builder;
                    final var nextRecord = pairedBuilder.recordStreamBuilder().build();
                    records.add(nextRecord);
                    receipts.add(new RecordSource.IdentifiedReceipt(
                            nextRecord.transactionRecord().transactionIDOrThrow(),
                            nextRecord.transactionRecord().receiptOrThrow()));
                    if (!suppressBlockOutput) {
                        final var sharedStateChanges =
                                grouped || builder.category() == SCHEDULED ? baseBuilder.getStateChanges() : null;
                        requireNonNull(outputs)
                                .add(pairedBuilder
                                        .blockStreamBuilder()
                                        .build(builder == baseBuilder, sharedStateChanges, grouped));
                    }
                }
            }
        }
        BlockRecordSource blockRecordSource = null;
        if (streamMode != RECORDS) {
            blockRecordSource = new BlockRecordSource(outputs);
        }
        final var recordSource = streamMode != BLOCKS ? new LegacyListRecordSource(records, receipts) : null;
        return new HandleOutput(blockRecordSource, recordSource, lastAssignedConsenusTime);
    }

    /**
     * If the given builder was dispatched within the scope of an atomic batch inner transaction, records that inner
     * transaction's id as the builder's owner in the root stack; so that
     * {@link #buildHandleOutput(Instant, ExchangeRateSet, Long)} can stamp the builder with the identity of the inner
     * transaction that actually produced it.
     *
     * @param builder the builder just created in this stack
     * @return the given builder
     */
    private StreamBuilder trackAnyEnclosingBatchInner(@NonNull final StreamBuilder builder) {
        final var batchInnerId = enclosingBatchInnerTxnId();
        if (batchInnerId != null) {
            trackBatchInnerId(builder, batchInnerId);
        }
        return builder;
    }

    /**
     * Returns whether this is the root stack of a transaction, rather than the stack of a dispatch made within it.
     *
     * @return true if this is a root stack
     */
    public boolean isRoot() {
        return !(state instanceof SavepointStackImpl);
    }

    /**
     * Returns the stack of the enclosing dispatch this stack was created within, or null if this is a root stack.
     *
     * @return the parent stack, or null for a root stack
     */
    @Nullable
    public SavepointStackImpl parent() {
        return state instanceof SavepointStackImpl parentStack ? parentStack : null;
    }

    /**
     * Returns the transaction id of the nearest atomic batch inner transaction enclosing this stack, or null if this
     * stack is not being used within a batch inner transaction.
     */
    @Nullable
    TransactionID enclosingBatchInnerTxnId() {
        if (baseBuilder.category() == BATCH_INNER) {
            // Null only in the moment before a batch inner dispatch's base builder is initialized from its body,
            // which is not a case where an owner needs recording, since that builder has an id of its own
            return baseBuilder.transactionID();
        }
        return state instanceof SavepointStackImpl parent ? parent.enclosingBatchInnerTxnId() : null;
    }

    /**
     * Records the given builder's owning batch inner transaction id in the root stack, which is the stack that will
     * assign the builder an id of its own.
     *
     * @param builder the builder to record an owner for
     * @param batchInnerId the id of the batch inner transaction that dispatched the builder
     */
    public void trackBatchInnerId(@NonNull final StreamBuilder builder, @NonNull final TransactionID batchInnerId) {
        // Child stacks always delegate such requests to their parent
        if (state instanceof SavepointStackImpl parent) {
            parent.trackBatchInnerId(builder, batchInnerId);
            return;
        }
        if (batchInnerIdsByBuilder == null) {
            batchInnerIdsByBuilder = new IdentityHashMap<>();
        }
        batchInnerIdsByBuilder.put(builder, batchInnerId);
    }

    private void setupFirstSavepoint(@NonNull final TransactionCategory category) {
        if (state instanceof SavepointStackImpl parent) {
            stack.push(new FirstChildSavepoint(new WrappedState(state), parent.peek(), category));
        } else {
            stack.push(new FirstRootSavepoint(new WrappedState(state), requireNonNull(builderSink)));
        }
    }

    private StreamBuilder createBaseBuilder(
            @NonNull final StreamBuilder.ReversingBehavior reversingBehavior,
            @NonNull final TransactionCategory category,
            @NonNull final StreamBuilder.SignedTxCustomizer customizer) {
        final var builder = switch (streamMode) {
            case RECORDS ->
                new RecordStreamBuilder(reversingBehavior, customizer, category, maxSerializedTraceDataBytes);
            case BLOCKS -> new BlockStreamBuilder(reversingBehavior, customizer, category, maxSerializedTraceDataBytes);
            case BOTH -> new PairedStreamBuilder(reversingBehavior, customizer, category, maxSerializedTraceDataBytes);
        };
        if (!customizer.isSuppressed()) {
            // Other code is a bit simpler when we always put the base builder for a stack in its
            // "following" list, even if the stack is child stack for a preceding child dispatch;
            // the base builder will still end up in the correct relative position in the parent
            // sink because of how FirstChildSavepoint implements #commitBuilders()
            peek().addFollowingOrThrow(builder);
        }
        return builder;
    }

    @Override
    public void setHash(Hash hash) {
        state.setHash(hash);
    }
}
