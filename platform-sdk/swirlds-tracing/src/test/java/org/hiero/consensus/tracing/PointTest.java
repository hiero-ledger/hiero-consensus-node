// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The point registry is shared by every test in the JVM, so the application points registered here use codes 200-219,
 * which no other test class uses.
 */
class PointTest {

    @Test
    void everyCodeIsUnique() {
        final Set<Byte> seen = new HashSet<>();
        for (final Point point : registeredPoints()) {
            assertNotNull(point.kind(), point + " must classify to a Kind");
            final boolean added = seen.add(point.code());
            assertTrue(added, "duplicate code() for " + point);
        }
    }

    @Test
    void transactionPointsClassifyAsTransaction() {
        assertEquals(Point.Kind.TRANSACTION, Point.CLIENT_CREATE.kind());
        assertEquals(Point.Kind.TRANSACTION, Point.CN_INGEST_ARRIVAL.kind());
        assertEquals(Point.Kind.TRANSACTION, Point.CLIENT_DELIVERY_RECEIVED.kind());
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
        for (final Point point : registeredPoints()) {
            final int code = point.code() & 0xFF;
            if (point.kind() == Point.Kind.ROUND) {
                assertTrue(code >= 49 && code < 60, point + " must stay in the round range 49-59");
            } else if (point.kind() == Point.Kind.SYSTEM) {
                assertTrue(code >= 60 && code < 128, point + " must stay in the system range 60-127");
            }
        }
    }

    @Test
    void clientRecordedResponseHasCodeEleven() {
        assertEquals((byte) 11, Point.CLIENT_RECORDED_RESPONSE.code());
        assertEquals(Point.Kind.TRANSACTION, Point.CLIENT_RECORDED_RESPONSE.kind());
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

    @Test
    void builtInPointsAreRegisteredUnderTheirConstantNames() {
        assertSame(Point.EVENT_CREATED, Point.byCode((byte) 32));
        assertEquals("EVENT_CREATED", Point.EVENT_CREATED.name());
        assertEquals("EVENT_CREATED", Point.EVENT_CREATED.toString());
        assertSame(Point.VMAP_FLUSH_END, Point.byCode((byte) 62));
        assertTrue(registeredPoints().contains(Point.CN_INGEST_ARRIVAL));
    }

    @Test
    void builtInPointsUseOnlyCodesBelowTheApplicationRange() {
        for (final Point point : registeredPoints()) {
            if (point.kind() != Point.Kind.APPLICATION) {
                assertTrue(
                        (point.code() & 0xFF) < Point.MIN_APPLICATION_CODE,
                        point + " must be in the built-in range 0-127");
            }
        }
    }

    @Test
    void applicationPointHasGivenCodeNameAndApplicationKind() {
        final Point point = Point.application(200, "TEST_APP_200");
        assertEquals((byte) 200, point.code());
        assertEquals("TEST_APP_200", point.name());
        assertEquals(Point.Kind.APPLICATION, point.kind());
        assertSame(point, Point.byCode((byte) 200));
        assertTrue(registeredPoints().contains(point));
    }

    @Test
    void applicationRangeBoundariesAreAccepted() {
        assertEquals(
                Point.Kind.APPLICATION,
                Point.application(Point.MIN_APPLICATION_CODE, "TEST_APP_MIN").kind());
        assertEquals(
                Point.Kind.APPLICATION,
                Point.application(Point.MAX_APPLICATION_CODE, "TEST_APP_MAX").kind());
    }

    @Test
    void registeringTheSameCodeAndNameAgainReturnsTheSameInstance() {
        final Point first = Point.application(201, "TEST_APP_201");
        assertSame(first, Point.application(201, "TEST_APP_201"));
    }

    @Test
    void registeringAnExistingCodeUnderAnotherNameFails() {
        Point.application(202, "TEST_APP_202");
        final IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Point.application(202, "TEST_APP_202_OTHER"));
        assertTrue(e.getMessage().contains("TEST_APP_202"));
    }

    // 0-127 belong to built-in points; applications get 128-255 only
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 32, 63, 64, 100, 127, 256, 1000})
    void codesOutsideTheApplicationRangeAreRejected(final int code) {
        assertThrows(IllegalArgumentException.class, () -> Point.application(code, "TEST_APP_BAD"));
    }

    @Test
    void nullNameIsRejected() {
        assertThrows(NullPointerException.class, () -> Point.application(204, null));
    }

    @Test
    void forEachVisitsEveryPointOnceInCodeOrder() {
        final List<Point> points = registeredPoints();
        for (int i = 1; i < points.size(); i++) {
            assertTrue((points.get(i - 1).code() & 0xFF) < (points.get(i).code() & 0xFF), "code order, no repeats");
        }
        assertSame(Point.CLIENT_CREATE, points.getFirst(), "code 0 is visited first");
        assertTrue(points.contains(Point.VMAP_FLUSH_END));
    }

    @Test
    void forEachVisitsApplicationPoints() {
        final Point point = Point.application(207, "TEST_APP_207");
        assertTrue(registeredPoints().contains(point));
    }

    @Test
    void forEachStopsAndPropagatesWhenTheActionThrows() {
        final List<Point> visited = new ArrayList<>();
        final IllegalStateException e = assertThrows(
                IllegalStateException.class,
                () -> Point.forEach(p -> {
                    visited.add(p);
                    throw new IllegalStateException("stop");
                }));
        assertEquals("stop", e.getMessage());
        assertEquals(List.of(Point.CLIENT_CREATE), visited, "iteration stops at the first point");
    }

    @Test
    void forEachRejectsNullAction() {
        assertThrows(NullPointerException.class, () -> Point.forEach(null));
    }

    @Test
    void concurrentRegistrationOfTheSameCodeAndNameYieldsOneInstance() throws Exception {
        final List<Point> results = registerConcurrently(205, i -> "TEST_APP_205");
        for (final Point p : results) {
            assertSame(results.getFirst(), p);
        }
        assertSame(results.getFirst(), Point.byCode((byte) 205));
    }

    @Test
    void concurrentRegistrationOfTheSameCodeUnderDifferentNamesHasOneWinner() throws Exception {
        final List<Point> results = registerConcurrently(206, i -> "TEST_APP_206_" + i);
        final List<Point> winners = results.stream().filter(Objects::nonNull).toList();
        assertEquals(1, winners.size(), "exactly one registration succeeds, the others throw");
        assertSame(winners.getFirst(), Point.byCode((byte) 206));
    }

    /**
     * Registers {@code code} from many threads released at once. Returns one entry per thread: the registered point, or
     * {@code null} if that thread's registration threw {@link IllegalArgumentException}.
     */
    private static List<Point> registerConcurrently(final int code, final IntFunction<String> name) throws Exception {
        final int threads = 16;
        final CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            final List<Future<Point>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        return Point.application(code, name.apply(index));
                    } catch (final IllegalArgumentException e) {
                        return null;
                    }
                }));
            }
            start.countDown();
            final List<Point> results = new ArrayList<>();
            for (final Future<Point> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    /** Every registered point, collected with {@link Point#forEach}. */
    private static List<Point> registeredPoints() {
        final List<Point> points = new ArrayList<>();
        Point.forEach(points::add);
        return points;
    }
}
