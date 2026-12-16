// SPDX-License-Identifier: Apache-2.0
module org.hiero.consensus.adapter {
    exports org.hiero.consensus.adapter;

    requires transitive com.hedera.node.hapi;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.model;
    requires static transitive com.github.spotbugs.annotations;
}
