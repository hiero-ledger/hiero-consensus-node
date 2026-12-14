// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.canton;

import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonBytes.be32;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonBytes.sha256;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.fp;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.multihash;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.rlpList;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.rlpString;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.versionedV30;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonFixtures.Pb;
import org.junit.jupiter.api.Test;

/**
 * Tests of the signature counts that price a Canton proof before it is verified. They count the entries of each
 * verdict's signature list, and of each bundle rotation's topology transaction, without checking any signature, so
 * the proofs here only carry the RLP and protobuf shape.
 */
class CantonSignatureCountTest {
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] FILLER = rlpString(new byte[] {1});
    private static final byte[] EMPTY_STRING = {(byte) 0x80};
    private static final byte[] EMPTY_LIST = {(byte) 0xc0};
    private static final int VERDICT_SIGNATURES = 3;
    /** A versioned topology transaction (add, serial 1) with a one-field mapping. */
    private static final byte[] TX = versionedV30(new Pb()
            .varint(1, 1)
            .varint(2, 1)
            .field(3, new Pb().field(17, new byte[] {1}).build())
            .build());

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
    void addsNothingForEmptyRotations() {
        assertThat(CantonSignatureCount.ofBundle(bundle(verdict(VERDICT_SIGNATURES), EMPTY_STRING)))
                .isEqualTo(VERDICT_SIGNATURES);
        assertThat(CantonSignatureCount.ofBundle(bundle(verdict(VERDICT_SIGNATURES), EMPTY_LIST)))
                .isEqualTo(VERDICT_SIGNATURES);
    }

    @Test
    void aSignedRotationAddsItsTopologySignatureEntriesToTheVerdictCount() {
        final byte[] verdict = verdict(VERDICT_SIGNATURES);
        final int withoutRotation = CantonSignatureCount.ofBundle(bundle(verdict, EMPTY_STRING));
        final int withRotation = CantonSignatureCount.ofBundle(bundle(verdict, rotations(rotation(signedTx(2)))));

        assertThat(withoutRotation).isEqualTo(VERDICT_SIGNATURES);
        assertThat(withRotation).isEqualTo(VERDICT_SIGNATURES + 2);
    }

    @Test
    void addsTheTopologySignatureEntriesOfEveryRotation() {
        assertThat(CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rotations(rotation(signedTx(2)), rotation(signedTx(4))))))
                .isEqualTo(VERDICT_SIGNATURES + 6);
    }

    @Test
    void countsTheEntriesOfAMultiTransactionSignature() {
        assertThat(CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rotations(rotation(multiSignedTx())))))
                .isEqualTo(VERDICT_SIGNATURES + 3);
    }

    @Test
    void countsARotationWithoutSignaturesAsZero() {
        assertThat(CantonSignatureCount.ofBundle(bundle(verdict(VERDICT_SIGNATURES), rotations(rotation(signedTx(0))))))
                .isEqualTo(VERDICT_SIGNATURES);
    }

    @Test
    void rejectsRotationsThatAreNotATwoItemList() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rlpList(rlpList(rotation(signedTx(1)))))))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsRotationsThatAreAString() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(bundle(verdict(VERDICT_SIGNATURES), FILLER)))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsAnEmptyRotationList() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rlpList(rlpString(EMPTY), EMPTY_LIST))))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsARotationThatIsNotAThreeItemList() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rotations(rlpList(rlpString(signedTx(1)), EMPTY_STRING)))))
                .isInstanceOf(CantonProofException.class);
    }

    @Test
    void rejectsARotationWhoseTransactionIsMalformed() {
        assertThatThrownBy(() -> CantonSignatureCount.ofBundle(
                        bundle(verdict(VERDICT_SIGNATURES), rotations(rotation(new byte[] {1, 2, 3})))))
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

    /** {@code [verdict, opening, createdIndex, mediatorSet, rotations, manifest, payloads]}, without rotations. */
    private static byte[] bundle(final byte[] verdict) {
        return bundle(verdict, EMPTY_STRING);
    }

    /** {@code [verdict, opening, createdIndex, mediatorSet, rotations, manifest, payloads]}. */
    private static byte[] bundle(final byte[] verdict, final byte[] rotations) {
        return rlpList(verdict, FILLER, FILLER, FILLER, rotations, FILLER, FILLER);
    }

    /** {@code [ownerSet, [rotation, ...]]}. */
    private static byte[] rotations(final byte[]... rotations) {
        return rlpList(rlpString(FILLER), rlpList(rotations));
    }

    /** {@code [signedTopologyTransaction, signerKeys, mediatorUid]}, with no signer keys or mediator uid. */
    private static byte[] rotation(final byte[] signedTx) {
        return rlpList(rlpString(signedTx), EMPTY_STRING, EMPTY_STRING);
    }

    /** A versioned signed topology transaction with {@code signatures} single-transaction signature entries. */
    private static byte[] signedTx(final int signatures) {
        final Pb signed = new Pb().field(1, TX);
        for (int i = 0; i < signatures; ++i) {
            signed.field(2, sigItem(i));
        }
        return versionedV30(signed.build());
    }

    /**
     * A versioned signed topology transaction with two multi-transaction signatures, of one and two entries, over a
     * combined hash that covers the transaction.
     */
    private static byte[] multiSignedTx() {
        final byte[] txHash = sha256(CantonBytes.concat(be32(CantonTopology.PURPOSE_TOPOLOGY_TRANSACTION), TX));
        final Pb signed = new Pb().field(1, TX);
        int seed = 0;
        for (final int n : new int[] {1, 2}) {
            final Pb multi = new Pb().field(1, multihash(txHash));
            for (int i = 0; i < n; ++i) {
                multi.field(2, sigItem(seed++));
            }
            signed.field(4, multi.build());
        }
        return versionedV30(signed.build());
    }

    /** A {@code Signature{2: signature, 3: fingerprint}} whose fingerprint depends on {@code seed}. */
    private static byte[] sigItem(final int seed) {
        final byte[] namespace = new byte[32];
        namespace[31] = (byte) (seed + 1);
        return new Pb().field(2, new byte[64]).field(3, fp(namespace)).build();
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
