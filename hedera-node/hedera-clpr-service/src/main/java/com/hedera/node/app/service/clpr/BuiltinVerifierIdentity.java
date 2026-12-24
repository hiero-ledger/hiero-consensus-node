// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr;

import static com.hedera.node.app.hapi.utils.CommonUtils.asEvmAddress;
import static com.hedera.node.app.hapi.utils.MiscCryptoUtils.keccak256DigestOf;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_SERVICE_ACCOUNT_NUM;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.ContractID;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;
import java.util.Optional;

/**
 * The built-in verifiers CLPR supports: system contracts compiled into the node at a fixed address, with no on-ledger
 * account. This is the only list of them; the EVM registers each one's system contract at its {@link #evmAddress()}.
 */
public enum BuiltinVerifierIdentity implements VerifierIdentity {
    /**
     * Verifies Hiero TSS proofs; it shares the CLPR router's contract number.
     */
    HIERO_TSS(CLPR_SERVICE_ACCOUNT_NUM, "Hiero TSS", "hiero-tss"),
    /**
     * Verifies Besu QBFT proofs.
     */
    BESU_QBFT(0x16fL, "Besu QBFT", "besu-qbft"),
    /**
     * Verifies Ethereum sync committee proofs.
     */
    ETHEREUM_SYNC_COMMITTEE(0x171L, "Ethereum sync committee", "ethereum-sync-committee"),
    /**
     * Verifies Canton proofs.
     */
    CANTON(0x173L, "Canton", "canton");

    // Identity names are permanent protocol labels, separate from the enum constants and display names: renaming
    // either must leave the fingerprints that Channels record unchanged.
    private static final String IDENTITY_NAMESPACE = "hiero.clpr.builtin-verifier/";

    private final long contractNum;
    private final Bytes evmAddress;
    private final Bytes fingerprint;
    private final String displayName;

    BuiltinVerifierIdentity(final long contractNum, @NonNull final String name, @NonNull final String identityName) {
        this.contractNum = contractNum;
        this.evmAddress = Bytes.wrap(asEvmAddress(contractNum));
        this.fingerprint = Bytes.wrap(keccak256DigestOf(IDENTITY_NAMESPACE + identityName));
        this.displayName = name + " (0x" + Long.toHexString(contractNum) + ")";
    }

    /**
     * Returns the built-in that the given contract id names, if any.
     *
     * @param contractId the contract id, by number or by EVM address
     * @return the built-in, or empty for any other contract
     * @see #matches(ContractID)
     */
    @NonNull
    public static Optional<BuiltinVerifierIdentity> find(@NonNull final ContractID contractId) {
        requireNonNull(contractId);
        return Arrays.stream(values())
                .filter(builtIn -> builtIn.matches(contractId))
                .findFirst();
    }

    /**
     * Returns whether the given contract id names this built-in, by its contract number or by its full 20-byte
     * long-zero EVM address.
     *
     * <p>The shard and realm are not compared, so {@code 5.5.366} matches {@link #HIERO_TSS} just like {@code 0.0.366}
     * does. This keeps the behavior CLPR has always had; changing it is tracked in
     * <a href="https://github.com/hiero-ledger/hiero-consensus-node/issues/28881">#28881</a>.
     *
     * @param contractId the contract id, by number or by EVM address
     * @return {@code true} if the id names this built-in
     */
    public boolean matches(@NonNull final ContractID contractId) {
        return contractId.hasContractNum()
                ? contractId.contractNumOrThrow() == contractNum
                : evmAddress.equals(contractId.evmAddress());
    }

    /**
     * {@inheritDoc}
     *
     * <p>A built-in has no account, so no EVM alias: its address is always the long-zero form of its number (12 zero
     * bytes followed by the number as 8 bytes). For example, {@link #BESU_QBFT} is {@code 0.0.367} and its address is
     * {@code 0x000000000000000000000000000000000000016f}.
     */
    @Override
    @NonNull
    public Bytes evmAddress() {
        return evmAddress;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A built-in's fingerprint is {@code keccak256("hiero.clpr.builtin-verifier/" + identityName)}, where the
     * identity name is a permanent label such as {@code besu-qbft}. It identifies the verifier type, so it does not
     * change when the node's implementation of the system contract does.
     */
    @Override
    @NonNull
    public Bytes fingerprint() {
        return fingerprint;
    }

    /**
     * {@inheritDoc}
     *
     * <p>For example, {@code Besu QBFT (0x16f)}.
     */
    @Override
    @NonNull
    public String displayName() {
        return displayName;
    }
}
