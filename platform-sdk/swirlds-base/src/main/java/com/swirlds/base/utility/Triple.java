// SPDX-License-Identifier: Apache-2.0
package com.swirlds.base.utility;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * An immutable tuple of three values, the three-element counterpart of {@link Pair}.
 *
 * @param left the first value
 * @param middle the second value
 * @param right the third value
 * @param <L> the type of the first value
 * @param <M> the type of the second value
 * @param <R> the type of the third value
 */
public record Triple<L, M, R>(L left, M middle, R right) {
    /**
     * Creates a new triple.
     *
     * @param left the first value
     * @param middle the second value
     * @param right the third value
     * @return the new triple
     */
    @NonNull
    public static <L, M, R> Triple<L, M, R> of(
            @Nullable final L left, @Nullable final M middle, @Nullable final R right) {
        return new Triple<>(left, middle, right);
    }
}
