// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static java.util.Objects.requireNonNull;

import com.google.common.base.CharMatcher;
import edu.umd.cs.findbugs.annotations.NonNull;

/** Validates a peer-supplied chain id before it is stored as the peer's ledger identity. */
public final class ClprChainIdValidator {
    /** Minimum characters in a CAIP-2 chain id namespace. */
    public static final int MIN_CHAIN_NAMESPACE_LENGTH = 3;
    /** Maximum characters in a CAIP-2 chain id namespace. */
    public static final int MAX_CHAIN_NAMESPACE_LENGTH = 8;
    /** Maximum characters in a CAIP-2 chain id reference. */
    public static final int MAX_CHAIN_REFERENCE_LENGTH = 32;

    /** CAIP-2 namespace characters: {@code [-a-z0-9]}. */
    private static final CharMatcher CHAIN_NAMESPACE_CHARACTERS =
            CharMatcher.inRange('a', 'z').or(CharMatcher.inRange('0', '9')).or(CharMatcher.is('-'));
    /** CAIP-2 reference characters: {@code [-_a-zA-Z0-9]}. */
    private static final CharMatcher CHAIN_REFERENCE_CHARACTERS = CharMatcher.inRange('a', 'z')
            .or(CharMatcher.inRange('A', 'Z'))
            .or(CharMatcher.inRange('0', '9'))
            .or(CharMatcher.anyOf("-_"));

    private ClprChainIdValidator() {}

    /**
     * Whether a peer chain id may be stored: a CAIP-2 identifier {@code namespace:reference}, as the CLPR ledger
     * identity requires. The namespace is 3 to 8 characters of {@code [-a-z0-9]}, the reference 1 to 32 characters of
     * {@code [-_a-zA-Z0-9]}, separated by exactly one colon.
     *
     * @param chainId the peer-supplied chain id
     * @return whether the chain id is a well-formed CAIP-2 identifier
     * @see <a href="https://standards.chainagnostic.org/CAIPs/caip-2#syntax">CAIP-2 syntax</a>
     */
    public static boolean isValidChainId(@NonNull final String chainId) {
        requireNonNull(chainId);
        final int separator = chainId.indexOf(':');
        if (separator < 0 || chainId.indexOf(':', separator + 1) >= 0) {
            return false;
        }
        final var namespace = chainId.substring(0, separator);
        final var reference = chainId.substring(separator + 1);
        return namespace.length() >= MIN_CHAIN_NAMESPACE_LENGTH
                && namespace.length() <= MAX_CHAIN_NAMESPACE_LENGTH
                && CHAIN_NAMESPACE_CHARACTERS.matchesAllOf(namespace)
                && !reference.isEmpty()
                && reference.length() <= MAX_CHAIN_REFERENCE_LENGTH
                && CHAIN_REFERENCE_CHARACTERS.matchesAllOf(reference);
    }
}
