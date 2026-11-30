// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.canton;

import static com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.BUNDLE_FIELDS;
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
 * Counts the mediator-signature entries in Canton proofs from their RLP shape alone, so a caller can price a proof
 * before {@link CantonProofVerifier} checks any signature. This is not part of verification and has no counterpart
 * in the reference implementation: every shape it requires is one the verifier also requires, so a proof it
 * rejects is one the verifier would reject too. Every entry counts, including ones the verifier would skip (unknown
 * fingerprint, member already counted, past the threshold).
 */
public final class CantonSignatureCount {
    private CantonSignatureCount() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * The number of mediator-signature entries in a bundle proof's verdict.
     *
     * @param proofBytes the bundle proof, as passed to {@link CantonProofVerifier#verifyBundle}
     * @return the entry count of the verdict's signature list
     * @throws CantonProofException if the proof or its verdict does not have the bundle shape
     */
    public static int ofBundle(@NonNull final byte[] proofBytes) {
        final List<Slice> fields = CantonRlp.readList(CantonRlp.of(proofBytes));
        if (fields.size() != BUNDLE_FIELDS) {
            throw CantonProofException.invalidPayloadShape("bundle has " + fields.size() + " items");
        }
        return ofVerdict(fields.get(BUNDLE_VERDICT_INDEX));
    }

    /**
     * The number of mediator-signature entries in a config proof's verdict plus, when present, the manifest proof's
     * verdict.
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

    /** The entry count of {@code verdictItem}'s signature list; {@code verdictItem} = RLP {@code [typedContent, signatures]}. */
    private static int ofVerdict(final Slice verdictItem) {
        final List<Slice> verdict = CantonRlp.readList(verdictItem);
        if (verdict.size() != VERDICT_FIELDS) {
            throw CantonProofException.invalidPayloadShape("verdict has " + verdict.size() + " items");
        }
        return CantonRlp.readList(verdict.get(VERDICT_SIGNATURES_INDEX)).size();
    }
}
