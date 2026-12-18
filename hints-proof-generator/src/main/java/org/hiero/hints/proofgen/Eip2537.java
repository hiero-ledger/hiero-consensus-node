// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import com.hedera.cryptography.hints.HintsLibraryBridge;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Re-encodes a hinTS verification key and signature field by field for the EIP-2537 precompiles. A G1 point has
 * 128 bytes, a G2 point has 256 bytes, and a scalar has 32 bytes, big-endian.
 *
 * <p>The input is the arkworks uncompressed form: points in the zcash layout with Fp2 as {@code c1 || c0}, and
 * little-endian scalars.
 */
final class Eip2537 {
    private static final HintsLibraryBridge HINTS = HintsLibraryBridge.getInstance();

    /** The modulus of the BLS12-381 base field. */
    private static final BigInteger P = new BigInteger(
            "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0f6b0f6241eabfffeb153ffffb9feffffffffaaab", 16);

    private static final String HASH_TO_G2_DST = "BLS_SIG_BLS12381G2_XMD:SHA-256_SSWU_RO_POP_";

    private static final int FP_LENGTH = 48;
    private static final int PADDED_FP_LENGTH = 64;
    private static final int FR_LENGTH = 32;
    private static final int G1_LENGTH = 2 * FP_LENGTH;
    private static final int G2_LENGTH = 4 * FP_LENGTH;

    private static final int COMPRESSED_FLAG = 0x80;
    private static final int INFINITY_FLAG = 0x40;
    private static final int LARGEST_Y_FLAG = 0x20;
    private static final int FLAGS_MASK = 0x1f;

    private enum Kind {
        U64,
        FR,
        G1,
        G2
    }

    private record Field(String name, Kind kind) {}

    private static final Field[] VERIFICATION_KEY_LAYOUT = {
        new Field("n", Kind.U64),
        new Field("totalWeight", Kind.FR),
        new Field("g0", Kind.G1),
        new Field("h0", Kind.G2),
        new Field("h1", Kind.G2),
        new Field("lNMinus1Com", Kind.G1),
        new Field("wCom", Kind.G1),
        new Field("skCom", Kind.G2),
        new Field("zCom", Kind.G2),
    };

    private static final Field[] SIGNATURE_LAYOUT = {
        new Field("aggPk", Kind.G1),
        new Field("aggWeight", Kind.FR),
        new Field("aggSig", Kind.G2),
        new Field("bCom", Kind.G1),
        new Field("qxCom", Kind.G1),
        new Field("qxTauCom", Kind.G1),
        new Field("qzCom", Kind.G1),
        new Field("parsumCom", Kind.G1),
        new Field("qMrgCom", Kind.G1),
        new Field("openingR", Kind.G1),
        new Field("openingRDivOmega", Kind.G1),
        new Field("parsumR", Kind.FR),
        new Field("parsumRDivOmega", Kind.FR),
        new Field("wR", Kind.FR),
        new Field("bR", Kind.FR),
        new Field("qMrgR", Kind.FR),
    };

    private Eip2537() {}

