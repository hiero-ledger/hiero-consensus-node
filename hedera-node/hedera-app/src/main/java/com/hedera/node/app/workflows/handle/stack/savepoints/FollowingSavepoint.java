// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.stack.savepoints;

import com.hedera.node.app.state.WrappedState;
import com.hedera.node.app.workflows.handle.stack.Savepoint;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Represents any save point that is not first in the stack. When the save point is committed, the records are
 * flushed into the following list of the parent sink. So this sink has a total capacity equal to the parent's
 * following capacity, unless it is created with a lower limit.
 */
public class FollowingSavepoint extends AbstractSavepoint {

    public FollowingSavepoint(@NonNull WrappedState state, @NonNull Savepoint parent) {
        super(state, parent, parent.followingCapacity());
    }

    /**
     * Constructs a savepoint that holds at most {@code maxBuilders} builders, or the parent's following capacity
     * if that is lower.
     *
     * @param state the current state
     * @param parent the parent savepoint
     * @param maxBuilders the maximum number of builders
     * @throws IllegalArgumentException if {@code maxBuilders} is negative
     */
    public FollowingSavepoint(@NonNull WrappedState state, @NonNull Savepoint parent, final int maxBuilders) {
        super(state, parent, Math.min(parent.followingCapacity(), requireNonNegative(maxBuilders)));
    }

    private static int requireNonNegative(final int maxBuilders) {
        if (maxBuilders < 0) {
            throw new IllegalArgumentException("Negative builder limit " + maxBuilders);
        }
        return maxBuilders;
    }

    @Override
    void commitBuilders() {
        flushFollowing(parent);
    }
}
