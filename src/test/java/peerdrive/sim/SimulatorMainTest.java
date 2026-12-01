package peerdrive.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;

class SimulatorMainTest {

    @Test
    void parsesAllOptions() {
        SimConfig config = SimulatorMain.parse(new String[] {
            "--n", "5", "--events", "40", "--cs-requests", "3", "--min-delay", "1", "--max-delay", "9", "--max-pause", "3", "--seed", "42"});
        assertEquals(new SimConfig(5, 40, 3, 1, 9, 3, SimConfig.DEFAULT_SEND_PERCENT, 42), config);
    }

    @Test
    void usesDefaultsForMissingOptions() {
        SimConfig config = SimulatorMain.parse(new String[] {"--seed", "7"});
        assertEquals(SimConfig.defaults(7), config);
    }

    @Test
    void rejectsBadArguments() {
        assertThrows(IllegalArgumentException.class, () -> SimulatorMain.parse(new String[] {"--bogus", "1"}));
        assertThrows(IllegalArgumentException.class, () -> SimulatorMain.parse(new String[] {"--n"}));
        assertThrows(IllegalArgumentException.class, () -> SimulatorMain.parse(new String[] {"--n", "three"}));
        assertThrows(IllegalArgumentException.class, () -> SimulatorMain.parse(new String[] {"--n", "0"}));
        assertThrows(IllegalArgumentException.class,
                () -> SimulatorMain.parse(new String[] {"--min-delay", "50", "--max-delay", "10"}));
    }

    @Test
    void helpIsRecognised() {
        assertThrows(SimulatorMain.HelpRequested.class, () -> SimulatorMain.parse(new String[] {"--help"}));
    }

    @Test
    void printerFormatsEachKindOfEvent() {
        ConsoleEventPrinter printer = new ConsoleEventPrinter(System.out, 3);
        PeerId p1 = PeerId.of(1);
        PeerId p2 = PeerId.of(2);
        PeerId p3 = PeerId.of(3);
        Message app = new Message(new MessageId(p1, 1), MessageType.APP, p2, null, 2, Map.of(p1, 2), null);
        Message req2 = new Message(new MessageId(p1, 2), MessageType.REQUEST, p2, "cs", 7, Map.of(p1, 4), null);
        Message req3 = new Message(new MessageId(p1, 3), MessageType.REQUEST, p3, "cs", 7, Map.of(p1, 4), null);

        assertEquals("[P1] e11   H=(1,1)  V={1:1, 2:0, 3:0}    LOCAL",
                printer.format(new EventRecord(p1, 1, EventKind.INTERNAL, 1, Map.of(p1, 1), null, EventMark.NONE, null)));
        assertEquals("[P1] e12   H=(1,2)  V={1:2, 2:0, 3:0}    SEND   APP m1.1 -> P2",
                printer.format(new EventRecord(p1, 2, EventKind.SEND, 2, Map.of(p1, 2), List.of(app), EventMark.NONE, null)));
        assertEquals("[P2] e2.10 H=(2,5)  V={1:2, 2:10, 3:0}   RECV   APP m1.1 from P1",
                printer.format(new EventRecord(p2, 10, EventKind.RECEIVE, 5, Map.of(p1, 2, p2, 10), List.of(app),
                        EventMark.NONE, null)));
        assertEquals("[P1] e14   H=(1,7)  V={1:4, 2:0, 3:0}    SEND   REQUEST(cs, 7) -> P2, P3",
                printer.format(new EventRecord(p1, 4, EventKind.SEND, 7, Map.of(p1, 4), List.of(req2, req3),
                        EventMark.CS_REQUEST, null)));
        assertEquals("[P3] e35   H=(3,8)  V={1:4, 2:0, 3:5}    DEFER  REQUEST(cs, 7) m1.3 from P1  ((7,1) > (5,3))",
                printer.format(new EventRecord(p3, 5, EventKind.RECEIVE, 8, Map.of(p1, 4, p3, 5), List.of(req3),
                        EventMark.CS_DEFER, "(7,1) > (5,3)")));
    }

    @Test
    void eventNamesFollowTheCourse() {
        assertEquals("e23", EventRecord.of(PeerId.of(2), 3, EventKind.INTERNAL, null).name());
        assertEquals("e2.13", EventRecord.of(PeerId.of(2), 13, EventKind.INTERNAL, null).name());
        assertEquals("e10.4", EventRecord.of(PeerId.of(10), 4, EventKind.INTERNAL, null).name());
    }
}
