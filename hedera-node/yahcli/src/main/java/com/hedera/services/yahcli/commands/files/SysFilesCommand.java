// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.yahcli.commands.files;

import com.hedera.services.yahcli.Yahcli;
import com.hedera.services.yahcli.config.ConfigManager;
import com.hedera.services.yahcli.config.ConfigUtils;
import java.io.File;
import java.util.concurrent.Callable;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.ParentCommand;

@Command(
        name = "sysfiles",
        subcommands = {
            org.hiero.picocli.CommandLine.HelpCommand.class,
            SpecialFileHashCommand.class,
            SysFileDownloadCommand.class,
            SysFileUploadCommand.class
        },
        description = "Uploads/downloads system files")
public class SysFilesCommand implements Callable<Integer> {
    @ParentCommand
    Yahcli yahcli;

    static String resolvedDir(String literal, ConfigManager config) {
        if (literal.startsWith("{network}")) {
            literal = config.getWorkingDir() + File.separator + config.getTargetName() + File.separator + "sysfiles";
        }
        ConfigUtils.ensureDir(literal);
        if (literal.endsWith(File.separator)) {
            literal = literal.substring(0, literal.length() - 1);
        }
        return literal;
    }

    @Override
    public Integer call() throws Exception {
        throw new org.hiero.picocli.CommandLine.ParameterException(
                yahcli.getSpec().commandLine(), "Please specify an sysfile subcommand!");
    }

    public Yahcli getYahcli() {
        return yahcli;
    }
}
