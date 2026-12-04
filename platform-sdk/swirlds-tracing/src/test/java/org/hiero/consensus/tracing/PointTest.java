// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PointTest {

    @Test
    void everyCodeIsUnique() {
        final Set<Byte> seen = new HashSet<>();
        for (final Point point : Point.values()) {
            assertNotNull(point.kind(), point + " must classify to a Kind");
            final boolean added = seen.add(point.code());
            assertTrue(added, "duplicate code() for " + point);
        }
    }

    @Test
    void transactionPointsClassifyAsTransaction() {
        assertEquals(Point.Kind.TRANSACTION, Point.NLG_CREATE.kind());
        assertEquals(Point.Kind.TRANSACTION, Point.CN_INGEST_ARRIVAL.kind());
        assertEquals(Point.Kind.TRANSACTION, Point.NLG_DELIVERY_RECEIVED.kind());
    }

    @Test
    void eventPointsClassifyAsEvent() {
        assertEquals(Point.Kind.EVENT, Point.EVENT_CREATED.kind());
        assertEquals(Point.Kind.EVENT, Point.EVENT_REACHED_CONSENSUS.kind());
    }

    @Test
    void queueEntryPointsClassifyAsEvent() {
        assertEquals(Point.Kind.EVENT, Point.EVENT_VALIDATE_START.kind());
        assertEquals(Point.Kind.EVENT, Point.EVENT_DEDUP_START.kind());
        assertEquals(Point.Kind.EVENT, Point.EVENT_SIG_VERIFY_START.kind());
        assertEquals(Point.Kind.EVENT, Point.EVENT_ORPHAN_START.kind());
        assertEquals(Point.Kind.EVENT, Point.EVENT_PCES_START.kind());
        // Code 48 is the widened event-range boundary — it must classify as EVENT, not ROUND.
        assertEquals((byte) 48, Point.EVENT_CONSENSUS_ENGINE_START.code());
        assertEquals(Point.Kind.EVENT, Point.EVENT_CONSENSUS_ENGINE_START.kind());
    }

    @Test
    void roundPointsClassifyAsRound() {
        assertEquals(Point.Kind.ROUND, Point.ROUND_HANDLE_START.kind());
        assertEquals(Point.Kind.ROUND, Point.ROUND_HANDLE_END.kind());
        assertEquals(Point.Kind.ROUND, Point.ROUND_TXN_HANDLING_START.kind());
        assertEquals(Point.Kind.ROUND, Point.ROUND_TXN_HANDLING_END.kind());
        assertEquals(Point.Kind.ROUND, Point.ROUND_RUNNING_HASH_UPDATED.kind());
    }

    @Test
    void systemPointsClassifyAsSystem() {
        assertEquals(Point.Kind.SYSTEM, Point.EVENT_CREATION_STATUS.kind());
    }

    @Test
    void eventCreationStatusHasCodeSixty() {
        // The 49-59 / 60-63 split is a cross-language wire contract: merge.py and perfetto_writer.py
        // mirror it as ROUND_POINT_MIN / SYSTEM_POINT_MIN. Moving this code without moving those
        // makes the post-processor route state records through the round path, where selfId (a
        // state ordinal) would be joined against a roundId of the same value.
        assertEquals((byte) 60, Point.EVENT_CREATION_STATUS.code());
    }

    @Test
    void noRoundPointStraysIntoTheSystemRange() {
        for (final Point point : Point.values()) {
            final int code = point.code() & 0xFF;
            if (point.kind() == Point.Kind.ROUND) {
                assertTrue(code >= 49 && code < 60, point + " must stay in the round range 49-59");
            } else if (point.kind() == Point.Kind.SYSTEM) {
                assertTrue(code >= 60 && code <= 63, point + " must stay in the system range 60-63");
            }
        }
    }

    @Test
    void nlgRecordedResponseHasCodeEleven() {
        assertEquals((byte) 11, Point.NLG_RECORDED_RESPONSE.code());
        assertEquals(Point.Kind.TRANSACTION, Point.NLG_RECORDED_RESPONSE.kind());
    }

    @Test
    void eventGossipReceivedBroadcastHasCodeForty() {
        assertEquals((byte) 40, Point.EVENT_GOSSIP_RECEIVED_BROADCAST.code());
        assertEquals(Point.Kind.EVENT, Point.EVENT_GOSSIP_RECEIVED_BROADCAST.kind());
    }

    @Test
    void eventGossipReceivedSyncHasCodeFortyTwo() {
        assertEquals((byte) 42, Point.EVENT_GOSSIP_RECEIVED_SYNC.code());
        assertEquals(Point.Kind.EVENT, Point.EVENT_GOSSIP_RECEIVED_SYNC.kind());
    }
}
