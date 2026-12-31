// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Metadata;
import io.grpc.Status;
import java.util.Optional;

/**
 * Why a Hiero node closed an inbound CLPR {@code sync} stream for a reason that says nothing about its own health: it
 * was at its limit of inbound streams, overall or for the caller's source address; the caller sent more on one stream
 * than the node's receiver policy allows; or the caller did not keep to one of its deadlines.
 *
 * <p>The node closes such a stream with the reason's status code and names the reason in the {@link #TRAILER} trailer.
 * A Hiero sync client that sees a recognized reason with the matching code retries on a later sync without counting a
 * failure against the peer's circuit breaker or reputation. The client cannot check the reason, so once the peer has
 * closed more than {@code clpr.syncMaxDeferralsWithoutSuccess} of its syncs this way since its last successful one,
 * each further one counts as a failure. A deadline this client reaches on its own carries no such trailer, so an
 * endpoint that does not answer still counts as failing.
 */
public enum ClprSyncCloseReason {
    /** The node was already serving its limit of inbound streams. */
    BUSY("busy", Status.Code.RESOURCE_EXHAUSTED, "CLPR inbound sync is busy"),
    /** The caller's source address already held its limit of inbound streams. */
    SOURCE_ADDRESS_BUSY(
            "source-address-busy",
            Status.Code.RESOURCE_EXHAUSTED,
            "CLPR inbound sync is busy for the caller's source address"),
    /** The caller sent more messages on one stream than the node's receiver policy allows. */
    MESSAGE_LIMIT(
            "message-limit", Status.Code.RESOURCE_EXHAUSTED, "CLPR sync stream went over the inbound message limit"),
    /** The caller delivered more bundles on one stream than the node's receiver policy allows. */
    BUNDLE_LIMIT("bundle-limit", Status.Code.RESOURCE_EXHAUSTED, "CLPR sync stream went over the inbound bundle limit"),
    /** The caller sent nothing within the first-message deadline. */
    FIRST_FRAME_DEADLINE(
            "first-frame-deadline", Status.Code.DEADLINE_EXCEEDED, "CLPR sync stream reached its first-frame deadline"),
    /** The caller neither sent its next message nor read the node's reply within the idle deadline. */
    IDLE_DEADLINE("idle-deadline", Status.Code.DEADLINE_EXCEEDED, "CLPR sync stream reached its idle deadline"),
    /** The stream was open for as long as the node allows one. */
    LIFETIME_DEADLINE(
            "lifetime-deadline", Status.Code.DEADLINE_EXCEEDED, "CLPR sync stream reached its lifetime deadline");

    /** The trailer that names the reason. */
    public static final Metadata.Key<String> TRAILER =
            Metadata.Key.of("clpr-sync-close-reason", Metadata.ASCII_STRING_MARSHALLER);

    private final String wireName;
    private final Status.Code code;
    private final String description;

    ClprSyncCloseReason(
            @NonNull final String wireName, @NonNull final Status.Code code, @NonNull final String description) {
        this.wireName = wireName;
        this.code = code;
        this.description = description;
    }

    /** The value this reason has in the {@link #TRAILER} trailer. */
    @NonNull
    public String wireName() {
        return wireName;
    }

    /** The status a stream closed for this reason is closed with. */
    @NonNull
    public Status status() {
        return code.toStatus().withDescription(description);
    }

    /**
     * The status a stream closed for this reason is closed with, its description followed by {@code detail}.
     *
     * @param detail what the peer did, for example the limit and the count it reached
     * @return the status
     */
    @NonNull
    public Status status(@NonNull final String detail) {
        requireNonNull(detail);
        return code.toStatus().withDescription(description + ": " + detail);
    }

    /** Fresh trailers naming this reason, to close a stream with. */
    @NonNull
    public Metadata trailers() {
        final var trailers = new Metadata();
        trailers.put(TRAILER, wireName);
        return trailers;
    }

    /**
     * Returns the reason a peer gave for closing the call that {@code failure} reports, if it named one this client
     * recognizes and closed the call with that reason's status code.
     *
     * @param failure the exception a sync call ended with
     * @return the peer's reason, or empty if the peer gave none, gave an unknown one, or the code does not match
     */
    @NonNull
    public static Optional<ClprSyncCloseReason> of(@NonNull final Throwable failure) {
        requireNonNull(failure);
        final var trailers = Status.trailersFromThrowable(failure);
        if (trailers == null) {
            return Optional.empty();
        }
        final var reason = byWireName(trailers.get(TRAILER));
        if (reason == null || reason.code != Status.fromThrowable(failure).getCode()) {
            return Optional.empty();
        }
        return Optional.of(reason);
    }

    @Nullable
    private static ClprSyncCloseReason byWireName(@Nullable final String wireName) {
        for (final var reason : values()) {
            if (reason.wireName.equals(wireName)) {
                return reason;
            }
        }
        return null;
    }
}
