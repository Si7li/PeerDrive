package peerdrive.clock;

/**
 * Lamport logical clock of one process (Ch2 §4, PROJECT_PLAN.md §3.1).
 *
 * <ul>
 *   <li>internal or send event: {@code H = H + 1} ({@link #tick()});</li>
 *   <li>receive of a message dated {@code nb}: {@code H = max(H, nb) + 1} ({@link #onReceive(int)}).</li>
 * </ul>
 *
 * <p>Thread-safe: every method is {@code synchronized}, because the worker and receiver threads of a process
 * both produce events.
 */
public final class LamportClock {

    /** Current value {@code H}, initially 0. Guarded by {@code this}. */
    private int time;

    /** Internal or send event. @return the new value, the date of the event */
    public synchronized int tick() {
        return ++time;
    }

    /**
     * Receive event of a message dated {@code received}.
     *
     * @return the new value, the date of the receive event
     */
    public synchronized int onReceive(int received) {
        if (received < 0) {
            throw new IllegalArgumentException("a Lamport date is >= 0, got " + received);
        }
        time = Math.max(time, received) + 1;
        return time;
    }

    /** Current value, without changing it. */
    public synchronized int get() {
        return time;
    }
}
