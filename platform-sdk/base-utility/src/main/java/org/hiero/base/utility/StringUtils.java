// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.utility;

import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * Null-safe utility methods for strings.
 */
public final class StringUtils {

    private StringUtils() {}

    /**
     * Checks whether a string is {@code null} or has no characters.
     *
     * @param s the string to check
     * @return {@code true} if {@code s} is {@code null} or empty
     */
    public static boolean isEmpty(@Nullable final String s) {
        return s == null || s.isEmpty();
    }

    /**
     * Checks whether a string is not {@code null} and has at least one character.
     *
     * @param s the string to check
     * @return {@code true} if {@code s} is not {@code null} and not empty
     */
    public static boolean isNotEmpty(@Nullable final String s) {
        return !isEmpty(s);
    }
}
