// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.ethereum;

import static java.lang.Byte.toUnsignedInt;

import com.esaulpaugh.headlong.rlp.RLPDecoder;
import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.esaulpaugh.headlong.rlp.RLPItem;
import com.esaulpaugh.headlong.rlp.RLPList;
import com.esaulpaugh.headlong.util.Integers;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;

public record EthTxData(
        byte[] rawTx,
        EthTransactionType type,
        byte[] chainId,
        long nonce,
        byte[] gasPrice,
        byte[] maxPriorityGas,
        byte[] maxGas,
        long gasLimit,
        byte[] to,
        BigInteger value, // weibar, always positive - note that high-bit might be ON in RLP encoding: still positive
        byte[] callData,
        byte[] accessList,
        Object[] accessListAsRlp,
        byte[] authorizationList,
        Object[] authorizationListAsRlp,
        int recId, // "recovery id" part of a v,r,s ECDSA signature - range 0..1
        byte[] v, // actual `v` value, incoming, recovery id (`yParity` above) (possibly) encoded with chain id
        byte[] r,
        byte[] s) {

    private static final int EVM_ADDRESS_LENGTH = 20;
    private static final int ELEMENTS_IN_ACCESS_LIST_ITEM = 2;
    private static final int ELEMENTS_IN_AUTHORIZATION_LIST_ITEM = 6;

    // Enforce the parser invariant at the type level: chainId is always a byte[] (possibly empty),
    // never null. matchesChainId() and downstream callers can rely on this without re-guarding.
    public EthTxData {
        Objects.requireNonNull(chainId, "chainId");
    }

    /**
     * A "wiebar" is 10⁻¹⁸ of an hbar.  The relationship is weibar : hbar as wei : ether.  Ethereum
     * transactions come in with transfer amounts in units of weibar.  Elsewhere in Hedera we use
     * units of tinybar (10⁻⁸ of an hbar), and here is the conversion factor:
     */
    public static final BigInteger WEIBARS_IN_A_TINYBAR = BigInteger.valueOf(10_000_000_000L);

    // Copy of constants from besu-native, remove when next besu-native publishes
    static final int SECP256K1_FLAGS_TYPE_COMPRESSION = 1 << 1;
    static final int SECP256K1_FLAGS_BIT_COMPRESSION = 1 << 8;
    static final int SECP256K1_EC_COMPRESSED = (SECP256K1_FLAGS_TYPE_COMPRESSION | SECP256K1_FLAGS_BIT_COMPRESSION);

    // EIP155 note support for v = 27|28 cases in unprotected transaction cases
    static final long LEGACY_V_BYTE_SIGNATURE_0 = 27L;
    static final long LEGACY_V_BYTE_SIGNATURE_1 = 28L;

    // The specific transaction bytes that are used to deploy the Deterministic Deployer contract
    // see -  https://github.com/Arachnid/deterministic-deployment-proxy?tab=readme-ov-file#deployment-transaction
    public static final byte[] DETERMINISTIC_DEPLOYER_TRANSACTION = HexFormat.of()
            .parseHex(
                    "f8a58085174876e800830186a08080b853604580600e600039806000f350fe7fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffe03601600081602082378035828234f58015156039578182fd5b8082525050506014600cf31ba02222222222222222222222222222222222222222222222222222222222222222a02222222222222222222222222222222222222222222222222222222222222222");

    public static EthTxData populateEthTxData(final byte[] data) {
        try {
            final var decoder = RLPDecoder.RLP_STRICT.sequenceIterator(data);
            final var firstItem = decoder.next();

            // A legacy transaction is a bare RLP list, so it is its own envelope.
            if (firstItem.isList()) {
                return consumesAllOf(firstItem, data) ? populateLegacyEthTxData(firstItem, data) : null;
            }

            // A typed transaction (EIP-2718) is a one-byte type tag followed by its payload list, so there the
            // envelope is the second item. Unsupported types fall through to `null` below; decoding their
            // payload first is wasted work on an already-rejected input, but it keeps the check in one place,
            // and a malformed payload only raises `IllegalArgumentException`, which this method already maps
            // to `null`.
            final var type = asByte(firstItem);
            final var envelope = decoder.next();
            if (!consumesAllOf(envelope, data)) {
                return null;
            }

            return switch (type) {
                case 1 -> populateEip2390EthTxData(envelope, data);
                case 2 -> populateEip1559EthTxData(envelope, data);
                case 3 -> null; // We don't currently support Cancun "blob" transactions
                case 4 -> populateEip7702EthTxData(envelope, data);
                default -> null;
            };

        } catch (final IllegalArgumentException | NoSuchElementException e) {
            return null;
        }
    }

    public static int getTransactionType(byte[] data) {
        try {
            var decoder = RLPDecoder.RLP_STRICT.sequenceIterator(data);
            var rlpItem = decoder.next();
            if (rlpItem.isList()) {
                return 0;
            }

            return toUnsignedInt(asByte(rlpItem));
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return -1;
        }
    }

    /// Returns an unsigned byte[] representation of a BigInteger, dropping the leading zero byte
    /// if present. Adopted from org.bouncycastle.util.BigIntegers.asUnsignedByteArray().
    public static byte[] asUnsignedByteArray(final BigInteger value) {
        final byte[] bytes = value.toByteArray();

        if (bytes[0] == 0 && bytes.length != 1) {
            final byte[] tmp = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, tmp, 0, tmp.length);
            return tmp;
        }

        return bytes;
    }

    public EthTxData replaceCallData(final byte[] newCallData) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                to,
                value,
                newCallData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                r,
                s);
    }

    public EthTxData replaceGasLimit(final long newGasLimit) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                newGasLimit,
                to,
                value,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                r,
                s);
    }

    @VisibleForTesting
    EthTxData replaceValue(@NonNull final BigInteger replacementValue) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                to,
                replacementValue,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                r,
                s);
    }

    // For more information on "recovery id" see
    // https://coinsbench.com/understanding-digital-signatures-the-role-of-v-r-s-in-cryptographic-security-and-signature-b9d2b89bbc0c

    // For more information on encoding `v` see EIP-155 - https://eips.ethereum.org/EIPS/eip-155

    public byte[] encodeTx() {
        return switch (type) {
            case LEGACY_ETHEREUM ->
                RLPEncoder.list(
                        Integers.toBytes(nonce),
                        gasPrice,
                        Integers.toBytes(gasLimit),
                        to,
                        Integers.toBytesUnsigned(value),
                        callData,
                        v,
                        r,
                        s);
            case EIP2930 ->
                RLPEncoder.sequence(
                        Integers.toBytes(0x01),
                        List.of(
                                chainId,
                                Integers.toBytes(nonce),
                                gasPrice,
                                Integers.toBytes(gasLimit),
                                to,
                                Integers.toBytesUnsigned(value),
                                callData,
                                accessListAsRlp() != null ? accessListAsRlp() : new Object[0],
                                Integers.toBytes(recId),
                                r,
                                s));
            case EIP1559 ->
                RLPEncoder.sequence(
                        Integers.toBytes(0x02),
                        List.of(
                                chainId,
                                Integers.toBytes(nonce),
                                maxPriorityGas,
                                maxGas,
                                Integers.toBytes(gasLimit),
                                to,
                                Integers.toBytesUnsigned(value),
                                callData,
                                accessListAsRlp() != null ? accessListAsRlp() : new Object[0],
                                Integers.toBytes(recId),
                                r,
                                s));
            case EIP7702 ->
                RLPEncoder.sequence(
                        Integers.toBytes(0x04),
                        List.of(
                                chainId,
                                Integers.toBytes(nonce),
                                maxPriorityGas,
                                maxGas,
                                Integers.toBytes(gasLimit),
                                to,
                                Integers.toBytesUnsigned(value),
                                callData,
                                accessListAsRlp() != null ? accessListAsRlp() : new Object[0],
                                authorizationListAsRlp() != null ? authorizationListAsRlp() : new Object[0],
                                Integers.toBytes(recId),
                                r,
                                s));
        };
    }

    /**
     * Returns the value of this transaction in tinybars, capped at {@code Long.MAX_VALUE} exactly as
     * {@link #effectiveTinybarValue()} is, so that a value beyond the range of a {@code long} cannot overflow.
     *
     * @return the value in tinybars
     */
    public long getAmount() {
        return effectiveTinybarValue();
    }

    public BigInteger getMaxGasAsBigInteger(final long tinybarGasPrice) {
        long multiple = 1L;
        if (type == EthTransactionType.LEGACY_ETHEREUM && Arrays.equals(rawTx, DETERMINISTIC_DEPLOYER_TRANSACTION)) {
            multiple = tinybarGasPrice;
        }
        return switch (type) {
            case LEGACY_ETHEREUM -> new BigInteger(1, gasPrice).multiply(BigInteger.valueOf(multiple));
            case EIP2930 -> new BigInteger(1, gasPrice);
            case EIP1559, EIP7702 -> new BigInteger(1, maxGas);
        };
    }

    /**
     * Returns the effective offered gas price for this transaction, defined as the minimum of the
     * nominal offered gas price in tinybars and {@code (Long.MAX_VALUE / gasLimit)}.
     *
     * <p>Clearly the latter value would always be un-payable, since the transaction would cost more
     * than the entire hbar supply. We just do this to avoid integral overflow.
     *
     * <p>The offered price in the transaction itself is in weibars, and is converted to tinybars here.
     *
     * @param tinybarGasPrice the current network gas price in tinybars (only used to scale the offered price of the
     * deterministic deployer transaction)
     * @return the effective offered gas price in tinybars
     */
    public long effectiveOfferedGasPriceInTinybars(final long tinybarGasPrice) {
        return BigInteger.valueOf(Long.MAX_VALUE)
                .min(getMaxGasAsBigInteger(tinybarGasPrice).divide(WEIBARS_IN_A_TINYBAR))
                .longValueExact();
    }

    /**
     * Returns the effective tinybar value of this transaction, defined as the minimum of the nominal
     * value in tinybars and {@code Long.MAX_VALUE}.
     *
     * <p>Clearly the latter value would always be un-payable, since the transaction would send more
     * than the entire hbar supply. We just do this to avoid integral overflow.
     *
     * @return the effective tinybar value
     */
    public long effectiveTinybarValue() {
        return BigInteger.valueOf(Long.MAX_VALUE)
                .min(value.divide(WEIBARS_IN_A_TINYBAR))
                .longValueExact();
    }

    public byte[] getEthereumHash() {
        return MiscCryptoUtils.keccak256DigestOf(rawTx == null ? encodeTx() : rawTx);
    }

    public enum EthTransactionType {
        LEGACY_ETHEREUM,
        EIP2930,
        EIP1559,
        EIP7702
    }

    @Override
    public boolean equals(final Object other) {
        if (this == other) return true;
        if (other == null || getClass() != other.getClass()) return false;

        final EthTxData ethTxData = (EthTxData) other;

        return (nonce == ethTxData.nonce)
                && (gasLimit == ethTxData.gasLimit)
                && (recId == ethTxData.recId)
                && (Arrays.equals(rawTx, ethTxData.rawTx))
                && (type == ethTxData.type)
                && (Arrays.equals(chainId, ethTxData.chainId))
                && (Arrays.equals(gasPrice, ethTxData.gasPrice))
                && (Arrays.equals(maxPriorityGas, ethTxData.maxPriorityGas))
                && (Arrays.equals(maxGas, ethTxData.maxGas))
                && (Arrays.equals(to, ethTxData.to))
                && (Objects.equals(value, ethTxData.value))
                && (Arrays.equals(callData, ethTxData.callData))
                && (Arrays.equals(accessList, ethTxData.accessList))
                && (Arrays.deepEquals(accessListAsRlp, ethTxData.accessListAsRlp))
                && (Arrays.equals(authorizationList, ethTxData.authorizationList))
                && (Arrays.equals(v, ethTxData.v))
                && (Arrays.equals(r, ethTxData.r))
                && (Arrays.equals(s, ethTxData.s));
    }

    @Override
    public int hashCode() {
        int result = Arrays.hashCode(rawTx);
        result = 31 * result + (type != null ? type.hashCode() : 0);
        result = 31 * result + Arrays.hashCode(chainId);
        result = 31 * result + Long.hashCode(nonce);
        result = 31 * result + Arrays.hashCode(gasPrice);
        result = 31 * result + Arrays.hashCode(maxPriorityGas);
        result = 31 * result + Arrays.hashCode(maxGas);
        result = 31 * result + Long.hashCode(gasLimit);
        result = 31 * result + Arrays.hashCode(to);
        result = 31 * result + (value != null ? value.hashCode() : 0);
        result = 31 * result + Arrays.hashCode(callData);
        result = 31 * result + Arrays.hashCode(accessList);
        result = 31 * result + Arrays.hashCode(authorizationList);
        // 'accessListAsRlp' and 'authorizationListAsRlp' are not considered when calculating the hash,
        // as it is simply a different representation of the same dataset.
        result = 31 * result + recId;
        result = 31 * result + Arrays.hashCode(v);
        result = 31 * result + Arrays.hashCode(r);
        result = 31 * result + Arrays.hashCode(s);
        return result;
    }

    @NonNull
    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                .add("rawTx", rawTx == null ? null : HexFormat.of().formatHex(rawTx))
                .add("type", type)
                .add("chainId", chainId == null ? null : HexFormat.of().formatHex(chainId))
                .add("nonce", nonce)
                .add("gasPrice", gasPrice == null ? null : HexFormat.of().formatHex(gasPrice))
                .add(
                        "maxPriorityGas",
                        maxPriorityGas == null ? null : HexFormat.of().formatHex(maxPriorityGas))
                .add("maxGas", maxGas == null ? null : HexFormat.of().formatHex(maxGas))
                .add("gasLimit", gasLimit)
                .add("to", to == null ? null : HexFormat.of().formatHex(to))
                .add("value", value)
                .add("callData", HexFormat.of().formatHex(callData))
                .add("accessList", accessList == null ? null : HexFormat.of().formatHex(accessList))
                .add(
                        "authorizationList",
                        authorizationList == null ? null : HexFormat.of().formatHex(authorizationList))
                .add("yParity", recId)
                .add("v", v == null ? null : HexFormat.of().formatHex(v))
                .add("r", HexFormat.of().formatHex(r))
                .add("s", HexFormat.of().formatHex(s))
                .toString();
    }

    public boolean hasCallData() {
        return callData != null && callData.length > 0;
    }

    public boolean hasToAddress() {
        return to != null && to.length > 0;
    }

    public boolean matchesChainId(final byte[] hederaChainId) {
        // first check handles the unprotected ethereum transactions
        // before EIP155 - source: https://eips.ethereum.org/EIPS/eip-155
        return chainId.length == 0 || Arrays.compare(chainId, hederaChainId) == 0;
    }

    @VisibleForTesting
    public EthTxData replaceTo(final byte[] newTo) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                newTo,
                value,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                r,
                s);
    }

    @VisibleForTesting
    public EthTxData replaceRecId(final int newRecId) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                to,
                value,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                newRecId,
                v,
                r,
                s);
    }

    @VisibleForTesting
    public EthTxData replaceR(final byte[] newR) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                to,
                value,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                newR,
                s);
    }

    @VisibleForTesting
    public EthTxData replaceS(final byte[] newS) {
        return new EthTxData(
                null,
                type,
                chainId,
                nonce,
                gasPrice,
                maxPriorityGas,
                maxGas,
                gasLimit,
                to,
                value,
                callData,
                accessList,
                accessListAsRlp,
                authorizationList,
                authorizationListAsRlp,
                recId,
                v,
                r,
                newS);
    }

    /**
     * Parse <a href="https://eips.ethereum.org/EIPS/eip-2930">EIP-2930</a> Access Lists from its RLP bytes.
     *
     * @return Parsed access lists. It is @NonNull even if HederaEvmTransaction.accessLists are @Nullable,
     * because we do not want to deal with nulls elsewhere
     * @throws IllegalArgumentException if RLP item of the Access list is not a list
     * @throws IllegalArgumentException if RLP list of the Access list does not contain expected number of elements
     * @throws IllegalArgumentException if RLP item of the Access list address is not 20 bytes length
     * @throws IllegalArgumentException if RLP item of the Access list storage keys is not a list
     * @throws IllegalArgumentException if RLP item of the Access list storage key is not 32 bytes length
     */
    @NonNull
    public List<AccessListItem> extractAccessList() throws IllegalArgumentException {
        if (accessList() != null) {
            final List<AccessListItem> accessLists = new ArrayList<>();
            final var decoder = RLPDecoder.RLP_STRICT.sequenceIterator(accessList());
            while (decoder.hasNext()) {
                final var accessListItem = decoder.next();
                if (!accessListItem.isList()) {
                    throw new IllegalArgumentException("Access list item should be a list");
                }
                final var accessListElements = accessListItem.asRLPList().elements();
                if (accessListElements.size() != ELEMENTS_IN_ACCESS_LIST_ITEM) {
                    throw new IllegalArgumentException("Access list item does not contain expected number of elements");
                }
                final var address = accessListElements.getFirst().data();
                if (address.length != EVM_ADDRESS_LENGTH) {
                    throw new IllegalArgumentException("Access list item address is not 20 bytes length");
                }
                final var storageKeysItem = accessListElements.get(1);
                if (!storageKeysItem.isList()) {
                    throw new IllegalArgumentException("Access list storage keys should be a list");
                }
                final var storageKeys = storageKeysItem.asRLPList().elements();
                accessLists.add(new AccessListItem(
                        Bytes.wrap(address),
                        storageKeys.stream()
                                .map(RLPItem::data)
                                // this will throw IllegalArgumentException if bytes.length != 32
                                .map(Bytes32::wrap)
                                .toList()));
            }
            return accessLists;
        } else {
            return List.of();
        }
    }

    /**
     * Parse authorization list for a code delegation <a href="https://eips.ethereum.org/EIPS/eip-7702">EIP-7702</a> transaction.
     *
     * @return Parsed authorization lists. It is @NonNull event if HederaEvmTransaction.codeDelegations are @Nullable,
     * because we do not want to deal with nulls elsewhere
     * @throws IllegalArgumentException if RLP item of the Authorization list is not a list
     * @throws IllegalArgumentException if RLP list does not contain expected number of elements
     * @throws IllegalArgumentException if RLP item of the Authorization list address is not 20 bytes length
     */
    @NonNull
    public List<CodeDelegation> extractCodeDelegations() throws IllegalArgumentException {
        if (authorizationList() != null) {
            final List<CodeDelegation> codeDelegations = new ArrayList<>();
            final var decoder = RLPDecoder.RLP_STRICT.sequenceIterator(authorizationList());
            while (decoder.hasNext()) {
                final var rlpItem = decoder.next();
                if (!rlpItem.isList()) {
                    throw new IllegalArgumentException("Authorization list item should be a list");
                }
                if (rlpItem.asRLPList().elements().size() != ELEMENTS_IN_AUTHORIZATION_LIST_ITEM) {
                    throw new IllegalArgumentException(
                            "Authorization list item does not contain expected number of elements");
                }
                final var elements = rlpItem.asRLPList().elements();
                final var address = elements.get(1).data();
                if (address.length != EVM_ADDRESS_LENGTH) {
                    throw new IllegalArgumentException("Authorization list item address is not 20 bytes length");
                }
                codeDelegations.add(new CodeDelegation(
                        elements.get(0).data(), // chainId)
                        address,
                        asLong(elements.get(2)), // nonce
                        asByte(elements.get(3)), // yParity
                        elements.get(4).data(), // r
                        elements.get(5).data() // s
                        ));
            }
            return codeDelegations;
        } else {
            return List.of();
        }
    }

    /**
     * Returns whether the given envelope item ends exactly at the end of {@code data}, i.e. whether the RLP
     * encoding consumed the whole input as EIP-2718 requires and as {@code ethereum_data} is specified ("the
     * complete transaction data").
     *
     * <p>{@code RLPDecoder.sequenceIterator} is a <em>sequence</em> reader, so anything past the envelope is
     * simply left unread rather than reported: {@code tx || extra} would otherwise parse as {@code tx}, yielding
     * identical fields but a different {@code keccak256(rawTx)} — the value externalized as a record's
     * {@code ethereum_hash}. Requiring full consumption keeps that hash a function of the transaction rather
     * than of how its bytes were framed.
     *
     * <p>This governs only bytes <em>outside</em> the envelope. It is unrelated to trailing bytes <em>inside</em>
     * ABI-encoded {@code callData}, which are part of the signed payload and which HIP-1342 deliberately
     * permits; neither rule generalizes to the other layer.
     *
     * <p>A positional comparison is preferred over {@code decoder.hasNext()}, which reaches the same two
     * outcomes only by way of exception control flow: it returns {@code true} for a well-formed trailing item
     * but throws headlong's {@code ShortInputException} for a malformed one, relying on that being an
     * {@code IllegalArgumentException} for {@link #populateEthTxData} to map it to {@code null}.
     *
     * @param envelope the RLP item parsed from the start of {@code data}
     * @param data the complete candidate transaction bytes
     * @return whether the envelope ends exactly at the end of {@code data}
     */
    private static boolean consumesAllOf(@NonNull final RLPItem envelope, @NonNull final byte[] data) {
        return envelope.endIndex == data.length;
    }

    /**
     * Encodes the transaction data into a EthTxData according to legacy RLP format.
     *
     * @return the encoded transaction data
     */
    private static EthTxData populateLegacyEthTxData(final RLPItem rlpItem, final byte[] rawTx) {
        final List<RLPItem> rlpList = rlpItem.asRLPList().elements();
        if (rlpList.size() != 9) {
            return null;
        }

        final byte[] val = rlpList.get(6).asBytes();
        final BigInteger vBI = new BigInteger(1, val);
        final byte recId = vBI.testBit(0) ? (byte) 0 : 1;
        final byte[] chainId = deriveChainId(vBI);

        return new EthTxData(
                rawTx,
                EthTransactionType.LEGACY_ETHEREUM,
                chainId,
                asLong(rlpList.get(0)), // nonce
                rlpList.get(1).asBytes(), // gasPrice
                null, // maxPriorityGas
                null, // maxGas
                asLong(rlpList.get(2)), // gasLimit
                rlpList.get(3).data(), // to
                rlpList.get(4).asBigInt(), // value
                rlpList.get(5).data(), // callData
                null, // accessList
                null,
                null, // authorizationList
                null,
                recId,
                val,
                rlpList.get(7).data(), // r
                rlpList.get(8).data() // s
                );
    }

    /**
     * Encodes the transaction data into a EthTxData according to EIP 1559 RLP format.
     *
     * @return the encoded transaction data
     */
    private static EthTxData populateEip1559EthTxData(final RLPItem rlpItem, final byte[] rawTx) {
        if (!rlpItem.isList()) {
            return null;
        }

        final List<RLPItem> rlpList = rlpItem.asRLPList().elements();
        if (rlpList.size() != 12) {
            return null;
        }
        // Per EIP-1559 the access list field must always be an RLP list, even when empty
        // (canonically encoded as 0xc0); a byte-string in this position is malformed.
        if (!rlpList.get(8).isList()) {
            return null;
        }

        return new EthTxData(
                rawTx,
                EthTransactionType.EIP1559,
                rlpList.get(0).data(), // chainId
                asLong(rlpList.get(1)), // nonce
                null, // gasPrice
                rlpList.get(2).data(), // maxPriorityGas
                rlpList.get(3).data(), // maxGas
                asLong(rlpList.get(4)), // gasLimit
                rlpList.get(5).data(), // to
                rlpList.get(6).asBigInt(), // value
                rlpList.get(7).data(), // callData
                rlpList.get(8).data(), // accessList
                encodeRlpList(rlpList.get(8).asRLPList()), // accessList as RLPList
                null, // authorizationList
                null,
                asByte(rlpList.get(9)), // yParity
                null, // v
                rlpList.get(10).data(), // r
                rlpList.get(11).data() // s
                );
    }

    /**
     * Decodes the transaction data into a EthTxData according to EIP 2930 RLP format.
     *
     * @return the encoded transaction data
     */
    private static EthTxData populateEip2390EthTxData(final RLPItem rlpItem, final byte[] rawTx) {
        if (!rlpItem.isList()) {
            return null;
        }

        final List<RLPItem> rlpList = rlpItem.asRLPList().elements();
        if (rlpList.size() != 11) {
            return null;
        }
        // Per EIP-2930 the access list field must always be an RLP list, even when empty
        // (canonically encoded as 0xc0); a byte-string in this position is malformed.
        if (!rlpList.get(7).isList()) {
            return null;
        }

        return new EthTxData(
                rawTx,
                EthTransactionType.EIP2930,
                rlpList.get(0).data(), // chainId
                asLong(rlpList.get(1)), // nonce
                rlpList.get(2).data(), // gasPrice
                null, // maxPriorityGas
                null, // maxGas
                asLong(rlpList.get(3)), // gasLimit
                rlpList.get(4).data(), // to
                rlpList.get(5).asBigInt(), // value
                rlpList.get(6).data(), // callData
                rlpList.get(7).data(), // accessList
                encodeRlpList(rlpList.get(7).asRLPList()), // accessList encoded as Object
                null, // authorizationList
                null,
                asByte(rlpList.get(8)), // yParity
                null, // v
                rlpList.get(9).data(), // r
                rlpList.get(10).data() // s
                );
    }

    /**
     * Encodes the transaction data into a EthTxData according to EIP 7702 RLP format.
     *
     * @return the encoded transaction data
     */
    private static EthTxData populateEip7702EthTxData(RLPItem rlpItem, byte[] rawTx) {
        if (!rlpItem.isList()) {
            return null;
        }

        List<RLPItem> rlpList = rlpItem.asRLPList().elements();
        if (rlpList.size() != 13) {
            return null;
        }
        // Per EIP-7702 the access list and authorization list fields must always be RLP lists, even
        // when empty (canonically encoded as 0xc0); a byte-string in either position is malformed.
        if (!rlpList.get(8).isList() || !rlpList.get(9).isList()) {
            return null;
        }

        return new EthTxData(
                rawTx,
                EthTransactionType.EIP7702,
                rlpList.get(0).data(), // chainId
                asLong(rlpList.get(1)), // nonce
                null, // gasPrice
                rlpList.get(2).data(), // maxPriorityGas
                rlpList.get(3).data(), // maxGas
                asLong(rlpList.get(4)), // gasLimit
                rlpList.get(5).data(), // to
                rlpList.get(6).asBigInt(), // value
                rlpList.get(7).data(), // callData
                rlpList.get(8).data(), // accessList
                encodeRlpList(rlpList.get(8).asRLPList()), // accessList as RLPList
                rlpList.get(9).data(),
                encodeRlpList(rlpList.get(9).asRLPList()), // authorizationList - must preserve full RLP encoding
                asByte(rlpList.get(10)), // yParity
                null, // v
                rlpList.get(11).data(), // r
                rlpList.get(12).data() // s
                );
    }

    // before EIP155 the value of v in
    // (unprotected) ethereum transactions is either 27 or 28
    private static boolean isLegacyUnprotectedEtx(@NonNull final long vBI) {
        return vBI == LEGACY_V_BYTE_SIGNATURE_0 || vBI == LEGACY_V_BYTE_SIGNATURE_1;
    }

    // Derives the chain id from the legacy `v` byte per EIP-155 (https://eips.ethereum.org/EIPS/eip-155).
    // Fast path: real-world v (recId + chainId*2 + 35) fits in a signed long; primitive arithmetic avoids
    // two BigInteger allocations (subtract + shiftRight) per ethereum tx parsed. Strict `<` (vs `<=`)
    // keeps v within signed-long range, so longValueExact is provably safe — `<=` would admit values in
    // [2^63, 2^64-1] that fit unsigned-64 but overflow signed-64 and would throw ArithmeticException.
    // The else branch is a defensive fallback for oversized v in malformed RLP.
    private static byte[] deriveChainId(@NonNull final BigInteger vBI) {
        if (vBI.bitLength() < Long.SIZE) {
            final long v = vBI.longValueExact();
            if (isLegacyUnprotectedEtx(v)) {
                return new byte[0];
            }
            // after EIP155 the chain id is equal to CHAIN_ID = (v - {0,1} - 35) / 2.
            // asUnsignedByteArray avoids the leading sign byte BigInteger.toByteArray adds when the
            // top bit is set — see https://github.com/hashgraph/hedera-services/issues/15953
            return EthTxData.asUnsignedByteArray(BigInteger.valueOf((v - 35) >> 1));
        }
        return EthTxData.asUnsignedByteArray(
                vBI.subtract(BigInteger.valueOf(35)).shiftRight(1));
    }

    // `asByte` and `asLong` always return positive values by replacing out of range values with
    // `MAX_VALUE`.  (`RLPItem.asBigInt` cannot return negative values: Negative values cannot be
    // encoded in RLP.)

    private static byte asByte(@NonNull final RLPItem rlpItem) {
        final var v = rlpItem.asBigInt(false);
        if (v.compareTo(BigInteger.ZERO) < 0) throwOutOfRange();
        if (v.compareTo(BigInteger.valueOf(Byte.MAX_VALUE)) > 0) throwOutOfRange();
        return v.byteValueExact();
    }

    private static long asLong(@NonNull final RLPItem rlpItem) {
        final var v = rlpItem.asBigInt(false);
        if (v.compareTo(BigInteger.ZERO) < 0) throwOutOfRange();
        if (v.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) throwOutOfRange();
        return v.longValueExact();
    }

    private static void throwOutOfRange() {
        class OutOfRangeException extends IllegalArgumentException {
            public OutOfRangeException() {
                super("EthTxData has RLPItem out of range");
            }
        }
        throw new OutOfRangeException();
    }

    private static final int MAX_ACCESS_LIST_DEPTH = 2;

    private static Object[] encodeRlpList(final RLPList rlpList) {
        return encodeRlpList(rlpList, 0);
    }

    private static Object[] encodeRlpList(final RLPList rlpList, final int depth) {
        if (depth > MAX_ACCESS_LIST_DEPTH) {
            throw new IllegalArgumentException("RLP access list nested too deeply");
        }
        return rlpList.elements().stream()
                .map(rlpItem -> rlpItem.isList() ? encodeRlpList(rlpItem.asRLPList(), depth + 1) : rlpItem.data())
                .toArray();
    }
}
