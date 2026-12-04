// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

class TraceIdsTest {

    @Test
    void sameInputsProduceSameTransactionId() {
        final long a = TraceIds.transactionTraceId(1001L, 1_700_000_000L, 123);
        final long b = TraceIds.transactionTraceId(1001L, 1_700_000_000L, 123);
        assertEquals(a, b);
    }

    @Test
    void differentPayerProducesDifferentTransactionId() {
        final long a = TraceIds.transactionTraceId(1001L, 1_700_000_000L, 123);
        final long b = TraceIds.transactionTraceId(1002L, 1_700_000_000L, 123);
        assertNotEquals(a, b);
    }

    @Test
    void differentValidStartProducesDifferentTransactionId() {
        final long a = TraceIds.transactionTraceId(1001L, 1_700_000_000L, 123);
        final long b = TraceIds.transactionTraceId(1001L, 1_700_000_001L, 123);
        final long c = TraceIds.transactionTraceId(1001L, 1_700_000_000L, 124);
        assertNotEquals(a, b);
        assertNotEquals(a, c);
    }

    @Test
    void sameInputsProduceSameEventId() {
        final long a = TraceIds.eventTraceId(7L, 42L, 1_700_000_000L, 111);
        final long b = TraceIds.eventTraceId(7L, 42L, 1_700_000_000L, 111);
        assertEquals(a, b);
    }

    @Test
    void differentCreatorOrBirthRoundProducesDifferentEventId() {
        final long a = TraceIds.eventTraceId(7L, 42L, 1_700_000_000L, 111);
        final long b = TraceIds.eventTraceId(8L, 42L, 1_700_000_000L, 111);
        final long c = TraceIds.eventTraceId(7L, 43L, 1_700_000_000L, 111);
        assertNotEquals(a, b);
        assertNotEquals(a, c);
    }

    @Test
    void sameCreatorAndBirthRoundButDifferentCreationTimeProducesDifferentEventId() {
        // Regression test for the real bug this fix addresses: a node creating more than one
        // event within a single birth round (routine at any real TPS) must not collide onto the
        // same ID just because creator+birthRound match.
        final long a = TraceIds.eventTraceId(7L, 42L, 1_700_000_000L, 111);
        final long b = TraceIds.eventTraceId(7L, 42L, 1_700_000_000L, 222);
        final long c = TraceIds.eventTraceId(7L, 42L, 1_700_000_001L, 111);
        assertNotEquals(a, b);
        assertNotEquals(a, c);
    }
}
