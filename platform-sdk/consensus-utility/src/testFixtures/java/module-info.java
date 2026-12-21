// SPDX-License-Identifier: Apache-2.0
open module org.hiero.consensus.utility.test.fixtures {
    exports org.hiero.consensus.test.fixtures.crypto;
    exports org.hiero.consensus.test.fixtures.eventbus;
    exports org.hiero.consensus.test.fixtures.io;

    requires org.hiero.base.utility;
    requires transitive org.hiero.consensus.main.model;
    requires transitive org.hiero.consensus.utility;
    requires org.apache.logging.log4j;
    requires static transitive com.github.spotbugs.annotations;
}
