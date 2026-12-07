// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.stream;

import static com.swirlds.base.units.UnitConstants.SECONDS_TO_MILLISECONDS;
import static com.swirlds.logging.legacy.LogMarker.EVENT_STREAM;
import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.metrics.api.Metrics.INFO_CATEGORY;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.Signer;
import org.hiero.consensus.concurrent.NodeThreadNameProvider;
import org.hiero.consensus.event.stream.config.EventConfig;
import org.hiero.consensus.event.stream.internal.HashCalculatorForStream;
import org.hiero.consensus.event.stream.internal.QueueThreadObjectStream;
import org.hiero.consensus.event.stream.internal.QueueThreadObjectStreamConfiguration;
import org.hiero.consensus.event.stream.internal.TimestampStreamFileWriter;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.RunningEventHashOverride;
import org.hiero.consensus.metrics.FunctionGauge;
import org.hiero.consensus.model.event.CesEvent;

/**
 * This class is used for generating event stream files when enableEventStreaming is true, and for calculating
 * runningHash for consensus Events.
 */
public class DefaultConsensusEventStream implements ConsensusEventStream {
    private static final Logger logger = LogManager.getLogger(DefaultConsensusEventStream.class);
    public static final String WRITE_QUEUE = "write-queue";
    public static final String HASH_QUEUE = "hash-queue";

    /**
     * receives consensus events then passes to hashQueueThread and
     * writeQueueThread
     */
    private final MultiStream<CesEvent> multiStream;
    /**
     * check whether this event is the last event before restart
     */
    private final Predicate<CesEvent> isLastEventInFreezeCheck;
    /**
     * receives consensus events from multiStream, then passes to hashCalculator
     */
    private QueueThreadObjectStream<CesEvent> hashQueueThread;
    /**
     * receives consensus events from multiStream, then passes to streamFileWriter
     */
    private QueueThreadObjectStream<CesEvent> writeQueueThread;
    /**
     * receives consensus events from writeQueueThread, serializes consensus events to event stream files
     */
    private TimestampStreamFileWriter<CesEvent> streamFileWriter;
    /**
     * initialHash loaded from signed state. The consensus event stream will use SHA-384 until the stream is retired.
     */
    private Hash initialHash = new Hash(new byte[DigestType.SHA_384.digestLength()], DigestType.SHA_384);
    /**
     * When we freeze the platform, the last event to be written to EventStream file is the last event in the freeze
     * round. The freeze round is defined as the first round with a consensus timestamp after the start of the freeze
     * period.
     */
    private volatile boolean freezePeriodStarted = false;

    private boolean destroyed = false;

    private final RateLimitedLogger eventAfterFreezeLogger;

    /**
     * @param time                     provides wall clock time
     * @param configuration            the platform configuration
     * @param metrics                  the metrics object to register metrics on
     * @param selfId                   the id of this node
     * @param signer                   an object that can sign things
     * @param nodeName                 name of this node
     * @param isLastEventInFreezeCheck a predicate which checks whether this event is the last event before restart
     */
    public DefaultConsensusEventStream(
            @NonNull final Time time,
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final NodeId selfId,
            @NonNull final Signer signer,
            @NonNull final String nodeName,
            @NonNull final Predicate<CesEvent> isLastEventInFreezeCheck) {
        Objects.requireNonNull(time);
        Objects.requireNonNull(configuration);
        Objects.requireNonNull(metrics);
        Objects.requireNonNull(selfId);
        Objects.requireNonNull(signer);
        Objects.requireNonNull(nodeName);
        Objects.requireNonNull(isLastEventInFreezeCheck);

        eventAfterFreezeLogger = new RateLimitedLogger(logger, time, Duration.ofMinutes(1));

        final EventConfig eventConfig = configuration.getConfigData(EventConfig.class);
        final boolean enableEventStreaming = eventConfig.enableEventStreaming();
        final String eventsLogDir = eventConfig.eventsLogDir();
        final long eventsLogPeriod = eventConfig.eventsLogPeriod();
        final int eventStreamQueueCapacity = eventConfig.eventStreamQueueCapacity();

        if (enableEventStreaming) {
            // the directory to which event stream files are written
            final String eventStreamDir = eventsLogDir + "/events_" + nodeName;
            try {
                Files.createDirectories(Paths.get(eventStreamDir));
            } catch (final IOException e) {
                throw new IllegalStateException("Can not create directory for event stream", e);
            }

            streamFileWriter = new TimestampStreamFileWriter<>(
                    eventStreamDir,
                    eventsLogPeriod * SECONDS_TO_MILLISECONDS,
                    signer,
                    // when event streaming is started after reconnect, or at state recovering,
                    // startWriteAtCompleteWindow should be set to be true; when event streaming is started after
                    // restart, it should be set to be false
                    false,
                    EventStreamType.getInstance());

            final NodeThreadNameProvider writeQueueNaming = new NodeThreadNameProvider()
                    .setNodeId(selfId)
                    .setComponent("event-stream")
                    .setThreadName(WRITE_QUEUE);

            writeQueueThread = new QueueThreadObjectStreamConfiguration<CesEvent>(getStaticThreadManager(), WRITE_QUEUE)
                    .setThreadName(writeQueueNaming.generateNextThreadName())
                    .setCapacity(eventStreamQueueCapacity)
                    .setForwardTo(streamFileWriter)
                    .build();
            writeQueueThread.start();
        }

        metrics.getOrCreate(new FunctionGauge.Config<>(
                        INFO_CATEGORY, "eventStreamQueueSize", Integer.class, this::getEventStreamingQueueSize)
                .withDescription("size of the queue from which we take events and write to EventStream file")
                .withUnit("count"));

        metrics.getOrCreate(
                new FunctionGauge.Config<>(INFO_CATEGORY, "hashQueueSize", Integer.class, this::getHashQueueSize)
                        .withDescription("size of the queue from which we take events, calculate Hash and RunningHash")
                        .withUnit("count"));

        // receives consensus events from hashCalculator, calculates and set runningHash for this event
        final RunningHashCalculatorForStream<CesEvent> runningHashCalculator = new RunningHashCalculatorForStream<>();

        // receives consensus events from hashQueueThread, calculates this event's Hash, then passes to
        // runningHashCalculator
        final HashCalculatorForStream<CesEvent> hashCalculator = new HashCalculatorForStream<>(runningHashCalculator);
        final NodeThreadNameProvider hashThreadNaming = new NodeThreadNameProvider()
                .setNodeId(selfId)
                .setComponent("event-stream")
                .setThreadName(HASH_QUEUE);
        hashQueueThread = new QueueThreadObjectStreamConfiguration<CesEvent>(getStaticThreadManager(), HASH_QUEUE)
                .setThreadName(hashThreadNaming.generateNextThreadName())
                .setCapacity(eventStreamQueueCapacity)
                .setForwardTo(hashCalculator)
                .build();
        hashQueueThread.start();

        multiStream = new MultiStream<>(
                enableEventStreaming ? List.of(hashQueueThread, writeQueueThread) : List.of(hashQueueThread));
        multiStream.setRunningHash(initialHash);

        this.isLastEventInFreezeCheck = isLastEventInFreezeCheck;
    }

