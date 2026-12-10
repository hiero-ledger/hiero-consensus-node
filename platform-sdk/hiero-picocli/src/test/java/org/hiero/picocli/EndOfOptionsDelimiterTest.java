/*
 * Licensed under the Apache License, Version 2.0, see the LICENSE file of this module.
 *
 * Modified by the Hiero project: copied from picocli 4.7.7 (https://github.com/remkop/picocli,
 * tag v4.7.7, commit 5fcd4415a2cf834a12b4cb1e262a007beaa6b4af, src/test/java/picocli/EndOfOptionsDelimiterTest.java)
 * with these changes:
 *  - relocated from package 'picocli' to 'org.hiero.picocli';
 *  - migrated from JUnit 4 and System Rules to JUnit 5 (assertions via JUnit4Assert; system properties are saved and restored
 *    around each test, 'picocli.ansi' is set to 'false');
 *  - AtFileTest.MyResourceBundle copied in as the nested class AtFileMyResourceBundle.
 */
package org.hiero.picocli;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Properties;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.Option;
import org.hiero.picocli.CommandLine.Parameters;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.ListResourceBundle;

import static org.hiero.picocli.JUnit4Assert.*;
import static org.hiero.picocli.CommandLine.Model.UsageMessageSpec.SECTION_KEY_AT_FILE_PARAMETER;
import static org.hiero.picocli.CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST_HEADING;
import static org.hiero.picocli.CommandLine.Model.UsageMessageSpec.SECTION_KEY_END_OF_OPTIONS;
import static org.hiero.picocli.CommandLine.Model.UsageMessageSpec.SECTION_KEY_OPTION_LIST;
import static org.hiero.picocli.CommandLine.Model.UsageMessageSpec.SECTION_KEY_OPTION_LIST_HEADING;

public class EndOfOptionsDelimiterTest {
    private Properties savedSystemProperties;

    @BeforeEach
    public void saveSystemPropertiesAndDisableAnsi() {
        savedSystemProperties = (Properties) System.getProperties().clone();
        System.setProperty("picocli.ansi", "false");
    }

    @AfterEach
    public void restoreSystemProperties() {
        System.setProperties(savedSystemProperties);
    }


