package peerdrive.common;

/**
 * Types of peer messages: the messages that go through a {@code Transport} and carry clocks
 * (PROJECT_PLAN.md §5.3). Control messages (discovery, registration, tracker, election) are plain text lines
 * and are not listed here.
 */
public enum MessageType {
    /** Application message exchanged by simulator processes (Part 1). Carries no meaning, only clocks. */
    APP,
    /** Debug message (Part 2 {@code ping}): shows clock updates on both sides. */
    PING,
    /** Ricart–Agrawala request for the resource, dated with the requester's Lamport clock. */
    REQUEST,
    /** Ricart–Agrawala permission for the resource. */
    REPLY,
    /** Asks which chunks of a file version the peer holds. */
    GET_BITFIELD,
    /** Answer to {@link #GET_BITFIELD}. */
    BITFIELD,
    /** Asks for one chunk of a file version. */
    GET_CHUNK,
    /** One chunk (Base64 data), or an error when the version or index is not available. */
    CHUNK,
    /** Announces that the sender now holds one more chunk (optional optimization). */
    HAVE
}