    /**
     * @param time                     provides wall clock time
     * @param multiStream              the instance which receives consensus events from the transaction handler, then
     *                                 passes to nextStreams
     * @param isLastEventInFreezeCheck a predicate which checks whether this event is the last event before restart
     */
    public DefaultConsensusEventStream(
            @NonNull final Time time,
            @NonNull final MultiStream<CesEvent> multiStream,
            @NonNull final Predicate<CesEvent> isLastEventInFreezeCheck) {
        eventAfterFreezeLogger = new RateLimitedLogger(logger, Objects.requireNonNull(time), Duration.ofMinutes(1));
        this.multiStream = Objects.requireNonNull(multiStream);
        multiStream.setRunningHash(initialHash);
        this.isLastEventInFreezeCheck = Objects.requireNonNull(isLastEventInFreezeCheck);
    }

    /**
     * Closes the multistream.
     * <p>
     * IMPORTANT: For unit test purposes only.
     */
    public void stop() {
        destroy();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        // the hash thread is stopped last, closing the file waits for the running hash it computes
        if (writeQueueThread != null && writeQueueThread.isAlive()) {
            writeQueueThread.stop();
        }
        if (streamFileWriter != null) {
            streamFileWriter.close();
        }
        if (hashQueueThread != null && hashQueueThread.isAlive()) {
            hashQueueThread.stop();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addEvents(@NonNull final List<CesEvent> events) {
        events.forEach(event -> {
            if (!freezePeriodStarted) {
                multiStream.addObject(event);
                if (isLastEventInFreezeCheck.test(event)) {
                    freezePeriodStarted = true;
                    logger.info(
                            EVENT_STREAM.getMarker(),
                            "ConsensusTimestamp of the last Event to be written into file before restarting: {}",
                            event::getTimestamp);
                    multiStream.close();
                }
            } else {
                eventAfterFreezeLogger.warn(
                        EVENT_STREAM.getMarker(),
                        "Event {} dropped after freezePeriodStarted!",
                        event.getPlatformEvent().getDescriptor());
            }
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void legacyHashOverride(@NonNull final RunningEventHashOverride runningEventHashOverride) {
        try {
            if (hashQueueThread != null) {
                hashQueueThread.pause();
            }
            if (writeQueueThread != null) {
                writeQueueThread.pause();
            }
        } catch (final InterruptedException e) {
            logger.error(EXCEPTION.getMarker(), "Failed to pause queue threads", e);
            Thread.currentThread().interrupt();
        }

        if (streamFileWriter != null) {
            streamFileWriter.setStartWriteAtCompleteWindow(runningEventHashOverride.isReconnect());
        }

        initialHash = new Hash(runningEventHashOverride.legacyRunningEventHash());
        logger.info(EVENT_STREAM.getMarker(), "EventStreamManager::updateRunningHash: {}", initialHash);
        multiStream.setRunningHash(initialHash);

        if (hashQueueThread != null) {
            hashQueueThread.resume();
        }
        if (writeQueueThread != null) {
            writeQueueThread.resume();
        }
    }

    /**
     * returns current size of working queue for calculating hash and runningHash
     *
     * @return current size of working queue for calculating hash and runningHash
     */
    private int getHashQueueSize() {
        return hashQueueThread == null ? 0 : hashQueueThread.getQueue().size();
    }

    /**
     * returns current size of working queue for writing to event stream files
     *
     * @return current size of working queue for writing to event stream files
     */
    private int getEventStreamingQueueSize() {
        return writeQueueThread == null ? 0 : writeQueueThread.getQueue().size();
    }
}