    @Test
    public void testEndOfOptionsDelimiter() {
        @Command(name = "A", mixinStandardHelpOptions = true,
                showEndOfOptionsDelimiterInUsageHelp = true,
                description = "... description ...")
        class A {
            @Parameters(arity = "1", description = "The file.")
            private File file;

            @Option(names = {"-x", "--long"}, arity="0..*", description = "Option with multiple params.")
            private String params;
        }

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [-x[=<params>...]] [--] <file>%n" +
                "... description ...%n" +
                "      <file>                 The file.%n" +
                "  -h, --help                 Show this help message and exit.%n" +
                "  -V, --version              Print version information and exit.%n" +
                "  -x, --long[=<params>...]   Option with multiple params.%n" +
                "  --                         This option can be used to separate command-line%n" +
                "                               options from the list of positional parameters.%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpBasic() {
        @Command(name = "myapp", mixinStandardHelpOptions = true,
                showEndOfOptionsDelimiterInUsageHelp = true, description = "Example command.")
        class MyApp {
            @Parameters(description = "A file.")
            File file;
        }

        String actual = new CommandLine(new MyApp()).getUsageMessage();
        String expected = String.format("" +
                "Usage: myapp [-hV] [--] <file>%n" +
                "Example command.%n" +
                "      <file>      A file.%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              This option can be used to separate command-line options from%n" +
                "                    the list of positional parameters.%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpSystemProperties() {
        @Command(name = "myapp", mixinStandardHelpOptions = true,
                showEndOfOptionsDelimiterInUsageHelp = true, description = "Example command.")
        class MyApp {
            @Parameters(description = "A file.") File file;
        }

        System.setProperty("picocli.endofoptions.description", "End of options -- rock!");

        String actual = new CommandLine(new MyApp()).getUsageMessage();
        String expected = String.format("" +
                "Usage: myapp [-hV] [--] <file>%n" +
                "Example command.%n" +
                "      <file>      A file.%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              End of options -- rock!%n" +
                "");
        assertEquals(expected, actual);
    }

    // Copy of AtFileTest.MyResourceBundle from upstream (AtFileTest itself is not copied).
    public static class AtFileMyResourceBundle extends ListResourceBundle {
        protected Object[][] getContents() {
            return new Object[][] {
                    {"picocli.atfile", "hi! I amd the @file description from a file"},
                    {"picocli.atfile.label", "BUNDLE@FILE"},
                    {"picocli.atfile.description", "BUNDLE @FILE DESCRIPTION"},
            };
        }
    }

    public static class MyResourceBundle extends ListResourceBundle {
        protected Object[][] getContents() {
            /** See {@link org.hiero.picocli.CommandLine.Help#END_OF_OPTIONS_OPTION} for the keys. */
            return new Object[][] {
                    {"picocli.endofoptions", "hi! I am the -- end-of-options description from a file"},
                    //{"picocli.endofoptions.description", "BUNDLE -- DESCRIPTION"},
            };
        }
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundleWithoutSystemProps() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundle",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              hi! I am the -- end-of-options description from a file%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundleWithSystemProps() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundle",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        System.setProperty("picocli.endofoptions.description", "EndOfOptions rock!");

        String actual = new CommandLine(new A()).setResourceBundle(new AtFileMyResourceBundle()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              EndOfOptions rock!%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundleWithDescriptionKey() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundle",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        System.setProperty("picocli.endofoptions", "EndOfOptions SHORT KEY!");

        String actual = new CommandLine(new A()).setResourceBundle(new AtFileMyResourceBundle()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              This option can be used to separate command-line options from%n" +
                "                    the list of positional parameters.%n" +
                "");
        assertEquals(expected, actual);
    }

    public static class MyResourceBundleWithLongKey extends ListResourceBundle {
        protected Object[][] getContents() {
            return new Object[][] {
                    //{"picocli.endofoptions", "hi! I am the -- end-of-options description from a file"},
                    {"picocli.endofoptions.description", "BUNDLE -- DESCRIPTION"},
            };
        }
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundle2WithoutSystemProps() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundleWithLongKey",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              BUNDLE -- DESCRIPTION%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundle2WithSystemPropDescriptionKey() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundleWithLongKey",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        System.setProperty("picocli.endofoptions", "EndOfOptions2 DESCRIPTION KEY!"); //ignored

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              BUNDLE -- DESCRIPTION%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpResourceBundle2WithSystemPropLongKey() {
        @Command(name = "A", mixinStandardHelpOptions = true, resourceBundle = "org.hiero.picocli.EndOfOptionsDelimiterTest$MyResourceBundleWithLongKey",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        System.setProperty("picocli.endofoptions.description", "EndOfOptions2 LONG KEY!");

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "  --              EndOfOptions2 LONG KEY!%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testShowEndOfOptionsDelimiterInUsageHelpWithCustomEndOfOptionsDelimiter() {
        @Command(name = "A", mixinStandardHelpOptions = true,
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        String actual = new CommandLine(new A())
                .setEndOfOptionsDelimiter("@+@")
                .getUsageMessage();

        String expected = String.format("" +
                "Usage: A [-hV] [@+@]%n" +
                "... description ...%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "      @+@         This option can be used to separate command-line options from%n" +
                "                    the list of positional parameters.%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testEndOfOptionsListSectionAsFirstOption() {
        @Command(name = "A", mixinStandardHelpOptions = true,
                optionListHeading = "Options:%n",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A { }

        CommandLine commandLine = new CommandLine(new A());
        List<String> helpSectionKeys = commandLine.getHelpSectionKeys();
        List<String> copy = new ArrayList<String>(helpSectionKeys);
        copy.remove(SECTION_KEY_END_OF_OPTIONS);
        copy.add(copy.indexOf(SECTION_KEY_OPTION_LIST), SECTION_KEY_END_OF_OPTIONS);
        commandLine.setHelpSectionKeys(copy);

        String actual = commandLine.getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--]%n" +
                "... description ...%n" +
                "Options:%n" +
                "  --              This option can be used to separate command-line options from%n" +
                "                    the list of positional parameters.%n" +
                "  -h, --help      Show this help message and exit.%n" +
                "  -V, --version   Print version information and exit.%n" +
                "");
        assertEquals(expected, actual);
        //commandLine.usage(System.out);
    }

    @Test
    public void testEndOfOptionsListSectionBeforeOptions() {
        @Command(name = "A", mixinStandardHelpOptions = true,
                optionListHeading = "Options:%n",
                showEndOfOptionsDelimiterInUsageHelp = true, description = "... description ...")
        class A {
            @Parameters(index = "0", arity = "1", description = "Some file.") File file;
            @Parameters(index = "1", description = "Some other file.") File anotherFile;
        }

        CommandLine commandLine = new CommandLine(new A());
        List<String> helpSectionKeys = commandLine.getHelpSectionKeys();
        List<String> copy = new ArrayList<String>(helpSectionKeys);
        copy.remove(SECTION_KEY_END_OF_OPTIONS);
        copy.add(helpSectionKeys.indexOf(SECTION_KEY_OPTION_LIST_HEADING), SECTION_KEY_END_OF_OPTIONS);
        commandLine.setHelpSectionKeys(copy);

        String actual = commandLine.getUsageMessage();
        String expected = String.format("" +
                "Usage: A [-hV] [--] <file> <anotherFile>%n" +
                "... description ...%n" +
                "      <file>          Some file.%n" +
                "      <anotherFile>   Some other file.%n" +
                "  --                  This option can be used to separate command-line options%n" +
                "                        from the list of positional parameters.%n" +
                "Options:%n" +
                "  -h, --help          Show this help message and exit.%n" +
                "  -V, --version       Print version information and exit.%n" +
                "");
        assertEquals(expected, actual);
    }

    @Test
    public void testEndOfOptionsListHeadingShownIfPositionalParamAndNoOptions() {
        @Command(name = "A",
                showEndOfOptionsDelimiterInUsageHelp = true,
                parameterListHeading = "Parameters:%n",
                optionListHeading = "Options:%n",
                description = "... description ...")
        class A {
            @Parameters(description = "Some positional parameter")
            String positional;
        }

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [--] <positional>%n" +
                "... description ...%n" +
                "Parameters:%n" +
                "      <positional>   Some positional parameter%n" +
                "Options:%n" +
                "  --                 This option can be used to separate command-line options%n" +
                "                       from the list of positional parameters.%n"
        );
        assertEquals(expected, actual);
    }

    @Test
    public void testEndOfOptionsAndAtFileUsageWithoutParamsOrOptions() {
        @Command(name = "A",
                showAtFileInUsageHelp = true,
                showEndOfOptionsDelimiterInUsageHelp = true,
                parameterListHeading = "Parameters:%n",
                optionListHeading = "Options:%n",
                description = "... description ...")
        class A { }

        String actual = new CommandLine(new A()).getUsageMessage();
        String expected = String.format("" +
                "Usage: A [--] [@<filename>...]%n" +
                "... description ...%n" +
                "Parameters:%n" +
                "      [@<filename>...]   One or more argument files containing options.%n" +
                "Options:%n" +
                "  --                     This option can be used to separate command-line%n" +
                "                           options from the list of positional parameters.%n" +
                "");
        assertEquals(expected, actual);
    }

}
