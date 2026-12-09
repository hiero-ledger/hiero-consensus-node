// SPDX-License-Identifier: Apache-2.0
package com.swirlds.base.function;

import java.util.function.BiFunction;

/**
 * Similar to {@link BiFunction} but accepts three arguments.
 *
 * @param <T> the type of the first arg accepted by the function
 * @param <U> the type of the second arg accepted by the function
 * @param <V> the type of the third arg accepted by the function
 * @param <R> the return type of the function
 */
@FunctionalInterface
public interface TriFunction<T, U, V, R> {

    /**
     * Apply the function.
     *
     * @param value1 the first input to the function
     * @param value2 the second input to the function
     * @param value3 the third input to the function
     * @return the value returned by the function
     */
    R apply(T value1, U value2, V value3);
}
