// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.canton;

import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.rlpList;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.rlpString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Tests of the mediator-signature counts that price a Canton proof before it is verified. They count the entries of
 * each verdict's signature list without checking any signature, so the proofs here only carry the RLP shape.
 */
class CantonSignatureCountTest {
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] FILLER = rlpString(new byte[] {1});

    @Test
    void countsTheEntriesOfTheBundleVerdict() {
        assertThat(CantonSignatureCount.ofBundle(bundle(verdict(3)))).isEqualTo(3);
    }

    @Test
    void countsAnEmptyBundleSignatureListAsZero() {
        assertThat(CantonSignatureCount.ofBundle(bundle(verdict(0)))).isZero();
    }

    @Test
    void rejectsABundleOfTheWrongShape() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(rlpList(verdict(1))))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsABundleVerdictOfTheWrongShape() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(bundle(rlpList(FILLER))))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void countsTheConfigVerdictAloneWithoutAManifestProof() {
        assertThat(CantonSignatureCount.ofConfig(config(verdict(2)), EMPTY)).isEqualTo(2);
    }

    @Test
    void addsTheManifestVerdictToTheConfigVerdict() {
        assertThat(CantonSignatureCount.ofConfig(config(verdict(2)), manifest(verdict(5))))
                .isEqualTo(7);
    }

    @Test
    void rejectsAConfigProofOfTheWrongShape() {
        assertThatThrownBy(() -> CantonSignatureCount.ofConfig(rlpList(verdict(1)), EMPTY))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsAManifestProofOfTheWrongShape() {
        assertThatThrownBy(() -> CantonSignatureCount.ofConfig(config(verdict(1)), rlpList(verdict(1))))
                .isInstanceOf(CantonProofException.class);
    }

    /** {@code [typedContent, [[fingerprint, signature, delegation] × n]]}. */
    private static byte[] verdict(final int signatures) {
        final byte[][] entries = new byte[signatures][];
        for (int i = 0; i < signatures; ++i) {
            entries[i] = rlpList(rlpString(new byte[32]), rlpString(new byte[64]), rlpString(EMPTY));
        }
        return rlpList(FILLER, rlpList(entries));
    }

    /** {@code [verdict, opening, createdIndex, mediatorSet, rotations, manifest, payloads]}. */
    private static byte[] bundle(final byte[] verdict) {
        return rlpList(verdict, FILLER, FILLER, FILLER, FILLER, FILLER, FILLER);
    }

    /** {@code [serviceAddress, chainId, configNanos, throttles, descriptor, verdict, [opening, createdIndex]]}. */
    private static byte[] config(final byte[] verdict) {
        return rlpList(FILLER, FILLER, FILLER, FILLER, FILLER, verdict, FILLER);
    }

    /** {@code [verdict, opening, createdIndex, manifestPreimage]}. */
    private static byte[] manifest(final byte[] verdict) {
        return rlpList(verdict, FILLER, FILLER, FILLER);
    }
}
