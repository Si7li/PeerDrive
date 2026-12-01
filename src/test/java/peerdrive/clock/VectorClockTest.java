package peerdrive.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import peerdrive.common.PeerId;

class VectorClockTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);
    private static final PeerId P3 = PeerId.of(3);

    @Test
    void everyEventIncrementsTheOwnEntry() {
        VectorClock clock = new VectorClock(P2);
        assertEquals(Map.of(P2, 1), clock.tick());
        assertEquals(Map.of(P2, 2), clock.tick());
        assertEquals(0, clock.get(P1), "missing entry counts as 0");
    }

    @Test
    void receiveTakesTheMaximumOfEachEntryThenIncrementsTheOwnEntry() {
        VectorClock clock = new VectorClock(P2);
        clock.tick(); // {2:1}
        Map<PeerId, Integer> after = clock.onReceive(Map.of(P1, 3, P2, 0, P3, 1));
        assertEquals(Map.of(P1, 3, P2, 2, P3, 1), after);
        after = clock.onReceive(Map.of(P1, 1)); // older information changes nothing but the own entry
        assertEquals(Map.of(P1, 3, P2, 3, P3, 1), after);
    }

    @Test
    void snapshotsAreIndependentCopies() {
        VectorClock clock = new VectorClock(P1);
        Map<PeerId, Integer> before = clock.tick();
        clock.tick();
        assertEquals(Map.of(P1, 1), before);
    }

    @Test
    void comparison() {
        assertEquals(Ordering.EQUAL, VectorClock.compare(Map.of(P1, 1), Map.of(P1, 1, P2, 0)));
        assertEquals(Ordering.BEFORE, VectorClock.compare(Map.of(P1, 1), Map.of(P1, 1, P2, 1)));
        assertEquals(Ordering.AFTER, VectorClock.compare(Map.of(P1, 2, P2, 1), Map.of(P1, 1, P2, 1)));
        assertEquals(Ordering.CONCURRENT, VectorClock.compare(Map.of(P1, 2), Map.of(P2, 1)));
        assertEquals(Ordering.CONCURRENT, VectorClock.compare(Map.of(P1, 2, P2, 1), Map.of(P1, 1, P2, 2)));
        assertEquals(Ordering.BEFORE, VectorClock.compare(Map.of(), Map.of(P3, 1)), "empty is before everything");
    }

    @Test
    void format() {
        assertEquals("{1:2, 2:3, 3:1}", VectorClock.format(Map.of(P3, 1, P1, 2, P2, 3)));
        assertEquals("{}", VectorClock.format(Map.of()));
    }
}
