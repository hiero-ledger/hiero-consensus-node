// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks;

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.CompletableFuture.completedFuture;

import com.hedera.hapi.node.state.history.ChainOfTrustProof;
import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.CompletableFuture;

/**
 * Provides the ability to asynchronously sign a block hash.
 */
public interface BlockHashSigner {
    /**
     * The type of block hash signature being requested.
     */
    enum Request {
        /**
         * A succinct signature over the block hash.
         */
        SUCCINCT_SIGNATURE,
        /**
         * A list of partial signatures over the block hash.
         */
        LIST_OF_PARTIAL_SIGNATURES
    }

    /**
     * The result of attempting to sign a block hash.
     * @param verificationKey if not null, the verification key being used for the attempt
     * @param chainOfTrustProof if not null, the chain of trust proof for the verification key being used
     * @param signatureFuture a future that resolves to the signature
     * @param submissionFuture a future that resolves when the node has submitted its partial signature
     * @param constructionId the captured hinTS generation, or zero for a signer without one
     */
    record Attempt(
            @Nullable Bytes verificationKey,
            @Nullable ChainOfTrustProof chainOfTrustProof,
            CompletableFuture<Bytes> signatureFuture,
            CompletableFuture<Void> submissionFuture,
            long constructionId) {
        public Attempt(
                @Nullable final Bytes verificationKey,
                @Nullable final ChainOfTrustProof chainOfTrustProof,
                @NonNull final CompletableFuture<Bytes> signatureFuture,
                @NonNull final CompletableFuture<Void> submissionFuture) {
            this(verificationKey, chainOfTrustProof, signatureFuture, submissionFuture, 0);
        }

        public Attempt(
                @Nullable final Bytes verificationKey,
                @Nullable final ChainOfTrustProof chainOfTrustProof,
                @NonNull final CompletableFuture<Bytes> signatureFuture) {
            this(verificationKey, chainOfTrustProof, signatureFuture, completedFuture(null));
        }

        public Attempt {
            requireNonNull(signatureFuture);
            requireNonNull(submissionFuture);
        }
    }

    /**
     * Why a signer must stop holding back block signatures that are already available, for example while it waits
     * for a preferred set of signers.
     */
    enum HoldRelease {
        /**
         * Only block signatures keep this node from quiescing; holds resume when the next block starts.
         */
        QUIESCENCE,
        /**
         * Block proofs are falling behind; holds resume only after a sustained recovery.
         */
        PROOF_BACKLOG,
        /**
         * The freeze round is waiting for its block proofs; nothing is held again.
         */
        FREEZE
    }

    /**
     * Whether the signer is ready.
     */
    boolean isReady();

    /**
     * Releases every block signature this signer is holding back although it is available, and holds back no
     * signature while the given reason applies. Never blocks, and never cancels a signing attempt.
     *
     * @param reason why held signatures must be released
     */
    default void releaseHeldSignatures(@NonNull final HoldRelease reason) {}

    /**
     * Notifies the signer that a new block has started.
     *
     * @param blockNumber the block number being started
     */
    default void onBlockStarted(final long blockNumber) {}

    /**
     * Offers a directly signed block as an adoption witness for its captured signing generation.
     * Implementations may submit a consensus transaction; this callback must not mutate consensus state.
     */
    void publishKeyWitness(@NonNull Bytes verificationKey, @NonNull HintsKeyWitness witness);

    /**
     * Returns an attempt to sign the given block hash.
     * @param blockHash the block hash
     * @param request the type of signature being requested
     * @return the signing attempt
     */
    Attempt sign(@NonNull Bytes blockHash, @NonNull Request request);
}
