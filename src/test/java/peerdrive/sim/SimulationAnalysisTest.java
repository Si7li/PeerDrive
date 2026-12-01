package peerdrive.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

class SimulationAnalysisTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);
    private static final PeerId P3 = PeerId.of(3);

    private static EventRecord receive(PeerId receiver, int index, PeerId sender, long seq) {
        return EventRecord.of(receiver, index, EventKind.RECEIVE,
                Message.of(new MessageId(sender, seq), MessageType.APP, receiver));
    }

    @Test
    void inOrderChannelsHaveNoOutOfOrderDelivery() {
        List<EventRecord> events = List.of(
                receive(P2, 1, P1, 1),
                receive(P2, 2, P1, 3),
                receive(P2, 3, P1, 4));
        assertTrue(SimulationAnalysis.outOfOrderDeliveries(events).isEmpty());
    }

    @Test
    void detectsALaterMessageReceivedFirst() {
        List<EventRecord> events = List.of(
                receive(P2, 1, P1, 2),
                receive(P2, 2, P1, 1));
        assertEquals(List.of(new OutOfOrderDelivery(P1, P2, new MessageId(P1, 2), new MessageId(P1, 1))),
                SimulationAnalysis.outOfOrderDeliveries(events));
    }

    @Test
    void channelsAreIndependent() {
        // P1 sent m1.1 to P2 and m1.2 to P3: no single channel is out of order.
        List<EventRecord> events = List.of(
                receive(P3, 1, P1, 2),
                receive(P2, 1, P1, 1));
        assertTrue(SimulationAnalysis.outOfOrderDeliveries(events).isEmpty());

        // Different senders to the same receiver are independent too.
        List<EventRecord> mixed = List.of(
                receive(P3, 1, P1, 5),
                receive(P3, 2, P2, 1));
        assertTrue(SimulationAnalysis.outOfOrderDeliveries(mixed).isEmpty());
    }

    @Test
    void ignoresInternalAndSendEvents() {
        List<EventRecord> events = List.of(
                EventRecord.of(P1, 1, EventKind.INTERNAL, null),
                EventRecord.of(P1, 2, EventKind.SEND, Message.of(new MessageId(P1, 1), MessageType.APP, P2)));
        assertTrue(SimulationAnalysis.outOfOrderDeliveries(events).isEmpty());
    }
}
