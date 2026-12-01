package peerdrive.sim;

import java.util.concurrent.atomic.AtomicInteger;
import peerdrive.common.PeerId;

/**
 * Part 1 instrumentation of Ricart–Agrawala (PROJECT_PLAN.md M1.4), shared by all processes of a run. This is
 * the simulator's "god's eye view": real distributed processes could not share it.
 *
 * <ul>
 *   <li><b>Safety:</b> {@code inCS} counts the processes currently in the critical section
 *       ({@code incrementAndGet()} on entry, {@code decrementAndGet()} on exit). If it ever exceeds 1, the run
 *       fails loudly.</li>
 *   <li><b>Liveness:</b> every request must lead to an entry; requests and entries are counted.</li>
 * </ul>
 *
 * <p>Only {@link AtomicInteger}s, no lock: the counters are independent.
 */
final class CriticalSectionMonitor {

    private final AtomicInteger inCS = new AtomicInteger();
    private final AtomicInteger maxInCS = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger entries = new AtomicInteger();

    void requested() {
        requests.incrementAndGet();
    }

    /** @throws SafetyViolation if another process is already in the critical section */
    void entered(PeerId process) {
        int now = inCS.incrementAndGet();
        maxInCS.accumulateAndGet(now, Math::max);
        entries.incrementAndGet();
        if (now > 1) {
            throw new SafetyViolation("SAFETY VIOLATION: " + process + " entered the critical section while "
                    + (now - 1) + " other process(es) were in it");
        }
    }

    void leaving() {
        inCS.decrementAndGet();
    }

    int requests() {
        return requests.get();
    }

    int entries() {
        return entries.get();
    }

    int maxInCS() {
        return maxInCS.get();
    }

    /** Thrown in the process thread that broke mutual exclusion. */
    static final class SafetyViolation extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        SafetyViolation(String message) {
            super(message);
        }
    }
}
