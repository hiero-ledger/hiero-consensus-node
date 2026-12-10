// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pcli.utility;

import com.swirlds.base.formatting.TextEffect;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.hiero.consensus.pcli.PcliCommandProvider;
import org.hiero.consensus.pcli.SubcommandOf;
import org.hiero.picocli.CommandLine;

/**
 * A utility for building command lines automatically from the commands contributed by {@link PcliCommandProvider}
 * implementations. Each command names its parent command with {@link SubcommandOf}.
 */
public final class CommandBuilder {

    private static final CommandLine.Help.ColorScheme COLORFUL_SCHEME = new CommandLine.Help.ColorScheme.Builder()
            .commands(CommandLine.Help.Ansi.Style.bold)
            .options(CommandLine.Help.Ansi.Style.fg_yellow)
            .parameters(CommandLine.Help.Ansi.Style.fg_yellow)
            .optionParams(CommandLine.Help.Ansi.Style.italic)
            .errors(CommandLine.Help.Ansi.Style.fg_red, CommandLine.Help.Ansi.Style.bold)
            .stackTraces(CommandLine.Help.Ansi.Style.italic)
            .build();

    private static final CommandLine.Help.ColorScheme BORING_SCHEME =
            new CommandLine.Help.ColorScheme.Builder().build();

    /**
     * Describes a subcommand.
     *
     * @param subcommandClass
     * 		the class of the subcommand
     * @param parentClass
     * 		the parent command of the subcommand
     */
    public record Subcommand(Class<?> subcommandClass, Class<?> parentClass) {}

    /**
     * A list of subcommands. Cache the result in a static variable, since we never expect this to change
     * (absent class-loader shenanigans we don't have to worry about supporting).
     */
    private static List<Subcommand> subcommands;

    /**
     * A map of subcommand classes to their parent classes. Cache the result in a static variable, since we never
     * expect this to change (absent class-loader shenanigans we don't have to worry about supporting).
     */
    private static Map<Class<?> /* subcommand class */, Class<?> /* parent class */> parentMap;

    private CommandBuilder() {}

    /**
     * Get the current color scheme.
     */
    public static CommandLine.Help.ColorScheme getColorScheme() {
        if (TextEffect.areTextEffectsEnabled()) {
            return COLORFUL_SCHEME;
        } else {
            return BORING_SCHEME;
        }
    }

    /**
     * Load all {@link PcliCommandProvider} implementations with {@link ServiceLoader} and collect their commands.
     *
     * @return a list of all sub-commands contributed by the providers
     */
    private static synchronized List<Subcommand> findSubcommands() {
        if (subcommands != null) {
            return subcommands;
        }

        subcommands = collectSubcommands(ServiceLoader.load(PcliCommandProvider.class));
        return subcommands;
    }

    /**
     * Collect the commands contributed by the given providers and resolve the parent of each command from its
     * {@link SubcommandOf} annotation.
     *
     * @param providers the providers to collect commands from
     * @return an unmodifiable list of the collected sub-commands
     * @throws IllegalStateException if a contributed command is not annotated with {@link SubcommandOf}
     */
    @NonNull
    static List<Subcommand> collectSubcommands(@NonNull final Iterable<? extends PcliCommandProvider> providers) {
        final List<Subcommand> list = new ArrayList<>();
        for (final PcliCommandProvider provider : providers) {
            for (final Class<?> commandClass : provider.commands()) {
                final SubcommandOf subcommandOf = commandClass.getAnnotation(SubcommandOf.class);
                if (subcommandOf == null) {
                    throw new IllegalStateException("Command " + commandClass.getName() + " contributed by "
                            + provider.getClass().getName() + " is not annotated with @"
                            + SubcommandOf.class.getSimpleName());
                }
                list.add(new Subcommand(commandClass, subcommandOf.value()));
            }
        }
        return Collections.unmodifiableList(list);
    }

    /**
     * Build a map of subcommands to their parents.
     *
     * @return a map of subcommands to their parents
     */
    private static synchronized Map<Class<?> /* subcommand class */, Class<?> /* parent class */> buildParentMap() {
        if (parentMap != null) {
            return parentMap;
        }

        final Map<Class<?>, Class<?>> map = new HashMap<>();
        subcommands.forEach(subcommand -> map.put(subcommand.subcommandClass(), subcommand.parentClass()));

        parentMap = Collections.unmodifiableMap(map);
        return parentMap;
    }

    /**
     * Build a new command line with the appropriate color scheme.
     */
    private static CommandLine buildCommandLineWithColorScheme(final Class<?> clazz) {
        final CommandLine commandLine = new CommandLine(clazz);
        commandLine.setColorScheme(getColorScheme());
        return commandLine;
    }

    /**
     * Build command lines for all commands/subcommands and return a map between
     * each class and its associated command line object.
     *
     * @return a map from command class to corresponding CommandLine object
     */
    private static Map<Class<?> /* subcommand class */, CommandLine /* subcommand CommandLine */> buildCommandLines() {
        final Map<Class<?>, CommandLine> map = new HashMap<>();

        for (final Subcommand subcommand : findSubcommands()) {
            map.computeIfAbsent(subcommand.parentClass(), CommandBuilder::buildCommandLineWithColorScheme);
        }

        findSubcommands()
                .forEach(subcommand -> map.put(
                        subcommand.subcommandClass(), buildCommandLineWithColorScheme(subcommand.subcommandClass())));
        return map;
    }

    /**
     * Link all subcommands with their parent command lines.
     *
     * @param commandLineMap
     * 		a map of command to corresponding CommandLine object
     */
    private static void linkCommandLines(
            Map<Class<?> /* subcommand class */, CommandLine /* subcommand CommandLine */> commandLineMap) {

        final Map<Class<?>, Class<?>> pMap = buildParentMap();

        pMap.keySet().stream().sorted(Comparator.comparing(Class::toString)).forEachOrdered(command -> {
            final CommandLine parentCommandLine = commandLineMap.get(pMap.get(command));
            if (parentCommandLine == null) {
                return;
            }

            parentCommandLine.addSubcommand(commandLineMap.get(command));
        });
    }

    /**
     * Build the command line for the given root command, with all commands contributed by
     * {@link PcliCommandProvider} implementations attached to their parents.
     *
     * @param rootCommandClass the class of the root command
     * @return the command line of the root command
     */
    public static CommandLine buildCommandLine(final Class<?> rootCommandClass) {
        final Map<Class<?>, CommandLine> commandLineMap = buildCommandLines();
        linkCommandLines(commandLineMap);
        final CommandLine commandLine = commandLineMap.get(rootCommandClass);
        if (commandLine == null) {
            throw new IllegalStateException("No command line found for " + rootCommandClass);
        }
        return commandLineMap.get(rootCommandClass);
    }
}
