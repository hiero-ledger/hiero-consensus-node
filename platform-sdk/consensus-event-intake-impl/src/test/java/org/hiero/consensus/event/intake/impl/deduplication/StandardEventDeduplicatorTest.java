// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl.deduplication;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.test.fixtures.event.TestingEventBuilder;
import org.hiero.consensus.test.fixtures.Randotron;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceWriter;
import org.hiero.consensus.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StandardEventDeduplicatorTest {

    @Test
    void nonDuplicateEventRecordsEventDedupedTracePoint(@TempDir final Path tempDir) throws IOException {
        assertTrue(Tracer.ENABLED);

        final IntakeEventCounter counter = mock(IntakeEventCounter.class);
        final StandardEventDeduplicator deduplicator = new StandardEventDeduplicator(new NoOpMetrics(), counter);

        final Randotron random = Randotron.create();
        final PlatformEvent event = new TestingEventBuilder(random)
                .setCreatorId(NodeId.of(7L))
                .setBirthRound(42L)
                .build();

        final Path traceFile = tempDir.resolve("trace.bin");
        Tracer.initialize(traceFile, 1024);
        try {
            deduplicator.handleEvent(event);
        } finally {
            Tracer.shutdown();
        }

        final byte[] bytes = Files.readAllBytes(traceFile);
        boolean found = false;
        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.remaining() >= TraceWriter.RECORD_SIZE_BYTES) {
            buf.getLong();
            buf.getLong();
            if (buf.get() == Point.EVENT_DEDUPED.code()) {
                found = true;
            }
            buf.getLong();
            buf.getLong(); // threadId — record is now 33 bytes
        }
        assertTrue(found, "expected an EVENT_DEDUPED trace record");
    }
}
