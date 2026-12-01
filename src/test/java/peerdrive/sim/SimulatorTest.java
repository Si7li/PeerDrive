package peerdrive.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.common.MessageId;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

@Timeout(60)
class SimulatorTest {

    private static SimulationResult run(SimConfig config) throws InterruptedException {
        return new Simulator(config).run();
    }

    private static Set<MessageId> messageIds(SimulationResult result, EventKind kind) {
        return result.events().stream()
                .filter(e -> e.kind() == kind)
                .map(e -> e.message().id())
                .collect(Collectors.toSet());
    }

    @Test
    void everySentMessageIsReceivedExactlyOnceByItsDestination() throws InterruptedException {
        SimulationResult result = run(new SimConfig(3, 20, 0, 0, 50, 10, 50, 1));

        long sends = result.count(EventKind.SEND);
        assertTrue(sends > 0);
        assertEquals(sends, result.count(EventKind.RECEIVE));
        assertEquals(messageIds(result, EventKind.SEND), messageIds(result, EventKind.RECEIVE));
        assertEquals(sends, messageIds(result, EventKind.RECEIVE).size(), "a message was received twice");
        result.events().stream()
                .filter(e -> e.kind() == EventKind.RECEIVE)
                .forEach(e -> assertEquals(e.message().to(), e.process()));
        assertEquals(3 * 20, result.count(EventKind.INTERNAL) + sends, "each worker does exactly 20 actions");
    }

    @Test
    void eventIndicesOfEachProcessAreConsecutiveInPublicationOrder() throws InterruptedException {
        SimulationResult result = run(new SimConfig(4, 15, 0, 0, 30, 5, 60, 2));

        Map<PeerId, List<Integer>> indices = result.events().stream().collect(
                Collectors.groupingBy(EventRecord::process, Collectors.mapping(EventRecord::index, Collectors.toList())));
        assertEquals(4, indices.size());
        indices.forEach((process, list) -> {
            for (int i = 0; i < list.size(); i++) {
                assertEquals(i + 1, list.get(i), "event order of " + process);
            }
        });
    }

    @Test
    void channelsAreNotFifo() throws InterruptedException {
        // Delays vary a lot (0..200 ms) compared to the pause between sends (0..5 ms).
        SimulationResult result = run(new SimConfig(3, 30, 0, 0, 200, 5, 70, 3));
        assertFalse(result.outOfOrder().isEmpty(), "expected at least one out-of-order delivery");
    }

    @Test
    void sameSeedReplaysTheSameChoicesOfEveryProcess() throws InterruptedException {
        SimConfig config = new SimConfig(3, 25, 0, 0, 40, 5, 50, 42);
        assertEquals(workerChoices(run(config)), workerChoices(run(config)));

        SimConfig otherSeed = new SimConfig(3, 25, 0, 0, 40, 5, 50, 43);
        assertFalse(workerChoices(run(config)).equals(workerChoices(run(otherSeed))),
                "a different seed should give different choices");
    }

    /** Per process, the sequence of worker actions: "local" or the destination of each send. */
    private static Map<PeerId, List<String>> workerChoices(SimulationResult result) {
        return result.events().stream()
                .filter(e -> e.kind() != EventKind.RECEIVE)
                .collect(Collectors.groupingBy(EventRecord::process, Collectors.mapping(
                        e -> e.kind() == EventKind.INTERNAL ? "local" : "->" + e.counterpart(),
                        Collectors.toList())));
    }

    @Test
    void allThreadsAreStoppedAfterTheRun() throws InterruptedException {
        run(new SimConfig(5, 10, 0, 0, 30, 5, 50, 4));

        List<String> leftovers = Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.matches("P\\d+-(worker|receiver)") || name.startsWith("sim-delay-"))
                .toList();
        assertEquals(List.of(), leftovers);
    }

    @Test
    void singleProcessOnlyHasInternalEvents() throws InterruptedException {
        SimulationResult result = run(new SimConfig(1, 5, 0, 0, 10, 0, 100, 5));
        assertEquals(5, result.count(EventKind.INTERNAL));
        assertEquals(0, result.count(EventKind.SEND));
    }

    @Test
    void aSimulatorRunsOnlyOnce() throws InterruptedException {
        Simulator simulator = new Simulator(new SimConfig(2, 1, 0, 0, 0, 0, 50, 6));
        simulator.run();
        assertThrows(IllegalStateException.class, simulator::run);
    }

    @Test
    void clocksAreConsistentAndLamportLimitationIsFound() throws InterruptedException {
        for (long seed = 1; seed <= 10; seed++) {
            SimulationResult result = run(new SimConfig(3, 15, 2, 0, 50, 10, 50, seed));
            assertEquals(List.of(), SimulationAnalysis.clockViolations(result.events()), "seed " + seed);
            assertFalse(SimulationAnalysis.lamportLimitations(result.events()).isEmpty(),
                    "a typical run with N=3 has a pair with H(e) < H(e') and e || e' (seed " + seed + ")");
            assertTrue(result.mutex().safe() && result.mutex().live());
            assertEquals(result.mutex().expectedMessages(), result.mutex().messages());
        }
    }
}
