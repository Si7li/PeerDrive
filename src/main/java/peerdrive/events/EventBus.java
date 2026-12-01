package peerdrive.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Stores every published {@link EventRecord} and forwards it to the subscribed listeners.
 *
 * <p>All methods are {@code synchronized}: events from many threads are stored and delivered one at a
 * time, in a single global order. For the events of one process, that order is the process's own event
 * order, because a process assigns the index and publishes inside the same critical section.
 */
public final class EventBus {

    private final List<EventListener> listeners = new ArrayList<>();
    private final List<EventRecord> records = new ArrayList<>();

    public synchronized void subscribe(EventListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public synchronized void publish(EventRecord event) {
        Objects.requireNonNull(event, "event");
        records.add(event);
        for (EventListener listener : listeners) {
            listener.onEvent(event);
        }
    }

    /** Snapshot of all events published so far, in publication order. */
    public synchronized List<EventRecord> records() {
        return List.copyOf(records);
    }
}
