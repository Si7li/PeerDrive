package peerdrive.clock;

import java.util.Objects;
import peerdrive.common.PeerId;

/**
 * A Lamport date {@code (H, i)} with the course's total order (Ch2 §4, PROJECT_PLAN.md §3.1):
 * {@code (Hi, i) < (Hj, j)} iff {@code Hi < Hj}, or {@code Hi == Hj} and {@code i < j}.
 *
 * <p>Used to order all events (total order) and to compare Ricart–Agrawala request dates.
 *
 * @param time    the Lamport clock value H
 * @param process the process that produced the date
 */
public record LamportDate(int time, PeerId process) implements Comparable<LamportDate> {

    public LamportDate {
        Objects.requireNonNull(process, "process");
        if (time < 0) {
            throw new IllegalArgumentException("time must be >= 0, got " + time);
        }
    }

    @Override
    public int compareTo(LamportDate other) {
        int byTime = Integer.compare(time, other.time);
        return byTime != 0 ? byTime : process.compareTo(other.process);
    }

    public boolean isBefore(LamportDate other) {
        return compareTo(other) < 0;
    }

    /** Request-date form used in the Ricart–Agrawala logs: {@code (H,i)}, e.g. {@code (7,1)}. */
    @Override
    public String toString() {
        return "(" + time + "," + process.value() + ")";
    }
}
