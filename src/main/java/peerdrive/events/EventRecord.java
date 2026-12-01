package peerdrive.events;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import peerdrive.common.Message;
import peerdrive.common.PeerId;

/**
 * One recorded event of one process: what the logs, the end-of-run analysis and (later) the chronogramme
 * are built from.
 *
 * <p>A send event may send several messages at once (a Ricart–Agrawala REQUEST goes to every other member,
 * and leaving the critical section sends every deferred REPLY): it is still <b>one</b> event, with one clock
 * increment, and every message carries the same dates.
 *
 * @param process  the process the event belongs to
 * @param index    position of the event in that process's history, starting at 1
 * @param kind     internal, send or receive
 * @param lamport  Lamport date {@code H} of the event (the event is dated {@code (i, H)})
 * @param vector   vector clock of the process right after the event (stored as an unmodifiable map sorted by PeerId)
 * @param messages messages sent (send event, at least one), the message received (receive event, exactly
 *                 one), or none (internal event)
 * @param mark     mutual-exclusion meaning of the event
 * @param note     short explanation shown in the logs (e.g. the timestamp comparison), or {@code null}
 */
public record EventRecord(
        PeerId process,
        int index,
        EventKind kind,
        int lamport,
        Map<PeerId, Integer> vector,
        List<Message> messages,
        EventMark mark,
        String note) {

    public EventRecord {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(mark, "mark");
        if (index < 1) {
            throw new IllegalArgumentException("index must be >= 1, got " + index);
        }
        if (lamport < 0) {
            throw new IllegalArgumentException("lamport must be >= 0, got " + lamport);
        }
        vector = Collections.unmodifiableSortedMap(new TreeMap<>(vector == null ? Map.of() : vector));
        messages = messages == null ? List.of() : List.copyOf(messages);
        boolean valid = switch (kind) {
            case INTERNAL -> messages.isEmpty();
            case SEND -> !messages.isEmpty();
            case RECEIVE -> messages.size() == 1;
        };
        if (!valid) {
            throw new IllegalArgumentException(kind + " event with " + messages.size() + " message(s)");
        }
    }

    /** An event without clocks, mark or note (tests and analysis of message order only). */
    public static EventRecord of(PeerId process, int index, EventKind kind, Message message) {
        return new EventRecord(process, index, kind, 0, null,
                message == null ? List.of() : List.of(message), EventMark.NONE, null);
    }

    /**
     * Course-style event name {@code e<process><index>}, e.g. {@code e23} for the 3rd event of P2.
     * When either number has more than one digit, a dot keeps it unambiguous: {@code e2.13}, {@code e10.4}.
     */
    public String name() {
        if (process.value() < 10 && index < 10) {
            return "e" + process.value() + index;
        }
        return "e" + process.value() + "." + index;
    }

    /** The first (for a receive: the only) message of the event, or {@code null} for an internal event. */
    public Message message() {
        return messages.isEmpty() ? null : messages.get(0);
    }

    /** Destinations of a send event, in sending order; empty for other kinds. */
    public List<PeerId> destinations() {
        return kind == EventKind.SEND ? messages.stream().map(Message::to).toList() : List.of();
    }

    /** The other side of a message event (first destination of a send, sender of a receive), or {@code null}. */
    public PeerId counterpart() {
        return switch (kind) {
            case SEND -> messages.get(0).to();
            case RECEIVE -> messages.get(0).from();
            case INTERNAL -> null;
        };
    }
}