    /**
     * @param message the signed bytes
     * @param verificationKey the hinTS verification key
     * @param signature the aggregate hinTS signature
     * @return the {@code evm} object of a fixture, in field order
     */
    static Map<String, Object> export(final byte[] message, final byte[] verificationKey, final byte[] signature) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", "0x" + Hex.hex(message));
        out.put("thresholdNumerator", 1);
        out.put("thresholdDenominator", 2);
        out.put("hashToG2Dst", HASH_TO_G2_DST);
        out.put("vk", decode(verificationKey, VERIFICATION_KEY_LAYOUT));
        out.put("sig", decode(signature, SIGNATURE_LAYOUT));
        return out;
    }

    private static Map<String, Object> decode(final byte[] blob, final Field[] layout) {
        final Map<String, Object> out = new LinkedHashMap<>();
        int at = 0;
        for (final Field field : layout) {
            switch (field.kind()) {
                case U64 -> {
                    long value = 0;
                    for (int i = Long.BYTES - 1; i >= 0; i--) {
                        value = (value << 8) | (blob[at + i] & 0xff);
                    }
                    out.put(field.name(), value);
                    at += Long.BYTES;
                }
                case FR -> {
                    out.put(field.name(), "0x" + Hex.hex(reverse(Arrays.copyOfRange(blob, at, at + FR_LENGTH))));
                    at += FR_LENGTH;
                }
                case G1 -> {
                    out.put(field.name(), "0x" + Hex.hex(g1(Arrays.copyOfRange(blob, at, at + G1_LENGTH))));
                    at += G1_LENGTH;
                }
                case G2 -> {
                    out.put(field.name(), "0x" + Hex.hex(g2(Arrays.copyOfRange(blob, at, at + G2_LENGTH))));
                    at += G2_LENGTH;
                }
            }
        }
        Hints.check(
                at == blob.length,
                "The field layout reads " + at + " bytes, but the input has " + blob.length + " bytes");
        return out;
    }

    /**
     * @param zcash an uncompressed G1 point, {@code x || y}
     * @return the 128-byte EIP-2537 form. For a point that is not infinity, the method also compares it with the
     *     result of the hinTS library.
     */
    static byte[] g1(final byte[] zcash) {
        if ((zcash[0] & INFINITY_FLAG) != 0) {
            return new byte[2 * PADDED_FP_LENGTH];
        }
        final byte[] x = fp(zcash, 0);
        final byte[] y = fp(zcash, FP_LENGTH);
        final byte[] out = concat(pad(x), pad(y));
        final byte[] compressed = x.clone();
        compressed[0] |= (byte) (COMPRESSED_FLAG | (largest(y) ? LARGEST_Y_FLAG : 0));
        Hints.check(
                Arrays.equals(out, HINTS.decompressG1ToEip2537(compressed)),
                "The G1 re-encoding differs from the hinTS library result");
        return out;
    }

    /**
     * @param zcash an uncompressed G2 point, {@code x.c1 || x.c0 || y.c1 || y.c0}
     * @return the 256-byte EIP-2537 form. For a point that is not infinity, the method also compares it with the
     *     result of the hinTS library.
     */
    static byte[] g2(final byte[] zcash) {
        if ((zcash[0] & INFINITY_FLAG) != 0) {
            return new byte[4 * PADDED_FP_LENGTH];
        }
        final byte[] xc1 = fp(zcash, 0);
        final byte[] xc0 = fp(zcash, FP_LENGTH);
        final byte[] yc1 = fp(zcash, 2 * FP_LENGTH);
        final byte[] yc0 = fp(zcash, 3 * FP_LENGTH);
        final byte[] out = concat(concat(pad(xc0), pad(xc1)), concat(pad(yc0), pad(yc1)));
        final boolean largest = new BigInteger(1, yc1).signum() != 0 ? largest(yc1) : largest(yc0);
        final byte[] compressed = concat(xc1, xc0);
        compressed[0] |= (byte) (COMPRESSED_FLAG | (largest ? LARGEST_Y_FLAG : 0));
        Hints.check(
                Arrays.equals(out, HINTS.decompressG2ToEip2537(compressed)),
                "The G2 re-encoding differs from the hinTS library result");
        return out;
    }

    /** Reads one base-field element. The first element of a point carries the flag bits, which this clears. */
    private static byte[] fp(final byte[] bytes, final int at) {
        final byte[] out = Arrays.copyOfRange(bytes, at, at + FP_LENGTH);
        if (at == 0) {
            out[0] &= FLAGS_MASK;
        }
        return out;
    }

    private static boolean largest(final byte[] y) {
        final BigInteger value = new BigInteger(1, y);
        return value.compareTo(P.subtract(value)) > 0;
    }

    private static byte[] pad(final byte[] fp) {
        final byte[] out = new byte[PADDED_FP_LENGTH];
        System.arraycopy(fp, 0, out, PADDED_FP_LENGTH - FP_LENGTH, FP_LENGTH);
        return out;
    }

    private static byte[] reverse(final byte[] bytes) {
        final byte[] out = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            out[i] = bytes[bytes.length - 1 - i];
        }
        return out;
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        final byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
