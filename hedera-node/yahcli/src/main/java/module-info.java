// SPDX-License-Identifier: Apache-2.0
module com.hedera.node.yahcli {
    exports com.hedera.services.yahcli.config.domain;
    exports com.hedera.services.yahcli.config;
    exports com.hedera.services.yahcli.output;
    exports com.hedera.services.yahcli;

    opens com.hedera.services.yahcli to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.accounts to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.clpr to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.contracts to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.fees to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.files to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.ivy to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.ivy.scenarios to
            org.yaml.snakeyaml;
    opens com.hedera.services.yahcli.commands.keys to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.nodes to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.registerednodes to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.schedules to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.commands.system to
            org.hiero.picocli;
    opens com.hedera.services.yahcli.config.domain to
            org.yaml.snakeyaml;

    requires com.hedera.node.app.hapi.utils;
    requires com.hedera.node.app.service.addressbook;
    requires com.hedera.node.app;
    requires com.hedera.node.hapi;
    requires com.hedera.node.test.clients;
    requires com.hedera.pbj.runtime;
    requires org.hiero.base.concurrent;
    requires org.hiero.base.utility;
    requires org.hiero.picocli;
    requires com.github.spotbugs.annotations;
    requires com.google.common;
    requires com.google.protobuf.util;
    requires com.google.protobuf;
    requires net.i2p.crypto.eddsa;
    requires org.apache.logging.log4j;
    requires org.junit.jupiter.api;
    requires org.yaml.snakeyaml;
}
