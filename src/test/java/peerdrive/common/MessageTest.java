package peerdrive.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MessageTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);

    @Test
    void ofCreatesAMessageWithoutClocksOrPayload() {
        Message m = Message.of(new MessageId(P1, 3), MessageType.APP, P2);
        assertEquals(P1, m.from());
        assertEquals(P2, m.to());
        assertEquals(0, m.lamport());
        assertTrue(m.vector().isEmpty());
        assertTrue(m.payload().isEmpty());
    }

    @Test
    void nullPayloadAndVectorBecomeEmpty() {
        Message m = new Message(new MessageId(P1, 1), MessageType.APP, P2, null, 0, null, null);
        assertEquals(Map.of(), m.payload());
        assertEquals(Map.of(), m.vector());
    }

    @Test
    void payloadAndVectorAreFrozenCopies() {
        Map<String, String> payload = new HashMap<>(Map.of("index", "7"));
        Map<PeerId, Integer> vector = new HashMap<>(Map.of(P1, 4));
        Message m = new Message(new MessageId(P1, 1), MessageType.APP, P2, "notes.txt", 5, vector, payload);

        payload.put("index", "8");
        vector.put(P1, 9);
        assertEquals("7", m.payload().get("index"), "changing the caller's map must not change the message");
        assertEquals(4, m.vector().get(P1));
        assertThrows(UnsupportedOperationException.class, () -> m.payload().put("x", "y"));
    }

    @Test
    void rejectsInvalidMessages() {
        assertThrows(NullPointerException.class, () -> Message.of(null, MessageType.APP, P2));
        assertThrows(NullPointerException.class, () -> Message.of(new MessageId(P1, 1), null, P2));
        assertThrows(NullPointerException.class, () -> Message.of(new MessageId(P1, 1), MessageType.APP, null));
        assertThrows(IllegalArgumentException.class,
                () -> new Message(new MessageId(P1, 1), MessageType.APP, P2, null, -1, null, null));
    }

    @Test
    void noJavaSerialization() {
        // PROJECT_PLAN.md §0 / §5.2.1: messages travel as text lines, never as serialized objects.
        assertFalse(Serializable.class.isAssignableFrom(Message.class));
        assertFalse(Serializable.class.isAssignableFrom(MessageId.class));
        assertFalse(Serializable.class.isAssignableFrom(PeerId.class));
    }
}
