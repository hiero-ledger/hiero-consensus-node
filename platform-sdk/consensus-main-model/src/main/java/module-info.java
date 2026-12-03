// SPDX-License-Identifier: Apache-2.0
module org.hiero.consensus.main.model {
    exports org.hiero.consensus.main.model.legacy;
    exports org.hiero.consensus.main.model;

    requires transitive com.hedera.node.hapi;
    requires transitive com.hedera.pbj.runtime;
    requires transitive org.hiero.base.crypto;
    requires transitive org.hiero.base.utility;
    requires static transitive com.github.spotbugs.annotations;
}
