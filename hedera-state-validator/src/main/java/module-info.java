// SPDX-License-Identifier: Apache-2.0
module com.hedera.state.validator {
    opens com.hedera.statevalidation to
            info.picocli;

    requires com.hedera.node.app.hapi.utils;
    requires com.hedera.node.app.service.addressbook.impl;
    requires com.hedera.node.app.service.consensus.impl;
    requires com.hedera.node.app.service.consensus;
    requires com.hedera.node.app.service.contract.impl;
    requires com.hedera.node.app.service.contract;
    requires com.hedera.node.app.service.entityid.impl;
    requires com.hedera.node.app.service.entityid;
    requires com.hedera.node.app.service.file.impl;
    requires com.hedera.node.app.service.file;
    requires com.hedera.node.app.service.network.admin.impl;
    requires com.hedera.node.app.service.roster.impl;
    requires com.hedera.node.app.service.schedule.impl;
    requires com.hedera.node.app.service.schedule;
    requires com.hedera.node.app.service.token.impl;
    requires com.hedera.node.app.service.token;
    requires com.hedera.node.app.service.util.impl;
    requires com.hedera.node.app.spi;
    requires com.hedera.node.app.test.fixtures;
    requires com.hedera.node.app;
    requires com.hedera.node.config;
    requires com.hedera.node.hapi;
    requires com.hedera.pbj.runtime;
    requires com.swirlds.base;
    requires com.swirlds.config.api;
    requires com.swirlds.config.extensions;
    requires com.swirlds.merkledb;
    requires com.swirlds.metrics.api;
    requires com.swirlds.platform.core.test.fixtures;
    requires com.swirlds.platform.core;
    requires com.swirlds.state.api;
    requires com.swirlds.state.impl;
    requires com.swirlds.virtualmap;
    requires org.hiero.base.concurrent;
    requires org.hiero.base.crypto;
    requires org.hiero.base.utility;
    requires org.hiero.consensus.fakes;
    requires org.hiero.consensus.main.model;
    requires org.hiero.consensus.main;
    requires org.hiero.consensus.metrics;
    requires org.hiero.consensus.model;
    requires org.hiero.consensus.pces.impl;
    requires org.hiero.consensus.pces;
    requires org.hiero.consensus.pcli;
    requires org.hiero.consensus.platformstate;
    requires org.hiero.consensus.roster;
    requires org.hiero.consensus.state;
    requires org.hiero.consensus.utility;
    requires org.hiero.consensus.wiring.framework;
    requires com.github.spotbugs.annotations;
    requires info.picocli;
    requires org.apache.logging.log4j;
    requires org.json;
}
