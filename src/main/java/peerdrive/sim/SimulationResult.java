package peerdrive.sim;

import java.util.List;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

/**
 * Outcome of a finished simulation run.
 *
 * @param config     parameters of the run
 * @param events     all events, in publication order
 * @param outOfOrder messages delivered in a different order than they were sent on the same channel
 * @param mutex      Ricart–Agrawala results (safety, liveness, message count)
 */
public record SimulationResult(SimConfig config, List<EventRecord> events, List<OutOfOrderDelivery> outOfOrder,
        MutexStats mutex) {

    public SimulationResult {
        events = List.copyOf(events);
        outOfOrder = List.copyOf(outOfOrder);
    }

    public long count(EventKind kind) {
        return events.stream().filter(event -> event.kind() == kind).count();
    }

    /** Messages sent (a send event may send several). */
    public long messagesSent() {
        return events.stream().filter(e -> e.kind() == EventKind.SEND).mapToLong(e -> e.messages().size()).sum();
    }
}
