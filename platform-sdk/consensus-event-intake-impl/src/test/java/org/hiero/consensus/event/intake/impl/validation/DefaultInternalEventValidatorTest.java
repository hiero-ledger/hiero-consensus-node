// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl.validation;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.event.validation.EventFieldValidator;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceWriter;
import org.hiero.consensus.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DefaultInternalEventValidatorTest {

    @Test
    void validEventRecordsEventValidatedTracePoint(@TempDir final Path tempDir) throws IOException {
        assertTrue(Tracer.ENABLED);

        final EventFieldValidator fieldValidator = mock(EventFieldValidator.class);
        when(fieldValidator.isValid(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        final IntakeEventCounter counter = mock(IntakeEventCounter.class);
        final DefaultInternalEventValidator validator = new DefaultInternalEventValidator(fieldValidator, counter);

        final PlatformEvent event = mock(PlatformEvent.class);
        when(event.getCreatorId()).thenReturn(NodeId.of(7L));
        when(event.getBirthRound()).thenReturn(42L);
        when(event.getTimeCreated()).thenReturn(Instant.now());

        final Path traceFile = tempDir.resolve("trace.bin");
        Tracer.initialize(traceFile, 1024);
        try {
            validator.validateEvent(event);
        } finally {
            Tracer.shutdown();
        }

        final byte[] bytes = Files.readAllBytes(traceFile);
        boolean found = false;
        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.remaining() >= TraceWriter.RECORD_SIZE_BYTES) {
            buf.getLong();
            buf.getLong();
            if (buf.get() == Point.EVENT_VALIDATED.code()) {
                found = true;
            }
            buf.getLong();
            buf.getLong(); // threadId — record is now 33 bytes
        }
        assertTrue(found, "expected an EVENT_VALIDATED trace record");
    }
}
