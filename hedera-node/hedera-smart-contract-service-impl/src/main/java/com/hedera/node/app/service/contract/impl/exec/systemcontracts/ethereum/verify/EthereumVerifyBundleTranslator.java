// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify;

import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.contract.impl.exec.metrics.ContractMetrics;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.AbstractCallTranslator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.EthereumVerifierCallAttempt;
import com.hedera.node.app.service.contract.impl.exec.utils.SystemContractMethod;
import com.hedera.node.app.service.contract.impl.exec.utils.SystemContractMethod.Category;
import com.hedera.node.app.service.contract.impl.exec.utils.SystemContractMethodRegistry;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Optional;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Translates {@code verifyBundle(bytes bundlePayload, bytes trustAnchor, bytes channelContext)} calls
 * for the Ethereum verifier system contract.
 */
@Singleton
public class EthereumVerifyBundleTranslator extends AbstractCallTranslator<EthereumVerifierCallAttempt> {
    private static final Logger log = LogManager.getLogger(EthereumVerifyBundleTranslator.class);

    /** ABI indices for decoded call arguments. */
    static final int BUNDLE_PAYLOAD_INDEX = 0;

    static final int TRUST_ANCHOR_INDEX = 1;

    static final int CHANNEL_CONTEXT_INDEX = 2;

    public static final SystemContractMethod VERIFY_BUNDLE = SystemContractMethod.declare(
                    "verifyBundle(bytes,bytes,bytes)", ClprVerifierAbi.VERIFY_BUNDLE_OUTPUTS)
            .withCategories(Category.ETHEREUM);

    @Inject
    public EthereumVerifyBundleTranslator(
            @NonNull final SystemContractMethodRegistry systemContractMethodRegistry,
            @NonNull final ContractMetrics contractMetrics) {
        super(SystemContractMethod.SystemContract.ETHEREUM_VERIFIER, systemContractMethodRegistry, contractMetrics);
        registerMethods(VERIFY_BUNDLE);
    }

    @Override
    @NonNull
    public Optional<SystemContractMethod> identifyMethod(@NonNull final EthereumVerifierCallAttempt attempt) {
        return attempt.isMethod(VERIFY_BUNDLE);
    }

    @Override
    public Call callFrom(@NonNull final EthereumVerifierCallAttempt attempt) {
        try {
            final var call = VERIFY_BUNDLE.decodeCall(attempt.inputBytes());
            final var bundlePayload = (byte[]) call.get(BUNDLE_PAYLOAD_INDEX);
            final var trustAnchor = (byte[]) call.get(TRUST_ANCHOR_INDEX);
            final var channelContext = (byte[]) call.get(CHANNEL_CONTEXT_INDEX);
            return new EthereumVerifyBundleCall(
                    attempt.enhancement(),
                    attempt.systemContractGasCalculator(),
                    bundlePayload,
                    trustAnchor,
                    channelContext);
        } catch (final RuntimeException e) {
            log.warn(
                    "EthereumVerifyBundleTranslator failed to decode verifyBundle calldata: input={} bytes ({})",
                    attempt.inputBytes().length,
                    e.getMessage());
            throw e;
        }
    }
}
