package peerdrive.common;

/**
 * Identifier of a process (Part 1) or peer (Part 2).
 *
 * <p>IDs are positive integers. In Part 1 they are 1..N; in Part 2 the tracker assigns them in strictly
 * increasing order and never reuses them (PROJECT_PLAN.md §3.4). The natural order is the numeric order,
 * which is used to break ties between equal Lamport dates and to decide the bully election.
 */
public record PeerId(int value) implements Comparable<PeerId> {

    public PeerId {
        if (value < 1) {
            throw new IllegalArgumentException("PeerId must be >= 1, got " + value);
        }
    }

    public static PeerId of(int value) {
        return new PeerId(value);
    }

    @Override
    public int compareTo(PeerId other) {
        return Integer.compare(value, other.value);
    }

    /** Course-style name, e.g. {@code P3}. */
    @Override
    public String toString() {
        return "P" + value;
    }
}
