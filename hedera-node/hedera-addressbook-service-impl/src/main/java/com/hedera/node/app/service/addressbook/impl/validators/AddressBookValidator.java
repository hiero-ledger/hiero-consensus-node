// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.addressbook.impl.validators;

import static com.hedera.hapi.node.base.ResponseCodeEnum.ACCOUNT_DELETED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.ACCOUNT_IS_LINKED_TO_A_NODE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FQDN_SIZE_TOO_LARGE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.GOSSIP_ENDPOINTS_EXCEEDED_LIMIT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.GOSSIP_ENDPOINT_CANNOT_HAVE_FQDN;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_ADMIN_KEY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_ENDPOINT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_GOSSIP_CA_CERTIFICATE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_GOSSIP_ENDPOINT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_IPV4_ADDRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_NODE_ACCOUNT_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_NODE_DESCRIPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_REGISTERED_ENDPOINT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_REGISTERED_ENDPOINT_ADDRESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_REGISTERED_ENDPOINT_TYPE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_REGISTERED_NODE_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_SERVICE_ENDPOINT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.IP_FQDN_CANNOT_BE_SET_FOR_SAME_ENDPOINT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.KEY_REQUIRED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.MAX_REGISTERED_NODES_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.OK;
import static com.hedera.hapi.node.base.ResponseCodeEnum.REGISTERED_ENDPOINTS_EXCEEDED_LIMIT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SERVICE_ENDPOINTS_EXCEEDED_LIMIT;
import static com.hedera.node.app.hapi.utils.keys.KeyUtils.isEmpty;
import static com.hedera.node.app.hapi.utils.keys.KeyUtils.isValid;
import static com.hedera.node.app.service.addressbook.AddressBookHelper.writeCertificatePemFile;
import static com.hedera.node.app.spi.validation.AttributeValidator.isWithinNestedKeyLimit;
import static com.hedera.node.app.spi.validation.Validations.validateAccountID;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.INTERNAL_SYSTEM_TRANSACTION;
import static com.hedera.node.app.spi.workflows.HandleException.validateFalse;
import static com.hedera.node.app.spi.workflows.HandleException.validateTrue;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateFalsePreCheck;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.addressbook.RegisteredServiceEndpoint;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ServiceEndpoint;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.hapi.utils.EntityType;
import com.hedera.node.app.service.addressbook.AddressBookHelper;
import com.hedera.node.app.service.addressbook.ReadableAccountNodeRelStore;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.addressbook.ReadableRegisteredNodeStore;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.validation.ExpiryValidator;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.config.data.NodesConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.security.auth.x500.X500Principal;

@Singleton
public class AddressBookValidator {

    /**
     * Default constructor for injection.
     */
    @Inject
    public AddressBookValidator() {
        // Dagger2
    }

    /**
     * Validates the node description.
     *
     * @param description The description to validate
     * @param nodesConfig The nodes configuration
     */
    public void validateDescription(@Nullable final String description, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        if (description == null || description.isEmpty()) {
            return;
        }
        final var raw = description.getBytes(StandardCharsets.UTF_8);
        final var maxUtf8Bytes = nodesConfig.nodeMaxDescriptionUtf8Bytes();
        validateFalse(raw.length > maxUtf8Bytes, INVALID_NODE_DESCRIPTION);
        validateFalse(containsZeroByte(raw), INVALID_NODE_DESCRIPTION);
    }

    private boolean containsZeroByte(@NonNull final byte[] bytes) {
        requireNonNull(bytes, "bytes must not be null");

        boolean ret = false;
        for (final byte b : bytes) {
            if (b == 0) {
                ret = true;
                break;
            }
        }
        return ret;
    }

    /**
     * Validates the gossip endpoint.
     *
     * @param endpointList The list of GossipEndpoint to validate
     * @param nodesConfig The nodes configuration
     */
    public void validateGossipEndpoint(
            @Nullable final List<ServiceEndpoint> endpointList, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        validateFalse(endpointList == null || endpointList.isEmpty(), INVALID_GOSSIP_ENDPOINT);
        validateFalse(endpointList.size() > nodesConfig.maxGossipEndpoint(), GOSSIP_ENDPOINTS_EXCEEDED_LIMIT);

        for (final var endpoint : endpointList) {
            validateFalse(
                    nodesConfig.gossipFqdnRestricted() && !endpoint.domainName().isEmpty(),
                    GOSSIP_ENDPOINT_CANNOT_HAVE_FQDN);
            validateEndpoint(endpoint, nodesConfig);
        }
    }

