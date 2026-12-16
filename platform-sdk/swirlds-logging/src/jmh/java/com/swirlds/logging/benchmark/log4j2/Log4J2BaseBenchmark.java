// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.benchmark.log4j2;

import static com.swirlds.logging.benchmark.config.Constants.CONSOLE_AND_FILE_TYPE;
import static com.swirlds.logging.benchmark.config.Constants.CONSOLE_TYPE;
import static com.swirlds.logging.benchmark.config.Constants.FILE_TYPE;
import static com.swirlds.logging.benchmark.config.Constants.MODE_NOT_ROLLING;
import static com.swirlds.logging.benchmark.config.Constants.MODE_ROLLING;

import com.swirlds.logging.benchmark.config.Constants;
import com.swirlds.logging.benchmark.config.LoggingBenchmarkConfig;
import com.swirlds.logging.benchmark.log4j2.plain.Log4JConfig;
import com.swirlds.logging.benchmark.log4j2.rolling.Log4JRollingConfig;
import com.swirlds.logging.benchmark.util.LogFiles;
import java.util.Objects;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.impl.Log4jContextFactory;
import org.apache.logging.log4j.spi.LoggerContext;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@State(Scope.Benchmark)
public class Log4J2BaseBenchmark {
    private static final String LOGGER_NAME = Constants.LOG4J2 + "Benchmark";

    /**
     * JVM argument that makes log4j use log4j-core. The bridge of the base logger is on the classpath of the
     * benchmarks too. Its provider has the higher priority, so without this argument the bridge takes over log4j.
     */
    protected static final String USE_LOG4J_CORE = "-Dlog4j.provider=org.apache.logging.log4j.core.impl.Log4jProvider";

    @Param({CONSOLE_TYPE, FILE_TYPE, CONSOLE_AND_FILE_TYPE})
    public String loggingType;

    @Param({MODE_NOT_ROLLING, MODE_ROLLING})
    public String mode;

    protected Logger logger;
    protected Log4JRunner logRunner;

    private LoggingBenchmarkConfig<LoggerContext> config;

    @Setup(Level.Trial)
    public void init() {
        if (!(LogManager.getFactory() instanceof Log4jContextFactory)) {
            throw new IllegalStateException(
                    "Expected log4j-core, but log4j uses %s. Run the benchmark in a fork with %s"
                            .formatted(LogManager.getFactory().getClass().getName(), USE_LOG4J_CORE));
        }
        config = Objects.equals(mode, MODE_NOT_ROLLING) ? new Log4JConfig() : new Log4JRollingConfig();
        if (Objects.equals(loggingType, FILE_TYPE)) {
            logger = config.configureFileLogging(LogFiles.provideLogFilePath(Constants.LOG4J2, FILE_TYPE, mode))
                    .getLogger(LOGGER_NAME);
        } else if (Objects.equals(loggingType, CONSOLE_TYPE)) {
            logger = config.configureConsoleLogging().getLogger(LOGGER_NAME);
        } else if (Objects.equals(loggingType, CONSOLE_AND_FILE_TYPE)) {
            logger = config.configureFileAndConsoleLogging(
                            LogFiles.provideLogFilePath(Constants.LOG4J2, CONSOLE_AND_FILE_TYPE, mode))
                    .getLogger(LOGGER_NAME);
        }
        logRunner = new Log4JRunner(logger);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        LogManager.shutdown();
        config.tearDown();
    }
}
