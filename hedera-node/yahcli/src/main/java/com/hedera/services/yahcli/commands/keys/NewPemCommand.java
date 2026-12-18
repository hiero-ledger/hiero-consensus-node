// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.yahcli.commands.keys;

import static com.hedera.services.bdd.spec.keys.deterministic.Bip0039.randomMnemonic;
import static com.hedera.services.bdd.spec.utilops.inventory.AccessoryUtils.setLogLevels;
import static com.hedera.services.yahcli.config.ConfigUtils.YAHCLI_LOGGING_CLASSES;

import com.hedera.node.app.hapi.utils.keys.Ed25519Utils;
import com.hedera.node.app.hapi.utils.keys.KeyUtils;
import com.hedera.services.bdd.spec.keys.deterministic.Bip0032;
import com.hedera.services.bdd.spec.transactions.TxnUtils;
import com.hedera.services.yahcli.config.ConfigManager;
import com.hedera.services.yahcli.config.ConfigUtils;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.Callable;
import net.i2p.crypto.eddsa.EdDSAPrivateKey;
import org.hiero.base.utility.CommonUtils;
import org.hiero.picocli.CommandLine;

@CommandLine.Command(
        name = "gen-new",
        subcommands = {org.hiero.picocli.CommandLine.HelpCommand.class},
        description = "Generates a new ED25519 key")
public class NewPemCommand implements Callable<Integer> {
    @CommandLine.ParentCommand
    private KeysCommand keysCommand;

    @CommandLine.Option(
            names = {"-p", "--path"},
            paramLabel = "path for new PEM",
            defaultValue = "keys/ed25519.pem")
    private String loc;

    @CommandLine.Option(
            names = {"-x", "--passphrase"},
            paramLabel = "passphrase for new PEM (will be randomly generated otherwise)")
    private String passphrase;

    @Override
    public Integer call() throws Exception {
        setLogLevels(keysCommand.getYahcli().getLogLevel(), YAHCLI_LOGGING_CLASSES);
        final var lastSepI = loc.lastIndexOf(File.separator);
        if (lastSepI != -1) {
            ConfigUtils.ensureDir(loc.substring(0, lastSepI));
        }

        final var mnemonic = randomMnemonic();
        final var seed = Bip0032.seedFrom(mnemonic);
        final var curvePoint = Bip0032.privateKeyFrom(seed);
        final EdDSAPrivateKey privateKey = Ed25519Utils.keyFrom(curvePoint);
        final var pubKey = privateKey.getAbyte();
        final var yahcliOutput = ConfigManager.outputFrom(keysCommand.getYahcli());
        yahcliOutput.info("Generating a new key @ " + loc);
        final var hexedPubKey = CommonUtils.hex(pubKey);
        final var pubKeyLoc = loc.replace(".pem", ".pubkey");
        Files.writeString(Paths.get(pubKeyLoc), hexedPubKey + "\n");
        final var privKeyLoc = loc.replace(".pem", ".privkey");
        final var hexedPrivKey = CommonUtils.hex(privateKey.getSeed());
        Files.writeString(Paths.get(privKeyLoc), ExtractDetailsCommand.DER_EDDSA_PREFIX + hexedPrivKey + "\n");
        yahcliOutput.info(" - The public key is: " + hexedPubKey);
        if (passphrase == null) {
            passphrase = TxnUtils.randomAlphaNumeric(12);
        }
        KeyUtils.writeKeyTo(privateKey, loc, passphrase);
        final var passLoc = loc.replace(".pem", ".pass");
        Files.writeString(Paths.get(passLoc), passphrase + "\n");
        final var wordsLoc = loc.replace(".pem", ".words");
        Files.writeString(Paths.get(wordsLoc), mnemonic + "\n");
        yahcliOutput.info(" - Passphrase @ " + passLoc);
        yahcliOutput.info(" - Mnemonic form @ " + wordsLoc);
        yahcliOutput.info(" - Hexed public key @ " + pubKeyLoc);
        yahcliOutput.info(" - DER-encoded private key @ " + privKeyLoc);

        return 0;
    }
}