    /**
     * Validates the service endpoint.
     *
     * @param endpointList The list of ServiceEndpoint to validate
     * @param nodesConfig The nodes configuration
     */
    public void validateServiceEndpoint(
            @Nullable final List<ServiceEndpoint> endpointList, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        validateFalse(endpointList == null || endpointList.isEmpty(), INVALID_SERVICE_ENDPOINT);
        validateFalse(endpointList.size() > nodesConfig.maxServiceEndpoint(), SERVICE_ENDPOINTS_EXCEEDED_LIMIT);
        for (final var endpoint : endpointList) {
            validateEndpoint(endpoint, nodesConfig);
        }
    }

    /**
     * Validates the admin key.
     *
     * @param key The key to validate
     * @throws PreCheckException if the key is invalid
     */
    public void validateAdminKey(@Nullable Key key) throws PreCheckException {
        final var keyEmpty = isEmpty(key);
        validateFalsePreCheck(keyEmpty, KEY_REQUIRED);
        validateTruePreCheck(isValid(key) && isWithinNestedKeyLimit(key), INVALID_ADMIN_KEY);
    }

    /**
     * Validates the account ID.
     *
     * @param accountId The account ID to validate
     * @throws PreCheckException if the account ID is invalid
     */
    public void validateAccountId(@Nullable AccountID accountId) throws PreCheckException {
        validateAccountID(accountId, INVALID_NODE_ACCOUNT_ID);
        validateFalsePreCheck(
                !requireNonNull(accountId).hasAccountNum() && accountId.hasAlias(), INVALID_NODE_ACCOUNT_ID);
    }

    public Account validateAccount(
            @NonNull final AccountID accountId,
            @NonNull final ReadableAccountStore accountStore,
            @NonNull final ReadableAccountNodeRelStore accountNodeRelStore,
            @NonNull final ExpiryValidator expiryValidator) {
        requireNonNull(accountId, "accountId must not be null");
        requireNonNull(accountStore, "accountStore must not be null");
        requireNonNull(accountNodeRelStore, "accountNodeRelStore must not be null");
        requireNonNull(expiryValidator, "expiryValidator must not be null");

        final var account = accountStore.getAccountById(accountId);
        validateTrue(account != null, INVALID_NODE_ACCOUNT_ID);
        validateFalse(account.deleted(), ACCOUNT_DELETED);
        final var expiryStatus = expiryValidator.expirationStatus(
                EntityType.ACCOUNT, account.expiredAndPendingRemoval(), account.tinybarBalance());
        validateTrue(expiryStatus == OK, expiryStatus);
        validateTrue(accountNodeRelStore.get(accountId) == null, ACCOUNT_IS_LINKED_TO_A_NODE);

        return account;
    }

    /**
     * Validates the associated registered node list.
     *
     * @param associatedRegisteredNodeIds the list of registered node IDs to validate
     * @param registeredNodeStore the store to check for registered node existence
     * @param nodesConfig the nodes configuration
     */
    public void validateAssociatedRegisteredNodes(
            @NonNull final List<Long> associatedRegisteredNodeIds,
            @NonNull final ReadableRegisteredNodeStore registeredNodeStore,
            @NonNull final NodesConfig nodesConfig) {
        requireNonNull(associatedRegisteredNodeIds, "associatedRegisteredNodeIds must not be null");
        requireNonNull(registeredNodeStore, "registeredNodeStore must not be null");
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        validateTrue(
                associatedRegisteredNodeIds.size() <= nodesConfig.maxAssociatedRegisteredNodes(),
                MAX_REGISTERED_NODES_EXCEEDED);
        for (final var registeredNodeId : associatedRegisteredNodeIds) {
            validateTrue(registeredNodeId >= 0, INVALID_REGISTERED_NODE_ID);
            validateTrue(registeredNodeStore.get(registeredNodeId) != null, INVALID_REGISTERED_NODE_ID);
        }
    }

    public void validateEndpoint(@NonNull final ServiceEndpoint endpoint, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(endpoint, "endpoint must not be null");
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        validateFalse(endpoint.port() == 0, INVALID_ENDPOINT);
        final var addressLen = endpoint.ipAddressV4().length();
        validateFalse(addressLen == 0 && endpoint.domainName().trim().isEmpty(), INVALID_ENDPOINT);
        validateFalse(
                addressLen != 0 && !endpoint.domainName().trim().isEmpty(), IP_FQDN_CANNOT_BE_SET_FOR_SAME_ENDPOINT);
        validateFqdnSize(endpoint, nodesConfig);
        validateFalse(addressLen != 0 && addressLen != 4, INVALID_IPV4_ADDRESS);
    }

