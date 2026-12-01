package peerdrive.events;

import java.util.stream.Collectors;
import peerdrive.common.Message;
import peerdrive.common.PeerId;

/**
 * Text pieces used by the CLI printers of both parts to describe an {@link EventRecord}. Pure functions.
 */
public final class EventFormat {

    private EventFormat() {
    }

    /** Column label: {@code LOCAL}, {@code SEND}, {@code RECV}, {@code DEFER}, {@code ENTER}, {@code EXIT}. */
    public static String label(EventRecord event) {
        return switch (event.mark()) {
            case CS_DEFER -> "DEFER";
            case CS_ENTER -> "ENTER";
            case CS_EXIT -> "EXIT";
            case CS_REQUEST, NONE -> switch (event.kind()) {
                case INTERNAL -> "LOCAL";
                case SEND -> "SEND";
                case RECEIVE -> "RECV";
            };
        };
    }

    /** What happened: message, destinations or sender, and the note in parentheses. */
    public static String body(EventRecord event) {
        String note = event.note();
        return switch (event.kind()) {
            case INTERNAL -> note == null ? "" : note;
            case SEND -> (note == null ? "" : note + ", ") + describe(event.message())
                    + (event.messages().size() == 1 ? " " + event.message().id() : "")
                    + " -> " + event.destinations().stream().map(PeerId::toString).collect(Collectors.joining(", "));
            case RECEIVE -> describe(event.message()) + " " + event.message().id() + " from " + event.counterpart()
                    + (note == null ? "" : "  (" + note + ")");
        };
    }

    /** Message type with its useful content: {@code REQUEST(cs, 7)}, {@code REPLY(cs)}, {@code CHUNK(photo.jpg #3)}. */
    public static String describe(Message message) {
        return switch (message.type()) {
            case REQUEST -> "REQUEST(" + message.resource() + ", " + message.lamport() + ")";
            case APP, PING -> message.type().name();
            case GET_CHUNK, CHUNK -> message.type() + "(" + message.resource() + " #"
                    + message.payload().getOrDefault("index", "?") + ")";
            default -> message.type() + (message.resource() == null ? "" : "(" + message.resource() + ")");
        };
    }
}
