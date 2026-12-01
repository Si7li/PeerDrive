package peerdrive.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import peerdrive.common.PeerId;

class LamportClockTest {

    @Test
    void startsAtZero() {
        assertEquals(0, new LamportClock().get());
    }

    @Test
    void internalAndSendEventsAddOne() {
        LamportClock clock = new LamportClock();
        assertEquals(1, clock.tick());
        assertEquals(2, clock.tick());
        assertEquals(2, clock.get());
    }

    @Test
    void receiveTakesTheMaximumPlusOne() {
        LamportClock clock = new LamportClock();
        clock.tick(); // H = 1
        assertEquals(6, clock.onReceive(5), "max(1, 5) + 1");
        assertEquals(7, clock.onReceive(2), "max(6, 2) + 1: an older date still advances the clock by one");
        assertEquals(8, clock.onReceive(7), "max(7, 7) + 1");
        assertThrows(IllegalArgumentException.class, () -> clock.onReceive(-1));
    }

    @Test
    void isThreadSafe() throws InterruptedException {
        LamportClock clock = new LamportClock();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            threads.add(new Thread(() -> {
                for (int i = 0; i < 10_000; i++) {
                    clock.tick();
                }
            }));
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(80_000, clock.get(), "no increment lost");
    }

    @Test
    void totalOrderComparesDateThenProcess() {
        PeerId p1 = PeerId.of(1);
        PeerId p2 = PeerId.of(2);
        assertTrue(new LamportDate(3, p2).isBefore(new LamportDate(4, p1)), "smaller H first");
        assertTrue(new LamportDate(4, p1).isBefore(new LamportDate(4, p2)), "same H: smaller process first");
        assertEquals(0, new LamportDate(4, p1).compareTo(new LamportDate(4, p1)));
        assertEquals("(7,1)", new LamportDate(7, p1).toString());
    }
}
