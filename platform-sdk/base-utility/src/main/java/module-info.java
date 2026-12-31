// SPDX-License-Identifier: Apache-2.0
module org.hiero.base.utility {
    exports org.hiero.base.constructable;
    exports org.hiero.base.exceptions;
    exports org.hiero.base.file;
    exports org.hiero.base.io.exceptions;
    exports org.hiero.base.io.streams;
    exports org.hiero.base.io;
    exports org.hiero.base.iterator;
    exports org.hiero.base.sequence.map;
    exports org.hiero.base.sequence.set;
    exports org.hiero.base.sequence;
    exports org.hiero.base.structures;
    exports org.hiero.base.utility;
    exports org.hiero.base;

    requires transitive com.hedera.pbj.runtime;
    requires transitive com.swirlds.base;
    requires transitive com.swirlds.logging;
    requires jdk.unsupported;
    requires org.apache.logging.log4j;
    requires static transitive com.github.spotbugs.annotations;
}