    /**
     * Validates that a {@code ServiceEndpoint} <b>only</b> contains a valid FQDN (with no IPv4 address)
     *
     * @param endpoint the endpoint to validate
     * @param nodesConfig the nodes configuration
     */
    public void validateFqdnEndpoint(@NonNull final ServiceEndpoint endpoint, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(endpoint, "endpoint must not be null");
        requireNonNull(nodesConfig, "nodesConfig must not be null");

        validateFalse(endpoint.domainName().isEmpty(), INVALID_SERVICE_ENDPOINT);
        validateFqdnSize(endpoint, nodesConfig);
        validateFalse(endpoint.ipAddressV4().length() > 0, INVALID_SERVICE_ENDPOINT);
    }

    private void validateFqdnSize(@NonNull final ServiceEndpoint endpoint, @NonNull final NodesConfig nodesConfig) {
        validateFalse(endpoint.domainName().trim().length() > nodesConfig.maxFqdnSize(), FQDN_SIZE_TOO_LARGE);
    }

    /**
     * Parses the given bytes as an X509 certificate after serializing and deserializing from PEM format.
     * @param x509CertBytes the bytes to parse
     * @return the parsed certificate
     * @throws PreCheckException if the certificate cannot be parsed
     */
    public static X509Certificate parseX509Certificate(@NonNull final Bytes x509CertBytes) throws PreCheckException {
        try {
            return parseX509CertificateOrThrow(x509CertBytes);
        } catch (Exception ignore) {
            throw new PreCheckException(INVALID_GOSSIP_CA_CERTIFICATE);
        }
    }

    /**
     * Validates the given bytes encode an X509 certificate that is usable at the given deterministic time.
     * @param x509CertBytes the bytes to validate
     * @param validAt the consensus time to use for certificate validity checks
     * @throws HandleException if the certificate is invalid
     */
    public static void validateX509Certificate(@NonNull final Bytes x509CertBytes, @NonNull final Instant validAt) {
        requireNonNull(validAt, "validAt must not be null");
        try {
            parseX509CertificateOrThrow(x509CertBytes).checkValidity(Date.from(validAt));
        } catch (Exception ignore) {
            throw new HandleException(INVALID_GOSSIP_CA_CERTIFICATE);
        }
    }

    /**
     * Validates that no other node in state that is not deleted has a gossip CA certificate with the same subject
     * as the given certificate. The platform identifies gossip peers by certificate subject, so a repeated subject
     * stops the gossip network from being built on every node that sees both entries once a roster holding them is
     * adopted.
     * @param x509CertBytes the certificate to check, already validated as an X509 certificate
     * @param nodeStore the node store
     * @param nodeId the id of the node the certificate is for, or {@code -1} for a node not yet in state
     * @throws HandleException with {@code INVALID_GOSSIP_CA_CERTIFICATE} if another node uses the same subject
     */
    public void validateGossipCaCertificateSubjectIsUnique(
            @NonNull final Bytes x509CertBytes, @NonNull final ReadableNodeStore nodeStore, final long nodeId) {
        requireNonNull(x509CertBytes);
        requireNonNull(nodeStore);
        final var subject = subjectOf(x509CertBytes);
        if (subject == null) {
            return;
        }
        for (final var key : nodeStore.keys()) {
            if (key.number() == nodeId) {
                continue;
            }
            final var otherNode = nodeStore.get(key.number());
            if (otherNode == null || otherNode.deleted() || otherNode.gossipCaCertificate() == null) {
                continue;
            }
            validateFalse(subject.equals(subjectOf(otherNode.gossipCaCertificate())), INVALID_GOSSIP_CA_CERTIFICATE);
        }
    }

    /**
     * Returns whether the transaction in the given context was dispatched by the node itself, for example to apply
     * a genesis or override network definition, rather than submitted by a user.
     * @param handleContext the handle context
     * @return true if the transaction is an internal system transaction
     */
    public static boolean isInternalSystemTransaction(@NonNull final HandleContext handleContext) {
        return Boolean.TRUE.equals(
                handleContext.dispatchMetadata().getMetadataIfPresent(INTERNAL_SYSTEM_TRANSACTION, Boolean.class));
    }

    @Nullable
    private static X500Principal subjectOf(@NonNull final Bytes x509CertBytes) {
        try {
            return parseX509CertificateOrThrow(x509CertBytes).getSubjectX500Principal();
        } catch (Exception ignore) {
            return null;
        }
    }

    private static X509Certificate parseX509CertificateOrThrow(@NonNull final Bytes x509CertBytes) throws Exception {
        // Serialize the given bytes to a PEM file just as we would on a PREPARE_UPGRADE
        final var baos = new ByteArrayOutputStream();
        writeCertificatePemFile(x509CertBytes.toByteArray(), baos);
        // Deserialize an X509 certificate from the resulting PEM file
        try (final var bais = new ByteArrayInputStream(baos.toByteArray())) {
            return AddressBookHelper.readCertificatePemStream(bais);
        }
    }

