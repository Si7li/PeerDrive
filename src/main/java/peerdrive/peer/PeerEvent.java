package peerdrive.peer;

import java.util.Objects;

/**
 * Something observable that happened in a peer (PROJECT_PLAN.md §2.3), reported to the {@link PeerListener}.
 * The core never prints: the CLI (and later the GUI) decide how to show these.
 *
 * @param kind what the event is about
 * @param text human-readable description
 */
public record PeerEvent(Kind kind, String text) {

    /** Categories of peer events. */
    public enum Kind {
        /** Startup, registration, general information. */
        INFO,
        /** A member joined, left, was suspected or cleared. */
        MEMBERSHIP,
        /** Tracker role: who is the tracker, what the hosted tracker does. */
        TRACKER,
        /** Bully election progress. */
        ELECTION,
        /** Lock requests and states (the clock events carry the details). */
        LOCK,
        /** Catalog, sharing, publishing, notifications. */
        FILE,
        /** Download progress: sources, chunks, completion. */
        DOWNLOAD,
        /** Lines dropped by the transport (malformed, truncated, duplicates). */
        NETWORK,
        WARNING,
        ERROR
    }

    public PeerEvent {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(text, "text");
    }
}
