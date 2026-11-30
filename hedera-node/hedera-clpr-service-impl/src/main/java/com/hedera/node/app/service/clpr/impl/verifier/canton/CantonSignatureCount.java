// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.canton;

import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.BUNDLE_FIELDS;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.BUNDLE_ROTATIONS_INDEX;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.BUNDLE_VERDICT_INDEX;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.CONFIG_FIELDS;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.CONFIG_VERDICT_INDEX;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.MANIFEST_PROOF_FIELDS;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.MANIFEST_VERDICT_INDEX;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.VERDICT_FIELDS;
import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.VERDICT_SIGNATURES_INDEX;

import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonRlp.Slice;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;

/**
 * Counts the signature entries in Canton proofs from their shape alone, so a caller can price a proof before
 * {@link CantonProofVerifier} checks any signature: the mediator-signature entries of each verdict and, for a
 * bundle, the signature entries of each topology rotation's signed transaction. Counting parses and hashes but
 * verifies no signature. This is not part of verification and has no counterpart in the reference implementation:
 * every shape it requires is one the verifier also requires, so a proof it rejects is one the verifier would reject
 * too. Every entry counts, including ones the verifier would skip (unknown fingerprint, member already counted,
 * past the threshold, a key the rotation does not need).
 *
 * <p>The count bounds the signature verifications. Each mediator-signature entry is verified at most once. A
 * topology signature entry is verified at most once for each signer key, because {@link CantonTopology.Transaction}
 * remembers its checks. A key's fingerprint picks its entry, and a signature that does not verify ends verification.
 * So the topology verifications are at most the topology entries plus the one that fails, as long as no two keys
 * that share a fingerprint both verify the same entry. Every key a rotation brings in has its fingerprint derived
 * from its bytes, so for those keys that would take a SHA-256 collision. Keys in the anchor's starting owner set are
 * taken as the trusted config gave them.
 */
public final class CantonSignatureCount {
    private CantonSignatureCount() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * The number of mediator-signature entries in a bundle proof's verdict plus the number of topology signature
     * entries in its rotations (bundle field 4): for each rotation, the signatures of its signed topology transaction
     * that {@link CantonTopology#readTransaction} keeps, the ones {@link CantonTopologyVerifier#applyRotations} may
     * verify. Empty rotations add nothing.
     *
     * @param proofBytes the bundle proof, as passed to {@link CantonProofVerifier#verifyBundle}
     * @return the entry count of the verdict's signature list plus the rotations' topology signature entries
     * @throws CantonProofException if the proof, its verdict or its rotations do not have the bundle shape
     */
    public static int ofBundle(@NonNull final byte[] proofBytes) {
        final List<Slice> fields = CantonRlp.readList(CantonRlp.of(proofBytes));
        if (fields.size() != BUNDLE_FIELDS) {
            throw CantonProofException.invalidPayloadShape("bundle has " + fields.size() + " items");
        }
        return ofVerdict(fields.get(BUNDLE_VERDICT_INDEX)) + ofRotations(fields.get(BUNDLE_ROTATIONS_INDEX));
    }

    /**
     * The number of mediator-signature entries in a config proof's verdict plus, when present, the manifest proof's
     * verdict. A config proof carries no topology rotations: its descriptor's authorization items must be empty.
     *
     * @param configProofBytes the config proof, as passed to {@link CantonProofVerifier#verifyConfig}
     * @param endpointManifestProofBytes empty, or the manifest proof
     * @return the total entry count of the verdicts' signature lists
     * @throws CantonProofException if a proof or its verdict does not have the expected shape
     */
    public static int ofConfig(
            @NonNull final byte[] configProofBytes, @NonNull final byte[] endpointManifestProofBytes) {
        final List<Slice> fields = CantonRlp.readList(CantonRlp.of(configProofBytes));
        if (fields.size() != CONFIG_FIELDS) {
            throw CantonProofException.invalidPayloadShape("config proof has " + fields.size() + " items");
        }
        int count = ofVerdict(fields.get(CONFIG_VERDICT_INDEX));
        if (endpointManifestProofBytes.length != 0) {
            final List<Slice> f = CantonRlp.readList(CantonRlp.of(endpointManifestProofBytes));
            if (f.size() != MANIFEST_PROOF_FIELDS) {
                throw CantonProofException.invalidPayloadShape("manifest proof has " + f.size() + " items");
            }
            count += ofVerdict(f.get(MANIFEST_VERDICT_INDEX));
        }
        return count;
    }

    /**
     * The topology signature entries of {@code rotations}, bundle field 4: none when it is empty ({@code 0x80} or
     * {@code 0xc0}, as {@link CantonVerdictVerifier#verifyBundleVerdict} tests it), else the entries of each
     * rotation's signed topology transaction, as {@link CantonTopology#readTransaction} keeps them. The shape checks
     * are the ones {@link CantonTopologyVerifier#applyRotations} makes; no signature is checked.
     */
    private static int ofRotations(final Slice rotations) {
        if (CantonRlp.isEmpty(rotations)) {
            return 0;
        }
        final List<Slice> r = CantonTopologyVerifier.rotationsFields(rotations);
        int count = 0;
        for (final Slice item : CantonTopologyVerifier.rotationItems(r.get(1))) {
            final List<Slice> rotation = CantonTopologyVerifier.rotationFields(item);
            count += CantonTopology.readTransaction(CantonRlp.readBytes(rotation.getFirst()))
                    .signatures()
                    .size();
        }
        return count;
    }

    /** The entry count of {@code verdictItem}'s signature list; {@code verdictItem} = RLP {@code [typedContent, signatures]}. */
    private static int ofVerdict(final Slice verdictItem) {
        final List<Slice> verdict = CantonRlp.readList(verdictItem);
        if (verdict.size() != VERDICT_FIELDS) {
            throw CantonProofException.invalidPayloadShape("verdict has " + verdict.size() + " items");
        }
        return CantonRlp.readList(verdict.get(VERDICT_SIGNATURES_INDEX)).size();
    }
}
