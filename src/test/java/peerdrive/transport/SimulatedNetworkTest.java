package peerdrive.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;

@Timeout(10)
class SimulatedNetworkTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);

    private final List<Thread> receivers = new ArrayList<>();
    private SimulatedNetwork network;

    @AfterEach
    void stop() throws InterruptedException {
        receivers.forEach(Thread::interrupt);
        for (Thread receiver : receivers) {
            receiver.join();
        }
        if (network != null) {
            network.shutdown();
        }
    }

    private void startReceiver(SimulatedTransport transport) {
        Thread thread = new Thread(() -> {
            try {
                transport.receiveLoop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        receivers.add(thread);
        thread.start();
    }

    private static Message app(PeerId from, long seq, PeerId to) {
        return Message.of(new MessageId(from, seq), MessageType.APP, to);
    }

    @Test
    void deliversEveryMessageToTheRightProcessAndBecomesQuiet() throws InterruptedException {
        network = new SimulatedNetwork(0, 20);
        SimulatedTransport t1 = network.register(P1, new Random(1));
        SimulatedTransport t2 = network.register(P2, new Random(2));
        List<Message> atP1 = Collections.synchronizedList(new ArrayList<>());
        List<Message> atP2 = Collections.synchronizedList(new ArrayList<>());
        t1.setHandler(atP1::add);
        t2.setHandler(atP2::add);
        startReceiver(t1);
        startReceiver(t2);

        for (int seq = 1; seq <= 20; seq++) {
            t1.send(P2, app(P1, seq, P2));
            t2.send(P1, app(P2, seq, P1));
        }

        assertTrue(network.awaitQuiescence(5_000));
        assertEquals(0, network.inFlight());
        assertEquals(20, atP2.size());
        assertEquals(20, atP1.size());
        assertTrue(atP2.stream().allMatch(m -> m.from().equals(P1) && m.to().equals(P2)));
        assertTrue(atP1.stream().allMatch(m -> m.from().equals(P2) && m.to().equals(P1)));
    }

    @Test
    void neverDeliversBeforeTheMinimumDelay() throws InterruptedException {
        network = new SimulatedNetwork(100, 120);
        SimulatedTransport t1 = network.register(P1, new Random(1));
        SimulatedTransport t2 = network.register(P2, new Random(2));
        t1.setHandler(m -> { });
        long[] receivedAt = new long[1];
        t2.setHandler(m -> receivedAt[0] = System.nanoTime());
        startReceiver(t2);

        long sentAt = System.nanoTime();
        t1.send(P2, app(P1, 1, P2));
        assertTrue(network.awaitQuiescence(5_000));

        long elapsedMs = (receivedAt[0] - sentAt) / 1_000_000;
        assertTrue(elapsedMs >= 100, "delivered after " + elapsedMs + " ms");
    }

    @Test
    void sameDelaySeedGivesSameDelays() {
        network = new SimulatedNetwork(0, 1_000);
        Random a = new Random(42);
        Random b = new Random(42);
        for (int i = 0; i < 100; i++) {
            assertEquals(network.nextDelay(a), network.nextDelay(b));
        }
    }

    @Test
    void rejectsInvalidSends() {
        network = new SimulatedNetwork(0, 0);
        SimulatedTransport t1 = network.register(P1, new Random(1));
        network.register(P2, new Random(2));

        assertThrows(IllegalArgumentException.class, () -> t1.send(P2, app(P2, 1, P2)), "forged sender");
        assertThrows(IllegalArgumentException.class, () -> t1.send(P2, app(P1, 1, P1)), "wrong destination");
        assertThrows(IllegalArgumentException.class,
                () -> t1.send(PeerId.of(9), app(P1, 1, PeerId.of(9))), "unknown destination");
        assertThrows(IllegalArgumentException.class, () -> network.register(P1, new Random()), "duplicate id");
        assertThrows(IllegalArgumentException.class, () -> new SimulatedNetwork(10, 5), "min > max");
    }
}
