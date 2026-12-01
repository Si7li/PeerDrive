package peerdrive.mutex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import peerdrive.sim.MutexStats;
import peerdrive.sim.SimConfig;
import peerdrive.sim.SimulationResult;
import peerdrive.sim.Simulator;

/**
 * PROJECT_PLAN.md M1.4: 100 simulated runs each for N = 3, 5, 10 with random delays (non-FIFO channels).
 * Every run must have zero safety violations (a violation makes the run fail), every request served and
 * exactly 2(N−1) REQUEST + REPLY messages per entry.
 */
class RicartAgrawalaStressTest {

    private static final int RUNS = 100;

    @ParameterizedTest(name = "N = {0}")
    @ValueSource(ints = {3, 5, 10})
    @Timeout(300)
    void safetyLivenessAndMessageCount(int n) throws InterruptedException {
        for (int run = 0; run < RUNS; run++) {
            long seed = 1000L * n + run;
            SimConfig config = new SimConfig(n, 3, 3, 0, 4, 2, 50, seed);
            SimulationResult result = new Simulator(config).run(); // throws on a safety violation
            MutexStats mutex = result.mutex();
            String where = "N=" + n + " seed=" + seed;
            assertTrue(mutex.safe(), "safety, " + where);
            assertEquals(n * 3, mutex.requests(), where);
            assertTrue(mutex.live(), "liveness, " + where);
            assertEquals(mutex.expectedMessages(), mutex.messages(), "2(N-1) per entry, " + where);
            assertEquals(mutex.requestMessages(), mutex.replyMessages(), where);
        }
    }
}
