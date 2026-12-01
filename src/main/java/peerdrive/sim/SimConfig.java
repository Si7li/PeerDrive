package peerdrive.sim;

/**
 * Parameters of one simulation run.
 *
 * @param processes        number of processes N (IDs 1..N)
 * @param eventsPerProcess number of actions (internal event or send) each worker performs
 * @param csRequests       number of critical-section requests (Ricart–Agrawala) each worker makes, mixed
 *                         randomly among its other actions
 * @param minDelayMs       minimum message delay
 * @param maxDelayMs       maximum message delay
 * @param maxPauseMs       maximum pause of a worker between two actions (uniform in {@code [0, maxPauseMs]})
 * @param sendPercent      probability, in percent, that an action is a send rather than an internal event
 * @param seed             seed of all random choices and delays (PROJECT_PLAN.md M1.1, M1.5)
 */
public record SimConfig(
        int processes,
        int eventsPerProcess,
        int csRequests,
        int minDelayMs,
        int maxDelayMs,
        int maxPauseMs,
        int sendPercent,
        long seed) {

    public static final int DEFAULT_PROCESSES = 3;
    public static final int DEFAULT_EVENTS_PER_PROCESS = 10;
    public static final int DEFAULT_CS_REQUESTS = 2;
    public static final int DEFAULT_MIN_DELAY_MS = 10;
    public static final int DEFAULT_MAX_DELAY_MS = 200;
    public static final int DEFAULT_MAX_PAUSE_MS = 50;
    public static final int DEFAULT_SEND_PERCENT = 50;

    public SimConfig {
        require(processes >= 1, "processes must be >= 1, got " + processes);
        require(eventsPerProcess >= 0, "eventsPerProcess must be >= 0, got " + eventsPerProcess);
        require(csRequests >= 0, "csRequests must be >= 0, got " + csRequests);
        require(minDelayMs >= 0, "minDelayMs must be >= 0, got " + minDelayMs);
        require(maxDelayMs >= minDelayMs, "maxDelayMs (" + maxDelayMs + ") must be >= minDelayMs (" + minDelayMs + ")");
        require(maxPauseMs >= 0, "maxPauseMs must be >= 0, got " + maxPauseMs);
        require(sendPercent >= 0 && sendPercent <= 100, "sendPercent must be in [0, 100], got " + sendPercent);
    }

    /** Default parameters with the given seed. */
    public static SimConfig defaults(long seed) {
        return new SimConfig(DEFAULT_PROCESSES, DEFAULT_EVENTS_PER_PROCESS, DEFAULT_CS_REQUESTS, DEFAULT_MIN_DELAY_MS,
                DEFAULT_MAX_DELAY_MS, DEFAULT_MAX_PAUSE_MS, DEFAULT_SEND_PERCENT, seed);
    }

    /** Seed of the behaviour random generator of process {@code id}: {@code seed + id}. */
    public long behaviourSeed(int id) {
        return seed + id;
    }

    /** Seed of the delay random generator of process {@code id}: {@code seed + 1_000_000 + id}. */
    public long delaySeed(int id) {
        return seed + 1_000_000L + id;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
