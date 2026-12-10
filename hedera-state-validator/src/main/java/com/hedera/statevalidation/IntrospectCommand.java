// SPDX-License-Identifier: Apache-2.0
package com.hedera.statevalidation;

import com.hedera.statevalidation.introspector.KvIntrospector;
import com.hedera.statevalidation.introspector.SingletonIntrospector;
import com.hedera.statevalidation.util.StateUtils;
import com.swirlds.state.State;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.Option;
import org.hiero.picocli.CommandLine.ParentCommand;

@Command(name = "introspect", description = "Introspects the state.")
public class IntrospectCommand implements Runnable {

    @ParentCommand
    private StateOperatorCommand parent;

    @Option(
            names = {"-s", "--service-name"},
            required = true,
            description = "Service name.")
    private String serviceName;

    @Option(
            names = {"-k", "--state-key"},
            required = true,
            description = "State key.")
    private String stateKey;

    @Option(
            names = {"-i", "--key-info"},
            description = "Key info - KeyType:<Payload as JSON>")
    private String keyInfo;

    @Override
    public void run() {
        parent.initializeStateDir();

        final State state = StateUtils.getDefaultState();
        final int stateId = StateUtils.stateIdFor(serviceName, stateKey);
        if (keyInfo == null) {
            // we assume it's a singleton
            final SingletonIntrospector introspector = new SingletonIntrospector(state, serviceName, stateId);
            introspector.introspect();
        } else {
            final KvIntrospector introspector = new KvIntrospector(state, serviceName, stateId, keyInfo);
            introspector.introspect();
        }
    }
}
