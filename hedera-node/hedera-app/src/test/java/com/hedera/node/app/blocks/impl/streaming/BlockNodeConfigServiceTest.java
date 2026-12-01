// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeConfiguration;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.BlockNodeConnectionConfig;
import com.hedera.pbj.runtime.ParseException;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.hiero.base.file.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlockNodeConfigServiceTest extends BlockNodeCommunicationTestBase {

    private static final VarHandle watchServiceRefHandle;
    private static final VarHandle isActiveHandle;
    private static final VarHandle latestConfigRefHandle;
    private static final VarHandle configVersionCounterHandle;
    private static final MethodHandle loadConfigurationHandle;
    private static final MethodHandle parseStrictlyHandle;

    static {
        try {
            final Lookup lookup = MethodHandles.privateLookupIn(BlockNodeConfigService.class, MethodHandles.lookup());

            isActiveHandle = lookup.findVarHandle(BlockNodeConfigService.class, "isActive", AtomicBoolean.class);
            watchServiceRefHandle =
                    lookup.findVarHandle(BlockNodeConfigService.class, "watchServiceRef", AtomicReference.class);
            latestConfigRefHandle =
                    lookup.findVarHandle(BlockNodeConfigService.class, "latestConfigRef", AtomicReference.class);
            configVersionCounterHandle =
                    lookup.findVarHandle(BlockNodeConfigService.class, "configVersionCounter", AtomicInteger.class);

            final Method loadConfiguration = BlockNodeConfigService.class.getDeclaredMethod("loadConfiguration");
            loadConfiguration.setAccessible(true);
            loadConfigurationHandle = lookup.unreflect(loadConfiguration);

            final Method parseStrictly = BlockNodeConfigService.class.getDeclaredMethod("parseStrictly", byte[].class);
            parseStrictly.setAccessible(true);
            parseStrictlyHandle = lookup.unreflect(parseStrictly);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final String BLOCK_NODES_FILE_NAME = "block-nodes.json";

    @TempDir
    private Path configDir;

    private ConfigProvider configProvider;
    private BlockNodeConfigService configService;
    private LogCaptor logCaptor;
    private BlockNodeConnectionConfig bncConfig;

    @BeforeEach
    void beforeEach() {
        logCaptor = new LogCaptor(LogManager.getLogger(BlockNodeConfigService.class));
        bncConfig = mock(BlockNodeConnectionConfig.class);
        configProvider = mock(ConfigProvider.class);
        final VersionedConfiguration versionedConfiguration = mock(VersionedConfiguration.class);

        lenient().when(bncConfig.blockNodeConnectionFileDir()).thenReturn(configDir.toString());
        lenient().when(bncConfig.defaultMessageHardLimitBytes()).thenReturn(37748736L);
        lenient().when(configProvider.getConfiguration()).thenReturn(versionedConfiguration);
        lenient()
                .when(versionedConfiguration.getConfigData(BlockNodeConnectionConfig.class))
                .thenReturn(bncConfig);

        configService = new BlockNodeConfigService(configProvider);
    }

    @AfterEach
    void afterEach() {
        logCaptor.stopCapture();
        if (configService != null) {
            configService.shutdown();
        }
    }

    @Test
    void testStart_alreadyStarted() {
        assertThat(watchServiceRef()).hasNullValue();

        // set the isActive flag to true
        isActive().set(true);

        // the start should exit fast because isActive is already set to true
        configService.start();

        // since the service is already "started" the watcher will not be initialized
        assertThat(watchServiceRef()).hasNullValue();
    }

    @Test
    void testStart_initLoadFailure() throws IOException {
        writeConfig("bad!!!");

        assertThat(watchServiceRef()).hasNullValue();

        configService.start();

        // a bad config was initially loaded so the latest config should be null but the watcher should still be created
        assertThat(latestConfigRef()).hasNullValue();
        assertThat(watchServiceRef()).doesNotHaveNullValue();
    }

    @Test
    void testStart_watcherFailure() throws Exception {
        try (final MockedStatic<FileUtils> mockedFileUtils = mockStatic(FileUtils.class)) {
            final Path configDirectory = mock(Path.class);
            final FileSystem fileSystem = mock(FileSystem.class);
            when(configDirectory.getFileSystem()).thenReturn(fileSystem);
            doThrow(new IOException("why do things break all the time?"))
                    .when(fileSystem)
                    .newWatchService();
            mockedFileUtils.when(() -> FileUtils.getAbsolutePath(anyString())).thenReturn(configDirectory);

            configService = new BlockNodeConfigService(configProvider);
            configService.start();

            // since the watcher creation failed, the service should not be active and no watcher ref should be set
            assertThat(isActive()).isFalse();
            assertThat(watchServiceRef()).hasNullValue();

            verify(fileSystem).newWatchService();
        }
    }

    @Test
    void testStart() throws Exception {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        configService.start();

        assertThat(isActive()).isTrue();
        assertThat(watchServiceRef()).doesNotHaveNullValue();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.versionNumber()).isEqualTo(1L);
        assertThat(config.configs()).hasSize(1);
        final BlockNodeConfiguration nodeConfig = config.configs().getFirst();
        assertThat(nodeConfig).isNotNull();
        assertThat(nodeConfig.address()).isEqualTo("localhost");
        assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
        assertThat(nodeConfig.priority()).isEqualTo(1);
    }

    @Test
    void testShutdown_alreadyStopped() {
        final WatchService watchService = mock(WatchService.class);
        watchServiceRef().set(watchService); // set the watch service so we can confirm the early exit from #stop
        isActive().set(false);

        configService.shutdown();

        assertThat(isActive()).isFalse();
        assertThat(watchServiceRef()).doesNotHaveNullValue().hasValue(watchService);
    }

    @Test
    void testShutdown_watcherCloseFailure() throws Exception {
        final WatchService watchService = mock(WatchService.class);
        doThrow(new IOException("why am I such a failure?")).when(watchService).close();

        watchServiceRef().set(watchService);
        isActive().set(true);

        configService.shutdown();

        verify(watchService).close();

        // regardless of the WatchService#close failure, the active flag should be set to false and the WatchService
        // reference should be cleared
        assertThat(isActive()).isFalse();
        assertThat(watchServiceRef()).hasNullValue();
    }

    @Test
    void testShutdown() throws Exception {
        final WatchService watchService = mock(WatchService.class);
        final VersionedBlockNodeConfigurationSet config = new VersionedBlockNodeConfigurationSet(1, List.of());

        watchServiceRef().set(watchService);
        latestConfigRef().set(config);
        configVersionCounter().set(1);
        isActive().set(true);

        configService.shutdown();

        verify(watchService).close();

        assertThat(watchServiceRef()).hasNullValue();
        assertThat(latestConfigRef()).hasNullValue();
        // a shutdown is treated as a config change since the config is removed, thus the counter is incremented
        assertThat(configVersionCounter()).hasValue(2);
    }

    @Test
    void testLatestConfig() {
        final AtomicReference<VersionedBlockNodeConfigurationSet> latestConfigRef = latestConfigRef();
        final VersionedBlockNodeConfigurationSet config = new VersionedBlockNodeConfigurationSet(1, List.of());
        latestConfigRef.set(config);

        assertThat(configService.latestConfiguration()).isNotNull().isEqualTo(config);
    }

    @Test
    void testLoadConfiguration_pathNotExists() throws Throwable {
        // don't write a configuration file
        invoke_loadConfiguration();

        // since there is no configuration file, there should be no configuration set
        assertThat(latestConfigRef()).hasNullValue();
    }

    @Test
    void testLoadConfiguration_parseFailure() throws Throwable {
        writeConfig("""
                [{]
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        // since the config file is bad, there should be no configuration set
        assertThat(latestConfigRef()).hasNullValue();
    }

    @Test
    void testLoadConfiguration_singleNodeParseFailure() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": -1
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.versionNumber()).isEqualTo(1L);
        assertThat(config.configs()).hasSize(1);
        final BlockNodeConfiguration nodeConfig = config.configs().getFirst();
        assertThat(nodeConfig).isNotNull();
        assertThat(nodeConfig.address()).isEqualTo("localhost");
        assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
        assertThat(nodeConfig.priority()).isEqualTo(1);
    }

    @Test
    void testLoadConfiguration_unknownFieldsIgnored() throws Throwable {
        // Forward-compat: unknown/removed fields must not fail the parse.
        writeConfig("""
                {
                    "topLevelUnknownField": 42,
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1,
                            "futureFieldFromNewerVersion": "ignored"
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.versionNumber()).isEqualTo(1L);
        assertThat(config.configs()).hasSize(1);
        final BlockNodeConfiguration nodeConfig = config.configs().getFirst();
        assertThat(nodeConfig.address()).isEqualTo("localhost");
        assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
        assertThat(nodeConfig.priority()).isEqualTo(1);
    }

    private static final String THREE_NODE_CONFIG = """
            {
              "nodes": [
                {
                  "address": "localhost",
                  "streamingPort": 9997,
                  "priority": 1
                },
                {
                  "address": "localhost",
                  "streamingPort": 9998,
                  "priority": 2
                },
                {
                  "address": "localhost",
                  "streamingPort": 9999,
                  "priority": 3,
                  "futureFieldFromNewerVersion": "ignored"
                }
              ]
            }
            """;

    private static Stream<Arguments> truncatedConfigs() {
        final int secondNodeEnd = THREE_NODE_CONFIG.indexOf('}', THREE_NODE_CONFIG.indexOf("9998")) + 1;
        return Stream.of(
                Arguments.of("open brace only", "{"),
                Arguments.of("open nodes array", "{\n  \"nodes\": ["),
                Arguments.of("ends after second node", THREE_NODE_CONFIG.substring(0, secondNodeEnd)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("truncatedConfigs")
    void testLoadConfiguration_truncatedFileKeepsCurrentConfig(final String label, final String truncated)
            throws Throwable {
        // the full file, including a field this version does not know, loads
        writeConfig(THREE_NODE_CONFIG);
        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet loaded = configService.latestConfiguration();
        assertThat(loaded).isNotNull();
        assertThat(loaded.versionNumber()).isEqualTo(1L);
        assertThat(loaded.configs())
                .extracting(BlockNodeConfiguration::streamingPort)
                .containsExactlyInAnyOrder(9997, 9998, 9999);

        // a reload that sees only part of a file being written must not replace the loaded configuration
        writeConfig(truncated);
        invoke_loadConfiguration();

        assertThat(configService.latestConfiguration()).isSameAs(loaded);
        assertThat(configVersionCounter()).hasValue(1);
        assertThat(logCaptor.warnLogs())
                .anyMatch(line -> line.contains("Failed to read block node configuration from"));
    }

    @Test
    void testLoadConfiguration_byteOrderMarkIgnored() throws Throwable {
        writeConfig("\uFEFF" + THREE_NODE_CONFIG);
        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet loaded = configService.latestConfiguration();
        assertThat(loaded).isNotNull();
        assertThat(loaded.configs())
                .extracting(BlockNodeConfiguration::streamingPort)
                .containsExactlyInAnyOrder(9997, 9998, 9999);
    }

    @Test
    void testParseStrictly_everyTruncationRejected() throws Throwable {
        final String full = THREE_NODE_CONFIG.strip();
        assertThat(invoke_parseStrictly(full)).isNotNull();

        for (int length = 0; length < full.length(); length++) {
            final String truncated = full.substring(0, length);
            assertThatThrownBy(() -> invoke_parseStrictly(truncated))
                    .as("file truncated to %d characters", length)
                    .isInstanceOfAny(ParseException.class, CancellationException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"nodes\": [],}", "{\"nodes\": [}", "{\"nodes\": []} {}"})
    void testParseStrictly_syntaxErrorNamesPosition(final String json) {
        assertThatThrownBy(() -> invoke_parseStrictly(json))
                .isInstanceOf(CancellationException.class)
                .hasMessageMatching("line \\d+:\\d+ .+");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{\"address\": \"localhost\"}]", "1", "\"nodes\"", "true", "null"})
    void testParseStrictly_topLevelValueMustBeAnObject(final String json) {
        assertThatThrownBy(() -> invoke_parseStrictly(json))
                .isInstanceOf(ParseException.class)
                .hasMessage("The configuration must be a JSON object");
    }

    @Test
    void testLoadConfiguration_emptyConfigs() throws Throwable {
        // write an empty config file
        writeConfig("""
                {
                    "nodes": [
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.versionNumber()).isEqualTo(1L);
        assertThat(config.configs()).isEmpty();
    }

    @Test
    void testLoadConfiguration_noSuccessfulConfigsFound() throws Throwable {
        // start with a good configuration
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet initialConfig = configService.latestConfiguration();
        assertThat(initialConfig).isNotNull();
        assertThat(initialConfig.versionNumber()).isEqualTo(1L);
        assertThat(initialConfig.configs()).hasSize(2);
        assertThat(configVersionCounter()).hasValue(1);

        for (final BlockNodeConfiguration nodeConfig : initialConfig.configs()) {
            if (nodeConfig.streamingPort() == 9999) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
                assertThat(nodeConfig.priority()).isEqualTo(1);
            } else if (nodeConfig.streamingPort() == 9998) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9998);
                assertThat(nodeConfig.priority()).isEqualTo(2);
            } else {
                fail("Unexpected configuration found:" + nodeConfig);
            }
        }

        // break both configs and try to reload
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": -10,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": -11,
                            "priority": 2
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        // since all configurations are broken, the configuration as a whole is rejected and thus the latest
        // configuration should not be changed
        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull().isEqualTo(initialConfig);
        assertThat(configVersionCounter()).hasValue(1);
    }

    @Test
    void testLoadConfiguration_duplicateConfigsFound() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 3
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNull();
        assertThat(configVersionCounter()).hasValue(0); // no config is loaded
    }

    @Test
    void testLoadConfiguration() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.versionNumber()).isEqualTo(1L);
        assertThat(config.configs()).hasSize(2);

        for (final BlockNodeConfiguration nodeConfig : config.configs()) {
            if (nodeConfig.streamingPort() == 9999) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
                assertThat(nodeConfig.priority()).isEqualTo(1);
            } else if (nodeConfig.streamingPort() == 9998) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9998);
                assertThat(nodeConfig.priority()).isEqualTo(2);
            } else {
                fail("Unexpected configuration found:" + nodeConfig);
            }
        }
    }

    @Test
    void testConfigWatcher_onCreate() throws Exception {
        // don't write an initial configuration
        configService.start();

        final VersionedBlockNodeConfigurationSet initialConfig = configService.latestConfiguration();
        assertThat(initialConfig).isNull();

        // create a new configuration file
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        final long waitingMillisStart = System.currentTimeMillis();
        VersionedBlockNodeConfigurationSet updatedConfig = configService.latestConfiguration();

        // wait for the new configuration to be detected and loaded
        while (updatedConfig == null) {
            if ((System.currentTimeMillis() - waitingMillisStart) >= 10_000) {
                fail("Waited 10 seconds for configuration update, but it never happened");
            }

            Thread.sleep(100);
            updatedConfig = configService.latestConfiguration();
        }

        final BlockNodeConfiguration updatedConfigNode1 =
                updatedConfig.configs().getFirst();
        assertThat(updatedConfigNode1).isNotNull();
        assertThat(updatedConfigNode1.address()).isEqualTo("localhost");
        assertThat(updatedConfigNode1.streamingPort()).isEqualTo(9999);
        assertThat(updatedConfigNode1.priority()).isEqualTo(1);
    }

    @Test
    void testConfigWatcher_onUpdate() throws Exception {
        // create initial configuration
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        configService.start();

        final VersionedBlockNodeConfigurationSet initialConfig = configService.latestConfiguration();
        assertThat(initialConfig).isNotNull();
        assertThat(initialConfig.versionNumber()).isEqualTo(1L);

        final BlockNodeConfiguration initialConfigNode1 =
                initialConfig.configs().getFirst();
        assertThat(initialConfigNode1).isNotNull();
        assertThat(initialConfigNode1.address()).isEqualTo("localhost");
        assertThat(initialConfigNode1.streamingPort()).isEqualTo(9999);
        assertThat(initialConfigNode1.priority()).isEqualTo(1);

        // update the configuration
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        }
                    ]
                }
                """);

        long waitingMillisStart = System.currentTimeMillis();
        VersionedBlockNodeConfigurationSet updatedConfig = configService.latestConfiguration();

        // wait for the new configuration to be detected and loaded
        while (updatedConfig == null || updatedConfig.versionNumber() <= initialConfig.versionNumber()) {
            if ((System.currentTimeMillis() - waitingMillisStart) >= 10_000) {
                fail("Waited 10 seconds for configuration update, but it never happened");
            }

            Thread.sleep(100);
            updatedConfig = configService.latestConfiguration();
        }

        for (final BlockNodeConfiguration nodeConfig : updatedConfig.configs()) {
            if (nodeConfig.streamingPort() == 9999) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9999);
                assertThat(nodeConfig.priority()).isEqualTo(1);
            } else if (nodeConfig.streamingPort() == 9998) {
                assertThat(nodeConfig).isNotNull();
                assertThat(nodeConfig.address()).isEqualTo("localhost");
                assertThat(nodeConfig.streamingPort()).isEqualTo(9998);
                assertThat(nodeConfig.priority()).isEqualTo(2);
            } else {
                fail("Unexpected configuration found:" + nodeConfig);
            }
        }

        // update the configuration again to clear out the contents
        writeConfig("""
                {
                    "nodes": [
                    ]
                }
                """);

        waitingMillisStart = System.currentTimeMillis();
        VersionedBlockNodeConfigurationSet updatedConfig2 = configService.latestConfiguration();

        // wait for the new configuration to be detected and loaded
        while (updatedConfig2 == null || updatedConfig2.versionNumber() <= updatedConfig.versionNumber()) {
            if ((System.currentTimeMillis() - waitingMillisStart) >= 10_000) {
                fail("Waited 10 seconds for configuration update, but it never happened");
            }

            Thread.sleep(100);
            updatedConfig2 = configService.latestConfiguration();
        }

        assertThat(updatedConfig2).isNotNull();
        assertThat(updatedConfig2.versionNumber()).isGreaterThan(updatedConfig.versionNumber());
        assertThat(updatedConfig2.configs()).isEmpty();
    }

    @Test
    void testConfigWatcher_onDelete() throws Exception {
        // create initial configuration
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        configService.start();

        final VersionedBlockNodeConfigurationSet initialConfig = configService.latestConfiguration();
        assertThat(initialConfig).isNotNull();
        assertThat(initialConfig.versionNumber()).isEqualTo(1L);

        // delete the config file
        final Path filePath = configDir.resolve(BLOCK_NODES_FILE_NAME);
        assertThat(Files.deleteIfExists(filePath)).isTrue();

        final long waitingMillisStart = System.currentTimeMillis();
        VersionedBlockNodeConfigurationSet postDeleteConfig = configService.latestConfiguration();
        assertThat(postDeleteConfig).isNotNull();

        // wait for the configuration deletion to be detected
        while (initialConfig.versionNumber() >= postDeleteConfig.versionNumber()) {
            if ((System.currentTimeMillis() - waitingMillisStart) >= 10_000) {
                fail("Waited 10 seconds for configuration update, but it never happened");
            }

            Thread.sleep(100);
            postDeleteConfig = configService.latestConfiguration();
            assertThat(postDeleteConfig).isNotNull();
        }

        assertThat(postDeleteConfig).isNotNull();
        assertThat(postDeleteConfig.configs()).isEmpty();

        // add the configuration back and make sure it is loaded successfully
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1
                        }
                    ]
                }
                """);

        VersionedBlockNodeConfigurationSet postCreateConfig = configService.latestConfiguration();
        assertThat(postCreateConfig).isNotNull();

        // wait for the configuration update to be detected
        while (postCreateConfig.versionNumber() <= postDeleteConfig.versionNumber()) {
            if ((System.currentTimeMillis() - waitingMillisStart) >= 10_000) {
                fail("Waited 10 seconds for configuration update, but it never happened");
            }

            Thread.sleep(100);
            postCreateConfig = configService.latestConfiguration();
            assertThat(postCreateConfig).isNotNull();
        }

        // the previous delete operation increments the version counter, so once the new config is updated its version
        // will be set to 3 instead of 2
        assertThat(postCreateConfig.versionNumber()).isGreaterThan(postDeleteConfig.versionNumber());
    }

    @Test
    void testConfigWatcher_watchServiceClosed() throws Exception {
        try (final MockedStatic<FileUtils> mockedFileUtils = mockStatic(FileUtils.class)) {
            final Path configDirectory = mock(Path.class);
            final FileSystem fileSystem = mock(FileSystem.class);
            final WatchService watchService = mock(WatchService.class);
            when(configDirectory.getFileSystem()).thenReturn(fileSystem);
            when(fileSystem.newWatchService()).thenReturn(watchService);
            doThrow(new ClosedWatchServiceException()).when(watchService).take();

            final CountDownLatch latch = new CountDownLatch(1);
            doAnswer(_ -> {
                        latch.countDown();
                        return null;
                    })
                    .when(watchService)
                    .close();

            mockedFileUtils.when(() -> FileUtils.getAbsolutePath(anyString())).thenReturn(configDirectory);

            configService = new BlockNodeConfigService(configProvider);
            configService.start();

            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();

            // since the watcher creation failed, the service should not be active and no watcher ref should be set
            assertThat(isActive()).isFalse();
            assertThat(watchServiceRef()).hasNullValue();

            verify(fileSystem).newWatchService();
            verify(watchService).take();
            verify(watchService).close();
        }
    }

    @Test
    void testConfigWatcher_randomError() throws Exception {
        try (final MockedStatic<FileUtils> mockedFileUtils = mockStatic(FileUtils.class)) {
            final Path configDirectory = mock(Path.class);
            final FileSystem fileSystem = mock(FileSystem.class);
            final WatchService watchService = mock(WatchService.class);
            final WatchKey watchKey = mock(WatchKey.class);
            lenient().when(watchKey.pollEvents()).thenReturn(List.of());
            lenient().when(watchKey.reset()).thenReturn(true);
            when(configDirectory.getFileSystem()).thenReturn(fileSystem);
            when(fileSystem.newWatchService()).thenReturn(watchService);

            final AtomicBoolean isFirstTime = new AtomicBoolean(true);
            final CountDownLatch latch = new CountDownLatch(1);
            final CountDownLatch releaseWatcher = new CountDownLatch(1);
            doAnswer(_ -> {
                        if (isFirstTime.compareAndSet(true, false)) {
                            // only throw an exception on the first attempt
                            throw new RuntimeException("this isn't how it all ends");
                        }

                        // A second take proves the watcher recovered; hold it still during verification.
                        latch.countDown();
                        releaseWatcher.await();
                        return watchKey;
                    })
                    .when(watchService)
                    .take();

            mockedFileUtils.when(() -> FileUtils.getAbsolutePath(anyString())).thenReturn(configDirectory);

            try {
                configService = new BlockNodeConfigService(configProvider);
                configService.start();

                assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();

                // There was a non-fatal error, and the recovered watcher is waiting for another event.
                assertThat(isActive()).isTrue();
                assertThat(watchServiceRef()).doesNotHaveNullValue();

                verify(fileSystem).newWatchService();
                verify(watchService, times(2)).take();
                verifyNoMoreInteractions(watchService);
            } finally {
                configService.shutdown();
                releaseWatcher.countDown();
            }
        }
    }

    @Test
    void testConfigWatcher_keyResetFailed() throws Exception {
        try (final MockedStatic<FileUtils> mockedFileUtils = mockStatic(FileUtils.class)) {
            final Path configDirectory = mock(Path.class);
            final FileSystem fileSystem = mock(FileSystem.class);
            final WatchService watchService = mock(WatchService.class);
            final WatchKey watchKey = mock(WatchKey.class);
            when(watchKey.pollEvents()).thenReturn(List.of());
            when(watchKey.reset()).thenReturn(false);
            when(watchService.take()).thenReturn(watchKey);
            when(configDirectory.getFileSystem()).thenReturn(fileSystem);
            when(fileSystem.newWatchService()).thenReturn(watchService);

            final CountDownLatch latch = new CountDownLatch(1);
            doAnswer(_ -> {
                        latch.countDown();
                        return null;
                    })
                    .when(watchService)
                    .close();

            mockedFileUtils.when(() -> FileUtils.getAbsolutePath(anyString())).thenReturn(configDirectory);

            configService = new BlockNodeConfigService(configProvider);
            configService.start();

            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();

            // there was a fatal error so the service should be stopped and the watcher removed
            assertThat(isActive()).isFalse();
            assertThat(watchServiceRef()).hasNullValue();

            verify(fileSystem).newWatchService();
            verify(watchService).take();
            verify(watchService).close();
            verify(watchKey).reset();
            verifyNoMoreInteractions(watchService);
        }
    }

    @Test
    void testLoadConfiguration_perApiTls() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9443,
                            "servicePort": 9080,
                            "priority": 1,
                            "streamingTls": {
                                "enabled": true,
                                "certificateSha384": "%s"
                            }
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9444,
                            "servicePort": 9445,
                            "priority": 2,
                            "streamingTls": { "enabled": true },
                            "serviceTls": { "enabled": true }
                        }
                    ]
                }
                """.formatted("a".repeat(96)));

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.configs()).hasSize(2);

        final BlockNodeConfiguration publishOnly = config.configs().stream()
                .filter(c -> c.streamingPort() == 9443)
                .findFirst()
                .orElseThrow();
        assertThat(publishOnly.streamingTls().enabled()).isTrue();
        assertThat(publishOnly.streamingTls().certificateSha384()).hasSize(48);
        assertThat(publishOnly.serviceTls().enabled()).isFalse();

        final BlockNodeConfiguration allApis = config.configs().stream()
                .filter(c -> c.streamingPort() == 9444)
                .findFirst()
                .orElseThrow();
        assertThat(allApis.streamingTls().enabled()).isTrue();
        assertThat(allApis.streamingTls().certificateSha384()).isNull();
        assertThat(allApis.serviceTls().enabled()).isTrue();
    }

    @Test
    void testLoadConfiguration_invalidTlsSkipsOnlyThatNode() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 1,
                            "streamingTls": {
                                "enabled": false,
                                "certificateSha384": "%s"
                            }
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        }
                    ]
                }
                """.formatted("a".repeat(96)));

        invoke_loadConfiguration();

        // the node with a fingerprint but no TLS is contradictory and is skipped; its sibling still loads
        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.configs()).hasSize(1);
        assertThat(config.configs().getFirst().streamingPort()).isEqualTo(9998);
    }

    @Test
    void testLoadConfiguration_omittedServicePortInheritsStreamingTls() throws Throwable {
        // Only streamingTls is declared and servicePort is omitted, so both APIs land on 8443. The service client
        // must not be left dialling that TLS listener in plaintext.
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "priority": 1,
                            "streamingTls": { "enabled": true }
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.configs()).hasSize(1);
        final BlockNodeConfiguration nodeConfig = config.configs().getFirst();
        assertThat(nodeConfig.servicePort()).isEqualTo(nodeConfig.streamingPort());
        assertThat(nodeConfig.serviceTls().enabled()).isTrue();
    }

    @Test
    void testLoadConfiguration_sharedPortWithTwoDifferentTlsConfigsSkipsOnlyThatNode() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "priority": 1,
                            "streamingTls": { "enabled": true, "certificateSha384": "%s" },
                            "serviceTls": { "enabled": true, "certificateSha384": "%s" }
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9998,
                            "priority": 2
                        }
                    ]
                }
                """.formatted("a".repeat(96), "b".repeat(96)));

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.configs()).hasSize(1);
        assertThat(config.configs().getFirst().streamingPort()).isEqualTo(9998);
    }

    @Test
    void testLoadConfiguration_explicitlyDisabledServiceTlsOnSharedPortIsOverriddenWithWarning() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "priority": 1,
                            "streamingTls": { "enabled": true },
                            "serviceTls": { "enabled": false }
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final VersionedBlockNodeConfigurationSet config = configService.latestConfiguration();
        assertThat(config).isNotNull();
        assertThat(config.configs()).hasSize(1);
        final BlockNodeConfiguration nodeConfig = config.configs().getFirst();
        assertThat(nodeConfig.streamingTls().enabled()).isTrue();
        assertThat(nodeConfig.serviceTls().enabled()).isTrue();
        assertThat(logCaptor.warnLogs())
                .anyMatch(line -> line.contains("[localhost:8443]")
                        && line.contains("service API explicitly disables TLS")
                        && line.contains("TLS applies to both"));
    }

    @Test
    void testLoadConfiguration_streamingTakesServiceTlsOnSharedPort() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "priority": 1,
                            "serviceTls": { "enabled": true }
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        final BlockNodeConfiguration nodeConfig =
                configService.latestConfiguration().configs().getFirst();
        assertThat(nodeConfig.streamingTls().enabled()).isTrue();
        assertThat(nodeConfig.serviceTls().enabled()).isTrue();
        assertThat(logCaptor.infoLogs())
                .anyMatch(line -> line.contains("[localhost:8443]")
                        && line.contains("applying the service API's TLS settings to both"));
    }

    @Test
    void testLoadConfiguration_logsWhenServiceTlsIsInherited() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "priority": 1,
                            "streamingTls": { "enabled": true }
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        assertThat(logCaptor.infoLogs())
                .anyMatch(line -> line.contains("[localhost:8443]")
                        && line.contains("applying the streaming API's TLS settings to both"));
        assertThat(logCaptor.warnLogs()).noneMatch(line -> line.contains("explicitly disables TLS"));
    }

    @Test
    void testLoadConfiguration_doesNotLogInheritanceForDistinctPortsOrPlaintext() throws Throwable {
        writeConfig("""
                {
                    "nodes": [
                        {
                            "address": "localhost",
                            "streamingPort": 8443,
                            "servicePort": 8080,
                            "priority": 1,
                            "streamingTls": { "enabled": true }
                        },
                        {
                            "address": "localhost",
                            "streamingPort": 9999,
                            "priority": 2
                        }
                    ]
                }
                """);

        invoke_loadConfiguration();

        assertThat(configService.latestConfiguration().configs()).hasSize(2);
        assertThat(logCaptor.infoLogs()).noneMatch(line -> line.contains("TLS settings to both"));
        assertThat(logCaptor.warnLogs()).noneMatch(line -> line.contains("explicitly disables TLS"));
    }

    // Utilities =========

    void invoke_loadConfiguration() throws Throwable {
        loadConfigurationHandle.invoke(configService);
    }

    static Object invoke_parseStrictly(final String json) throws Throwable {
        return parseStrictlyHandle.invoke(json.getBytes(StandardCharsets.UTF_8));
    }

    void writeConfig(final String config) throws IOException {
        final Path filePath = configDir.resolve(BLOCK_NODES_FILE_NAME);
        Files.writeString(filePath, config);
    }

    AtomicInteger configVersionCounter() {
        return (AtomicInteger) configVersionCounterHandle.get(configService);
    }

    AtomicBoolean isActive() {
        return (AtomicBoolean) isActiveHandle.get(configService);
    }

    @SuppressWarnings("unchecked")
    AtomicReference<WatchService> watchServiceRef() {
        return (AtomicReference<WatchService>) watchServiceRefHandle.get(configService);
    }

    @SuppressWarnings("unchecked")
    AtomicReference<VersionedBlockNodeConfigurationSet> latestConfigRef() {
        return (AtomicReference<VersionedBlockNodeConfigurationSet>) latestConfigRefHandle.get(configService);
    }
}
