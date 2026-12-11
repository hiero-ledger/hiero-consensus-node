// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.yahcli.commands.fees;

import com.hedera.services.yahcli.Yahcli;
import java.util.concurrent.Callable;
import org.hiero.picocli.CommandLine;

@CommandLine.Command(
        name = "fees",
        subcommands = {org.hiero.picocli.CommandLine.HelpCommand.class, FeeBasePriceCommand.class},
        description = "Reports network fees")
public class FeesCommand implements Callable<Integer> {
    @CommandLine.ParentCommand
    Yahcli yahcli;

    @Override
    public Integer call() throws Exception {
        throw new org.hiero.picocli.CommandLine.ParameterException(
                yahcli.getSpec().commandLine(), "Please specify a fee subcommand!");
    }

    public Yahcli getYahcli() {
        return yahcli;
    }
}
