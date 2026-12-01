package peerdrive.common;

import java.util.Map;
import java.util.Objects;

/**
 * An immutable peer message: the kind that goes through a {@code Transport} and carries clocks.
 *
 * <p>Not {@code Serializable}: on the network (Part 2) a message travels as one text line, written and read
 * by {@code LineCodec} (PROJECT_PLAN.md §5.2.1). Control messages (discovery, registration, tracker,
 * election) are plain lines and do not use this class.
 *
 * <p>The sender is part of the {@link MessageId}, so {@link #from()} can never disagree with the id.
 * The Lamport date and vector clock are the sender's values at the send event (Ch2 send rules); they are
 * filled in from Milestone 1.2 / 1.3 onwards and default to 0 and an empty vector.
 *
 * @param id       unique id (sender + per-sender sequence number)
 * @param type     message type
 * @param to       destination
 * @param resource resource the message is about (file name in Part 2), or {@code null}
 * @param lamport  sender's Lamport clock value {@code H} at the send event
 * @param vector   copy of the sender's vector clock at the send event (missing entry = 0)
 * @param payload  named text fields (e.g. {@code index}, {@code data}); empty when there are none
 */
public record Message(
        MessageId id,
        MessageType type,
        PeerId to,
        String resource,
        int lamport,
        Map<PeerId, Integer> vector,
        Map<String, String> payload) {

    public Message {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(to, "to");
        if (lamport < 0) {
            throw new IllegalArgumentException("lamport must be >= 0, got " + lamport);
        }
        vector = vector == null ? Map.of() : Map.copyOf(vector);
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    /** A message without resource, clocks or payload. */
    public static Message of(MessageId id, MessageType type, PeerId to) {
        return new Message(id, type, to, null, 0, Map.of(), Map.of());
    }

    /** The sender (taken from the id). */
    public PeerId from() {
        return id.sender();
    }
}