    /**
     * Validates registered service endpoints for a create operation. The list must be non-empty
     * and contain at most nodesConfig.maxRegisteredServiceEndpoint entries.
     *
     * @param endpoints the list of registered service endpoints to validate
     */
    public void validateRegisteredServiceEndpoints(
            @NonNull final List<RegisteredServiceEndpoint> endpoints, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(endpoints, "endpoints must not be null");
        validateFalse(endpoints.isEmpty(), INVALID_REGISTERED_ENDPOINT);
        validateFalse(
                endpoints.size() > nodesConfig.maxRegisteredServiceEndpoint(), REGISTERED_ENDPOINTS_EXCEEDED_LIMIT);
        for (final var endpoint : endpoints) {
            validateRegisteredServiceEndpoint(endpoint, nodesConfig);
        }
    }

    private void validateRegisteredServiceEndpoint(
            @NonNull final RegisteredServiceEndpoint endpoint, @NonNull final NodesConfig nodesConfig) {
        requireNonNull(endpoint, "endpoint must not be null");

        final int port = endpoint.port();
        validateTrue(port >= 0 && port <= 65535, INVALID_REGISTERED_ENDPOINT);

        // oneof address is REQUIRED
        final var addressKind = endpoint.address().kind();
        switch (addressKind) {
            case IP_ADDRESS -> {
                final Bytes ip = endpoint.ipAddressOrThrow();
                final long len = ip.length();
                validateTrue(len == 4L || len == 16L, INVALID_REGISTERED_ENDPOINT_ADDRESS);
            }
            case DOMAIN_NAME -> {
                final String domain = endpoint.domainNameOrThrow();
                validateTrue(
                        isValidAsciiFqdn(domain, nodesConfig.maxRegisteredFqdnSize()),
                        INVALID_REGISTERED_ENDPOINT_ADDRESS);
            }
            default -> throw new HandleException(INVALID_REGISTERED_ENDPOINT);
        }

        // oneof endpoint_type is REQUIRED
        final var endpointTypeKind = endpoint.endpointType().kind();
        validateTrue(
                endpointTypeKind != RegisteredServiceEndpoint.EndpointTypeOneOfType.UNSET,
                INVALID_REGISTERED_ENDPOINT_TYPE);

        // Type-specific validation
        if (endpointTypeKind == RegisteredServiceEndpoint.EndpointTypeOneOfType.BLOCK_NODE) {
            final var apis = endpoint.blockNodeOrThrow().endpointApi();
            validateFalse(apis.isEmpty(), INVALID_REGISTERED_ENDPOINT);
            validateFalse(apis.stream().distinct().count() != apis.size(), INVALID_REGISTERED_ENDPOINT);
        } else if (endpointTypeKind == RegisteredServiceEndpoint.EndpointTypeOneOfType.GENERAL_SERVICE) {
            final var desc = endpoint.generalServiceOrThrow().description();
            if (desc != null && !desc.isEmpty()) {
                final var raw = desc.getBytes(StandardCharsets.UTF_8);
                validateFalse(
                        raw.length > nodesConfig.maxGeneralServiceDescriptionUtf8Bytes(), INVALID_REGISTERED_ENDPOINT);
                validateFalse(containsZeroByte(raw), INVALID_REGISTERED_ENDPOINT);
            }
        }
    }

    /**
     * Validates that the given domain is a valid DNS hostname. Accepts both fully qualified domain
     * names (e.g. "node0.example.com") and simple, non-FQDN hostnames (e.g. "localhost").
     */
    private boolean isValidAsciiFqdn(@Nullable final String domain, final int maxFqdnSize) {
        if (domain == null || domain.isEmpty()) {
            return false;
        }
        if (domain.length() > maxFqdnSize || domain.length() > 253) {
            return false;
        }

        // Strip optional trailing dot (absolute FQDN notation) before label validation
        final var toValidate = domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
        if (toValidate.isEmpty()) {
            return false;
        }

        // DNS label rules: labels 1..63 chars, only [A-Za-z0-9-], no leading/trailing '-'
        final var labels = toValidate.split("\\.");
        if (labels.length == 0) {
            return false;
        }
        for (final var label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                return false;
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                return false;
            }
            for (int i = 0; i < label.length(); i++) {
                final char c = label.charAt(i);
                final boolean ok =
                        (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    return false;
                }
            }
        }
        return true;
    }
}
