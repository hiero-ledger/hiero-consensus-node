// SPDX-License-Identifier: Apache-2.0
module com.hedera.node.test.clients.rcdiff {
    opens com.hedera.services.rcdiff to
            org.hiero.picocli;

    requires com.hedera.node.test.clients;
    requires org.hiero.picocli;
    requires static com.github.spotbugs.annotations;
}
