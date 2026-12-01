package peerdrive.sim;

import peerdrive.clock.Ordering;
import peerdrive.events.EventRecord;

/**
 * Two events and how their vector clocks compare (Ch2 §5).
 *
 * @param first    event e
 * @param second   event e'
 * @param ordering {@link Ordering#BEFORE} for {@code e → e'}, {@link Ordering#CONCURRENT} for {@code e ‖ e'}
 */
public record CausalPair(EventRecord first, EventRecord second, Ordering ordering) {
}
