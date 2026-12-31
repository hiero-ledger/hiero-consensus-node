// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.ethereum;

import static com.hedera.node.app.hapi.utils.ethereum.EthTxSigs.extractAuthoritySignature;
import static java.util.Objects.requireNonNull;

import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.google.common.base.MoreObjects;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.apache.tuweni.bytes.Bytes;

/**
 * Represents one item in an authorization list for a code delegation (EIP-7702) transaction.
 */
public record CodeDelegation(byte[] chainId, byte[] address, long nonce, int yParity, byte[] r, byte[] s) {

    public static final Bytes MAGIC = Bytes.fromHexString("05");

    public Optional<EthTxSigs> computeAuthority() {
        return extractAuthoritySignature(this);
    }

    @SuppressWarnings("java:S6207")
    public CodeDelegation {
        requireNonNull(chainId);
        requireNonNull(address);
        requireNonNull(r);
        requireNonNull(s);
    }

    /** Returned by {@link #getChainId()} for a chain id too large to be the id of any chain this node runs on. */
    public static final long UNREPRESENTABLE_CHAIN_ID = -1L;

    /**
     * Returns the chain id this delegation was signed for. A chain id that does not fit in a positive {@code long}
     * cannot be the id of the chain this node runs on, so it is returned as {@link #UNREPRESENTABLE_CHAIN_ID} instead
     * of being truncated to its low 64 bits (which could turn it into this chain's id, or into 0, the id that matches
     * every chain).
     *
     * @return the chain id, or {@link #UNREPRESENTABLE_CHAIN_ID} if it does not fit in a positive {@code long}
     */
    public long getChainId() {
        final var value = new BigInteger(1, chainId);
        return value.bitLength() < Long.SIZE ? value.longValue() : UNREPRESENTABLE_CHAIN_ID;
    }

    /*
     * Calculates the signable message for this code delegation.
     *
     */
    public byte[] calculateSignableMessage() {
        // Use Bytes.minimalBytes for canonical RLP encoding (nonce=0 -> empty byte array, not 8 zeros).  Truncate
        // leading zeros.
        // Use RLPEncoder.list() to wrap in a proper RLP list (not sequence which just concatenates)
        final var nonceBytes = Bytes.minimalBytes(nonce).toArray();
        final var rlpEncoded = RLPEncoder.list(chainId, address, nonceBytes);
        return Bytes.concatenate(MAGIC, Bytes.wrap(rlpEncoded)).toArray();
    }

    public BigInteger getS() {
        return Bytes.wrap(s).toUnsignedBigInteger();
    }

    public BigInteger getR() {
        return Bytes.wrap(r).toUnsignedBigInteger();
    }

    public int getYParity() {
        return yParity;
    }

    @Override
    public boolean equals(final Object other) {
        if (this == other) return true;
        if (other == null || getClass() != other.getClass()) return false;

        final CodeDelegation ethTxData = (CodeDelegation) other;

        return (nonce == ethTxData.nonce)
                && (Arrays.equals(address, ethTxData.address))
                && (Arrays.equals(chainId, ethTxData.chainId))
                && (yParity == ethTxData.yParity)
                && (Arrays.equals(r, ethTxData.r))
                && (Arrays.equals(s, ethTxData.s));
    }

    @Override
    public int hashCode() {
        int result = Arrays.hashCode(chainId);
        result = 31 * result + Arrays.hashCode(address);
        result = 31 * result + Long.hashCode(nonce);
        result = 31 * result + yParity;
        result = 31 * result + Arrays.hashCode(r);
        result = 31 * result + Arrays.hashCode(s);
        return result;
    }

    @Override
    @NonNull
    public String toString() {
        return MoreObjects.toStringHelper(this)
                .add("chainId", chainId == null ? null : HexFormat.of().formatHex(chainId))
                .add("address", address == null ? null : HexFormat.of().formatHex(address))
                .add("nonce", nonce)
                .add("yParity", yParity)
                .add("r", HexFormat.of().formatHex(r))
                .add("s", HexFormat.of().formatHex(s))
                .toString();
    }
}
