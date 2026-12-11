// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl.signature;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.test.fixtures.time.FakeTime;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateEncodingException;
import java.util.List;
import org.hiero.base.crypto.SignatureVerifier;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.roster.RosterWrapperHistory;
import org.hiero.consensus.model.test.fixtures.event.TestingEventBuilder;
import org.hiero.consensus.test.fixtures.Randotron;
import org.hiero.consensus.test.fixtures.crypto.PreGeneratedX509Certs;
import org.hiero.consensus.tracing.Point;
import org.hiero.consensus.tracing.TraceWriter;
import org.hiero.consensus.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DefaultEventSignatureValidatorTest {

    private static final int ROSTER_ROUND = 3;
    private static final NodeId CREATOR_ID = NodeId.of(77);

    @Test
    void validSignatureRecordsEventSigVerifiedTracePoint(@TempDir final Path tempDir)
            throws IOException, CertificateEncodingException {
        assertTrue(Tracer.ENABLED);

        final SignatureVerifier trueVerifier = (data, signature, publicKey) -> true;
        final RosterWrapperHistory rosterHistory = buildRosterHistory();
        final IntakeEventCounter counter = mock(IntakeEventCounter.class);

        final DefaultEventSignatureValidator validator = new DefaultEventSignatureValidator(
                new NoOpMetrics(), new FakeTime(), trueVerifier, rosterHistory, counter);

        // Origin defaults to GOSSIP (not RUNTIME), so this event goes through real verification.
        final PlatformEvent event = new TestingEventBuilder(Randotron.create())
                .setCreatorId(CREATOR_ID)
                .setBirthRound(ROSTER_ROUND)
                .setOrigin(EventOrigin.GOSSIP)
                .build();

        final Path traceFile = tempDir.resolve("trace.bin");
        Tracer.initialize(traceFile, 1024);
        try {
            validator.validateSignature(event);
        } finally {
            Tracer.shutdown();
        }

        final byte[] bytes = Files.readAllBytes(traceFile);
        boolean found = false;
        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.remaining() >= TraceWriter.RECORD_SIZE_BYTES) {
            buf.getLong();
            buf.getLong();
            if (buf.get() == Point.EVENT_SIG_VERIFIED.code()) {
                found = true;
            }
            buf.getLong();
            buf.getLong(); // threadId — record is now 33 bytes
        }
        assertTrue(found, "expected an EVENT_SIG_VERIFIED trace record");
    }

    @Test
    void runtimeOriginEventDoesNotRecordEventSigVerifiedTracePoint(@TempDir final Path tempDir)
            throws IOException, CertificateEncodingException {
        assertTrue(Tracer.ENABLED);

        // Even a verifier that would fail must not be reached for RUNTIME-origin events, since they bypass
        // verification entirely; this pins down that the bypass branch never emits EVENT_SIG_VERIFIED.
        final SignatureVerifier falseVerifier = (data, signature, publicKey) -> false;
        final RosterWrapperHistory rosterHistory = buildRosterHistory();
        final IntakeEventCounter counter = mock(IntakeEventCounter.class);

        final DefaultEventSignatureValidator validator = new DefaultEventSignatureValidator(
                new NoOpMetrics(), new FakeTime(), falseVerifier, rosterHistory, counter);

        final PlatformEvent event = new TestingEventBuilder(Randotron.create())
                .setCreatorId(CREATOR_ID)
                .setBirthRound(ROSTER_ROUND)
                .setOrigin(EventOrigin.RUNTIME)
                .build();

        final Path traceFile = tempDir.resolve("trace.bin");
        Tracer.initialize(traceFile, 1024);
        try {
            validator.validateSignature(event);
        } finally {
            Tracer.shutdown();
        }

        final byte[] bytes = Files.readAllBytes(traceFile);
        boolean found = false;
        final ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.remaining() >= TraceWriter.RECORD_SIZE_BYTES) {
            buf.getLong();
            buf.getLong();
            if (buf.get() == Point.EVENT_SIG_VERIFIED.code()) {
                found = true;
            }
            buf.getLong();
            buf.getLong(); // threadId — record is now 33 bytes
        }
        assertFalse(found, "RUNTIME-origin events must not emit an EVENT_SIG_VERIFIED trace record");
    }

    private static RosterWrapperHistory buildRosterHistory() throws CertificateEncodingException {
        final RosterEntry rosterEntry = new RosterEntry(
                CREATOR_ID.id(),
                10,
                Bytes.wrap(PreGeneratedX509Certs.getSigCert(CREATOR_ID.id()).getEncoded()),
                List.of());
        final Roster roster = new Roster(List.of(rosterEntry));

        return new RosterWrapperHistory(
                List.of(new RosterWrapperHistory.Entry(ROSTER_ROUND, RosterWrapper.of(roster))));
    }
}
