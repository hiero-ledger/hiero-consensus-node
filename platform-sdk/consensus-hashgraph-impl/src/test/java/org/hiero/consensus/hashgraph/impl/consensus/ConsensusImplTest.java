// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.hashgraph.impl.consensus;

import static org.hiero.consensus.hashgraph.impl.consensus.ConsensusUtils.calcMinTimestampForNextEvent;
import static org.hiero.consensus.main.model.ConsensusLayerConstants.MIN_TRANS_TIMESTAMP_INCR_NANOS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.metrics.api.Metrics;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.hashgraph.impl.test.fixtures.consensus.ConsensusOutput;
import org.hiero.consensus.hashgraph.impl.test.fixtures.consensus.TestIntake;
import org.hiero.consensus.hashgraph.impl.test.fixtures.event.generator.StandardGraphGenerator;
import org.hiero.consensus.hashgraph.impl.test.fixtures.event.source.EventSource;
import org.hiero.consensus.hashgraph.impl.test.fixtures.event.source.StandardEventSource;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceWriter;
import org.hiero.consensus.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsensusImplTest {

    @TempDir
    Path testDataDirectory;

    @Test
    void calcMinTimestampForNextEventTest() {
        final Instant lastTransTimestamp = Instant.now();
        final Instant calculatedTimestamp = calcMinTimestampForNextEvent(lastTransTimestamp);
        final Instant lastTransTimestampPlusIncr = lastTransTimestamp.plusNanos(MIN_TRANS_TIMESTAMP_INCR_NANOS);
        assertFalse(
                calculatedTimestamp.isBefore(lastTransTimestampPlusIncr),
                "the timestamp should not be less than lastTransTimestamp + Settings.minTransTimestampIncrNanos");

        final int calculatedTimestampNanos = calculatedTimestamp.getNano();
        assertTrue(
                calculatedTimestampNanos % MIN_TRANS_TIMESTAMP_INCR_NANOS == 0
                        && (calculatedTimestampNanos - lastTransTimestampPlusIncr.getNano())
                                        / MIN_TRANS_TIMESTAMP_INCR_NANOS
                                < 1,
                "the timestamp should be the nearest multiple of minTransTimestampIncr");
    }

    /**
     * Drives a {@link TestIntake} (which wraps a {@link ConsensusImpl}) with a generated event graph, using the
     * same {@link StandardGraphGenerator}/{@link TestIntake} pattern as {@link AncientParentsTest}, with a real
     * {@link Tracer} active, and asserts that {@link Point#EVENT_REACHED_CONSENSUS} is recorded in the
     * decoded trace output.
     */
    @Test
    void reachingConsensusRecordsRoundFormedAndEventReachedConsensus() throws Exception {
        assertTrue(Tracer.ENABLED, "test JVM must run with entente.tracing.enabled=true");

        final long seed = 0;
        final int numNodes = 4;
        final int numEvents = 500;

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();

        final List<EventSource> eventSources = Stream.generate(StandardEventSource::new)
                .map(ses -> (EventSource) ses)
                .limit(numNodes)
                .toList();
        final StandardGraphGenerator generator =
                new StandardGraphGenerator(configuration, metrics, time, seed, eventSources);
        final TestIntake intake = new TestIntake(configuration, metrics, time, generator.getRoster());
        final ConsensusOutput output = intake.getOutput();

        final Path traceFile = testDataDirectory.resolve("trace.bin");
        Tracer.initialize(traceFile, 1024);
        try {
            for (final PlatformEvent event : generator.generateEvents(numEvents)) {
                intake.addEvent(event.copyGossipedData());
            }
        } finally {
            Tracer.shutdown();
        }

        final long totalConsensusEvents = output.getConsensusRounds().stream()
                .mapToLong(round -> round.getConsensusEvents().size())
                .sum();
        assertFalse(output.getConsensusRounds().isEmpty(), "expected at least one round to reach consensus");
        assertTrue(totalConsensusEvents > 0, "expected at least one event to reach consensus");

        final byte[] bytes = Files.readAllBytes(traceFile);
        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        boolean foundEventReachedConsensus = false;
        while (buf.remaining() >= TraceWriter.RECORD_SIZE_BYTES) {
            buf.getLong(); // selfId
            buf.getLong(); // parentId
            final byte code = buf.get();
            if (code == Point.EVENT_REACHED_CONSENSUS.code()) {
                foundEventReachedConsensus = true;
            }
            buf.getLong(); // timestamp
            buf.getLong(); // threadId — record is now 33 bytes
        }
        assertTrue(foundEventReachedConsensus, "expected an EVENT_REACHED_CONSENSUS trace record");
    }
}
