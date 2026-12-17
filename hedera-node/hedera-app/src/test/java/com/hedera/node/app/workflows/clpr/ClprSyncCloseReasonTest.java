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
import org.junit.jupiter.params.provider.CsvSource;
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
        for (final var reason : new ClprSyncCloseReason[] {
            ClprSyncCloseReason.BUSY,
            ClprSyncCloseReason.SOURCE_ADDRESS_BUSY,
            ClprSyncCloseReason.MESSAGE_LIMIT,
            ClprSyncCloseReason.BUNDLE_LIMIT
        }) {
            assertThat(reason.status().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        }
        assertThat(ClprSyncCloseReason.SOURCE_ADDRESS_BUSY.status().getDescription())
                .contains("source address");
        assertThat(ClprSyncCloseReason.MESSAGE_LIMIT.status().getDescription()).contains("message limit");
        assertThat(ClprSyncCloseReason.BUNDLE_LIMIT.status().getDescription()).contains("bundle limit");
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

    @ParameterizedTest
    @CsvSource({
        "BUSY, busy",
        "SOURCE_ADDRESS_BUSY, source-address-busy",
        "FIRST_FRAME_DEADLINE, first-frame-deadline",
        "IDLE_DEADLINE, idle-deadline",
        "LIFETIME_DEADLINE, lifetime-deadline",
        "MESSAGE_LIMIT, message-limit",
        "BUNDLE_LIMIT, bundle-limit"
    })
    @DisplayName("each reason names itself in the trailer as the endpoint spec lists it, since peers read the name")
    void wireNames(final ClprSyncCloseReason reason, final String wireName) {
        assertThat(reason.wireName()).isEqualTo(wireName);
        assertThat(reason.trailers().get(ClprSyncCloseReason.TRAILER)).isEqualTo(wireName);
    }

    @Test
    @DisplayName("a detail follows the reason's description and leaves its code and trailer unchanged")
    void detail() {
        final var reason = ClprSyncCloseReason.MESSAGE_LIMIT;
        final var status = reason.status("limit 3, received 4");

        assertThat(status.getCode()).isEqualTo(reason.status().getCode());
        assertThat(status.getDescription()).isEqualTo(reason.status().getDescription() + ": limit 3, received 4");
        assertThat(ClprSyncCloseReason.of(status.asRuntimeException(reason.trailers())))
                .contains(reason);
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
