// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import java.util.HexFormat;

/** Hex conversion for command-line arguments and fixture files. */
final class Hex {
    private static final HexFormat FORMAT = HexFormat.of();
    private static final int MAX_SHOWN = 32;

    private Hex() {}

    /**
     * @param bytes the bytes to encode
     * @return the lowercase hex string, without a prefix
     */
    static String hex(final byte[] bytes) {
        return FORMAT.formatHex(bytes);
    }

    /**
     * @param text a hex string, with or without a {@code 0x} prefix
     * @return the decoded bytes
     * @throws IllegalArgumentException if the text is not hex
     */
    static byte[] unhex(final String text) {
        final String trimmed = text.trim();
        try {
            return FORMAT.parseHex(trimmed.startsWith("0x") ? trimmed.substring(2) : trimmed);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("Not a hex value with an even number of digits: " + abbreviate(trimmed));
        }
    }

    private static String abbreviate(final String text) {
        return text.length() <= MAX_SHOWN ? text : text.substring(0, MAX_SHOWN) + "...";
    }
}
