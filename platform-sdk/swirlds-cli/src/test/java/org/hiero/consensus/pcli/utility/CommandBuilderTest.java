// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pcli.utility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.hiero.consensus.pcli.Pcli;
import org.hiero.consensus.pcli.PcliCommandProvider;
import org.hiero.consensus.pcli.StateCommand;
import org.hiero.consensus.pcli.utility.CommandBuilder.Subcommand;
import org.hiero.picocli.CommandLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CommandBuilder Tests")
class CommandBuilderTest {

    @Test
    @DisplayName("Built-in commands are loaded with ServiceLoader and attached to their parents")
    void builtInCommandsAreAttached() {
        final CommandLine pcli = CommandBuilder.buildCommandLine(Pcli.class);

        assertEquals(
                Set.of(
                        "crystal-transplant",
                        "diagram",
                        "event-stream",
                        "gc-extract",
                        "generate-keys",
                        "health-check",
                        "pces",
                        "state",
                        "stats-extract",
                        "stats-to-prometheus"),
                pcli.getSubcommands().keySet());
        assertEquals(Set.of("legend"), subcommandNames(pcli, "diagram"));
        assertEquals(Set.of("info", "recover"), subcommandNames(pcli, "event-stream"));
        assertEquals(Set.of("compact", "slice"), subcommandNames(pcli, "pces"));
        assertEquals(Set.of("genesis", "transplant"), subcommandNames(pcli, "state"));
    }

    @Test
    @DisplayName("The parent of a contributed command is taken from its @SubcommandOf annotation")
    void parentIsTakenFromAnnotation() {
        final PcliCommandProvider provider = () -> List.of(StateCommand.class);

        final List<Subcommand> subcommands = CommandBuilder.collectSubcommands(List.of(provider));

        assertEquals(List.of(new Subcommand(StateCommand.class, Pcli.class)), subcommands);
    }

    @Test
    @DisplayName("A contributed command without @SubcommandOf is rejected")
    void commandWithoutAnnotationIsRejected() {
        final PcliCommandProvider provider = () -> List.of(NotAnnotatedCommand.class);

        final IllegalStateException exception =
                assertThrows(IllegalStateException.class, () -> CommandBuilder.collectSubcommands(List.of(provider)));
        assertTrue(exception.getMessage().contains(NotAnnotatedCommand.class.getName()));
    }

    private static Set<String> subcommandNames(final CommandLine root, final String name) {
        return root.getSubcommands().get(name).getSubcommands().keySet();
    }

    @CommandLine.Command(name = "not-annotated")
    private static final class NotAnnotatedCommand {}
}
