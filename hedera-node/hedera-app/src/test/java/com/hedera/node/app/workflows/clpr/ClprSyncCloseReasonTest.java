// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.node.app.workflows.clpr.ClprEndpointClient.ClprSyncException;
import io.grpc.Metadata;
import io.grpc.Status;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ClprSyncCloseReasonTest {
    @ParameterizedTest
    @EnumSource(ClprSyncCloseReason.class)
    @DisplayName("a reason is recognized from the status and trailers it closes a stream with, through wrapping")
    void roundTrips(final ClprSyncCloseReason reason) {
        final var failure = new ClprSyncException(
                "Streaming sync read failed", reason.status().asException(reason.trailers()));

        assertThat(ClprSyncCloseReason.of(failure)).contains(reason);
    }

    @Test
    @DisplayName("each reason closes with its documented status code and names itself in the description")
    void statusCodes() {
        assertThat(ClprSyncCloseReason.BUSY.status().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        for (final var reason : new ClprSyncCloseReason[] {
            ClprSyncCloseReason.FIRST_FRAME_DEADLINE,
            ClprSyncCloseReason.IDLE_DEADLINE,
            ClprSyncCloseReason.LIFETIME_DEADLINE
        }) {
            assertThat(reason.status().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
            assertThat(reason.status().getDescription())
                    .contains(reason.wireName().replace("-deadline", ""))
                    .contains("deadline");
        }
        assertThat(Arrays.stream(ClprSyncCloseReason.values()).map(ClprSyncCloseReason::wireName))
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("a failure without trailers, or without the trailer, has no reason")
    void noTrailer() {
        assertThat(ClprSyncCloseReason.of(new ClprSyncException("Streaming sync write skipped")))
                .isEmpty();
        assertThat(ClprSyncCloseReason.of(Status.DEADLINE_EXCEEDED.asException()))
                .isEmpty();
        assertThat(ClprSyncCloseReason.of(Status.DEADLINE_EXCEEDED.asException(new Metadata())))
                .isEmpty();
    }

    @Test
    @DisplayName("an unknown reason, or a known one with another status code, is not recognized")
    void unknownOrMismatched() {
        final var unknown = new Metadata();
        unknown.put(ClprSyncCloseReason.TRAILER, "maintenance");
        assertThat(ClprSyncCloseReason.of(Status.RESOURCE_EXHAUSTED.asException(unknown)))
                .isEmpty();

        assertThat(ClprSyncCloseReason.of(Status.DEADLINE_EXCEEDED.asException(ClprSyncCloseReason.BUSY.trailers())))
                .isEmpty();
        assertThat(ClprSyncCloseReason.of(
                        Status.RESOURCE_EXHAUSTED.asException(ClprSyncCloseReason.IDLE_DEADLINE.trailers())))
                .isEmpty();
    }

    @Test
    @DisplayName("each call to trailers() returns fresh metadata")
    void freshTrailers() {
        final var first = ClprSyncCloseReason.BUSY.trailers();
        first.discardAll(ClprSyncCloseReason.TRAILER);

        assertThat(ClprSyncCloseReason.BUSY.trailers().get(ClprSyncCloseReason.TRAILER))
                .isEqualTo("busy");
    }
}
