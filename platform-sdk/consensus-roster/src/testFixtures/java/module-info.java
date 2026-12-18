// SPDX-License-Identifier: Apache-2.0
open module org.hiero.consensus.roster.test.fixtures {
    exports org.hiero.consensus.roster.test.fixtures;

    requires transitive com.hedera.node.hapi;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.main.model.test.fixtures;
    requires transitive org.hiero.consensus.roster;
    requires com.hedera.pbj.runtime;
    requires org.hiero.base.utility.test.fixtures;
    requires org.hiero.consensus.utility.test.fixtures;
    requires org.hiero.consensus.platformstate;
    requires org.mockito;
    requires org.hiero.base.crypto;
    requires transitive com.swirlds.state.api;
    requires static transitive com.github.spotbugs.annotations;
}
