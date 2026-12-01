package peerdrive.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import peerdrive.common.Message;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.sim.CausalPair;
import peerdrive.sim.SimulationAnalysis;

/**
 * A deterministic scenario (no threads, no randomness) whose dates were computed by hand with the course
 * rules (PROJECT_PLAN.md M1.2 / M1.3).
 *
 * <pre>
 *  step  event  what                          Lamport H            vector V
 *   1    e11    P1 internal                   1                    {1:1}
 *   2    e12    P1 sends a to P2              2                    {1:2}
 *   3    e31    P3 internal                   1                    {3:1}
 *   4    e32    P3 sends b to P2              2                    {3:2}
 *   5    e21    P2 receives b (H=2)           max(0,2)+1 = 3       {2:1, 3:2}
 *   6    e22    P2 receives a (H=2)           max(3,2)+1 = 4       {1:2, 2:2, 3:2}
 *   7    e23    P2 sends c to P1              5                    {1:2, 2:3, 3:2}
 *   8    e13    P1 internal                   3                    {1:3}
 *   9    e14    P1 receives c (H=5)           max(3,5)+1 = 6       {1:4, 2:3, 3:2}
 * </pre>
 *
 * Total order by (H, i): e11 (1,1) &lt;&lt; e31 (1,3) &lt;&lt; e12 (2,1) &lt;&lt; e32 (2,3) &lt;&lt; e13 (3,1) &lt;&lt; e21 (3,2)
 * &lt;&lt; e22 (4,2) &lt;&lt; e23 (5,2) &lt;&lt; e14 (6,1).
 *
 * <p>Lamport's limitation, as in the course: H(e32) = 2 &lt; H(e13) = 3, yet e32 ‖ e13.
 */
class ScriptedScenarioTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);
    private static final PeerId P3 = PeerId.of(3);

    private final List<EventRecord> log = new ArrayList<>();
    private final ProcessClock c1 = new ProcessClock(P1, log::add);
    private final ProcessClock c2 = new ProcessClock(P2, log::add);
    private final ProcessClock c3 = new ProcessClock(P3, log::add);

    private List<EventRecord> runScenario() {
        c1.internal(EventMark.NONE, null);
        Message a = c1.send(MessageType.APP, null, P2).message();
        c3.internal(EventMark.NONE, null);
        Message b = c3.send(MessageType.APP, null, P2).message();
        c2.receive(b, EventMark.NONE, null);
        c2.receive(a, EventMark.NONE, null);
        Message c = c2.send(MessageType.APP, null, P1).message();
        c1.internal(EventMark.NONE, null);
        c1.receive(c, EventMark.NONE, null);
        return log;
    }

    private static EventRecord find(List<EventRecord> events, String name) {
        return events.stream().filter(e -> e.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void lamportDatesMatchTheHandComputation() {
        List<EventRecord> events = runScenario();
        Map<String, Integer> expected = Map.of("e11", 1, "e12", 2, "e31", 1, "e32", 2, "e21", 3, "e22", 4,
                "e23", 5, "e13", 3, "e14", 6);
        assertEquals(expected, events.stream().collect(Collectors.toMap(EventRecord::name, EventRecord::lamport)));
        assertEquals(2, find(events, "e12").message().lamport(), "the message carries the send date");
    }

    @Test
    void vectorClocksMatchTheHandComputation() {
        List<EventRecord> events = runScenario();
        assertEquals(Map.of(P2, 1, P3, 2), find(events, "e21").vector());
        assertEquals(Map.of(P1, 2, P2, 2, P3, 2), find(events, "e22").vector());
        assertEquals(Map.of(P1, 2, P2, 3, P3, 2), find(events, "e23").vector());
        assertEquals(Map.of(P1, 3), find(events, "e13").vector());
        assertEquals(Map.of(P1, 4, P2, 3, P3, 2), find(events, "e14").vector());
    }

    @Test
    void totalOrderMatchesTheHandComputation() {
        List<String> order = SimulationAnalysis.totalOrder(runScenario()).stream().map(EventRecord::name).toList();
        assertEquals(List.of("e11", "e31", "e12", "e32", "e13", "e21", "e22", "e23", "e14"), order);
    }

    @Test
    void causalityAndLamportLimitation() {
        List<EventRecord> events = runScenario();
        assertEquals(Ordering.BEFORE, SimulationAnalysis.compare(find(events, "e12"), find(events, "e22")));
        assertEquals(Ordering.BEFORE, SimulationAnalysis.compare(find(events, "e31"), find(events, "e14")),
                "transitive: e31 -> e32 -> e21 -> e22 -> e23 -> e14");
        assertEquals(Ordering.CONCURRENT, SimulationAnalysis.compare(find(events, "e32"), find(events, "e13")));

        List<CausalPair> limitations = SimulationAnalysis.lamportLimitations(events);
        assertTrue(limitations.stream().anyMatch(p -> p.first().name().equals("e32") && p.second().name().equals("e13")),
                "H(e32)=2 < H(e13)=3 yet e32 || e13");
        assertEquals(List.of(), SimulationAnalysis.clockViolations(events));
    }
}
