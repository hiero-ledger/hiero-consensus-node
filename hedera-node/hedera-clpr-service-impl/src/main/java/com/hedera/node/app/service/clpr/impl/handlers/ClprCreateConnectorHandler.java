// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CONNECTOR_ALREADY_EXISTS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INSUFFICIENT_STAKE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CONNECTOR_CONTRACT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_ACCOUNT_BALANCE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_SIGNATURE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.node.app.hapi.utils.keys.Secp256k1Utils.ECDSA_SECP256K1_COMPRESSED_KEY_LENGTH;
import static com.hedera.node.app.spi.workflows.HandleException.validateTrue;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.clpr.impl.WritableConnectorRegistrationStore;
import com.hedera.node.app.service.clpr.impl.WritableConnectorStore;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.service.token.api.TokenServiceApi;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Handler for {@link HederaFunctionality#CLPR_CREATE_CONNECTOR} transactions.
 *
 * <p>Inbound messages and reply callbacks are paid from the connector contract's own account, so the registration
 * must carry the consent of that contract: a signature from its key. A contract without a key that can sign, such as
 * one created without an admin key, cannot be registered as a connector.
 */
@Singleton
public final class ClprCreateConnectorHandler extends AbstractClprHandler {

    private final EntityIdFactory entityIdFactory;

    @Inject
    public ClprCreateConnectorHandler(@NonNull final EntityIdFactory entityIdFactory) {
        this.entityIdFactory = requireNonNull(entityIdFactory);
    }

    @Override
    public void pureChecks(@NonNull final PureChecksContext context) throws PreCheckException {
        requireNonNull(context);
        final var op = context.body().clprCreateConnectorOrThrow();
        validateTruePreCheck(op.connectorId().length() == CHANNEL_ID_LENGTH, INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.channelId().length() == CHANNEL_ID_LENGTH, INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.salt().length() == CHANNEL_ID_LENGTH, INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.hasIdentityKey(), INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.hasConnectorContract(), INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.hasAdminKey(), INVALID_TRANSACTION_BODY);

        final var identityKey = op.identityKeyOrThrow();
        final Bytes publicKey;
        if (identityKey.hasEd25519()) {
            publicKey = identityKey.ed25519OrThrow();
            validateTruePreCheck(publicKey.length() == ED25519_KEY_LENGTH, INVALID_TRANSACTION_BODY);
        } else if (identityKey.hasEcdsaSecp256k1()) {
            final var compressed = identityKey.ecdsaSecp256k1OrThrow();
            validateTruePreCheck(
                    compressed.length() == ECDSA_SECP256K1_COMPRESSED_KEY_LENGTH, INVALID_TRANSACTION_BODY);
            try {
                publicKey = Bytes.wrap(MiscCryptoUtils.decompressSecp256k1(compressed.toByteArray()));
            } catch (IllegalArgumentException e) {
                throw new PreCheckException(INVALID_TRANSACTION_BODY);
            }
        } else {
            throw new PreCheckException(INVALID_TRANSACTION_BODY);
        }
        validateTruePreCheck(
                MiscCryptoUtils.keccak256DigestOf(Bytes.merge(publicKey, op.salt()))
                        .equals(op.connectorId()),
                INVALID_TRANSACTION_BODY);
    }

    @Override
    public void preHandle(@NonNull final PreHandleContext context) throws PreCheckException {
        final var op = context.body().clprCreateConnectorOrThrow();
        context.requireKeyOrThrow(op.identityKey(), INVALID_TRANSACTION_BODY);
        // The connector contract pays for inbound messages and callbacks, so its key must consent. A missing contract
        // is reported at handle time, after the channel lookup, which also checks the signature again.
        final var contractId = op.connectorContract();
        if (contractId != null) {
            final var contract = context.createStore(ReadableAccountStore.class).getContractById(contractId);
            if (contract != null && contract.smartContract() && !contract.deleted()) {
                context.requireKeyOrThrow(contractId, CLPR_INVALID_CONNECTOR_CONTRACT);
            }
        }
    }

    @Override
    protected void doHandle(@NonNull final HandleContext context) throws HandleException {
        final var op = context.body().clprCreateConnectorOrThrow();
        final var clprConfig = context.configuration().getConfigData(ClprConfig.class);
        final var storeFactory = context.storeFactory();

        final var registrations = storeFactory.writableStore(WritableConnectorRegistrationStore.class);
        final var connectorStore = storeFactory.writableStore(WritableConnectorStore.class);
        final var channelStore = storeFactory.readableStore(ReadableChannelStore.class);
        final var accountStore = storeFactory.readableStore(ReadableAccountStore.class);

        requireChannel(channelStore, op.channelId());
        final var connectorKey = new ClprConnectorKey(op.channelId(), op.connectorId());
        validateTrue(
                connectorStore.getConnector(connectorKey) == null && !registrations.contains(connectorKey),
                CLPR_CONNECTOR_ALREADY_EXISTS);

        final var contractAccount = accountStore.getContractById(op.connectorContractOrThrow());
        validateTrue(
                contractAccount != null && contractAccount.smartContract() && !contractAccount.deleted(),
                CLPR_INVALID_CONNECTOR_CONTRACT);
        // Check the contract's consent against the contract as it is now, not as pre-handle saw it.
        final var contractKey = contractAccount.key();
        validateTrue(
                contractKey != null
                        && context.keyVerifier().verificationFor(contractKey).passed(),
                INVALID_SIGNATURE);

        validateTrue(op.lockedStake() >= clprConfig.minLockedStake(), CLPR_INSUFFICIENT_STAKE);

        final var payerId = context.payer();
        final var payer = requireNonNull(accountStore.getAccountById(payerId));
        validateTrue(payer.tinybarBalance() >= op.lockedStake(), INSUFFICIENT_ACCOUNT_BALANCE);
        final var stakingAccountId = entityIdFactory.newAccountId(clprConfig.stakingAccount());
        storeFactory.serviceApi(TokenServiceApi.class).transferFromTo(payerId, stakingAccountId, op.lockedStake());

        connectorStore.putAndIncrementCount(ClprConnector.newBuilder()
                .connectorId(op.connectorId())
                .channelId(op.channelId())
                .connectorContract(op.connectorContractOrThrow())
                .adminKey(op.adminKeyOrThrow())
                .lockedStake(op.lockedStake())
                .slashCount(0)
                .build());
        registrations.put(connectorKey);
    }
}
