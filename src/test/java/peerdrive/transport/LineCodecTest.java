package peerdrive.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;

class LineCodecTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P3 = PeerId.of(3);
    private static final PeerId P5 = PeerId.of(5);

    @Test
    void controlLineRoundTripAndFieldOrder() {
        Line line = Line.of("REGISTER").with("port", 6003).with("name", "C").with("nonce", "5d1e07");
        String text = LineCodec.encode(line);
        assertEquals("REGISTER|name=C|nonce=5d1e07|port=6003|.", text, "sorted payload keys, end marker");
        assertEquals(line, LineCodec.decode(text));
        assertEquals("WHO_IS_TRACKER|.", LineCodec.encode(Line.of("WHO_IS_TRACKER")));
        assertEquals(Line.of("WHO_IS_TRACKER"), LineCodec.decode("WHO_IS_TRACKER|."));
    }

    @Test
    void awkwardValuesRoundTrip() {
        String[] values = {"a|b", "x=y=z", "back\\slash", "two\nlines\r\n", "", "\\p literally", "élève 日本 🚀",
            "|", "\\", "trailing\\"};
        for (String value : values) {
            Line line = Line.of("UPDATE").with("text", value).with("name", value);
            String text = LineCodec.encode(line);
            assertFalse(text.contains("\n") || text.contains("\r"), "one physical line");
            assertEquals(line, LineCodec.decode(text), "round trip of [" + value + "]");
        }
    }

    @Test
    void binaryRoundTripThroughBase64() {
        byte[] data = new byte[70_000];
        new Random(1).nextBytes(data);
        Line line = Line.of("CHUNK").with("data", LineCodec.encodeBytes(data));
        Line decoded = LineCodec.decode(LineCodec.encode(line));
        assertArrayEquals(data, LineCodec.decodeBytes(decoded.require("data")));
        assertThrows(LineFormatException.class, () -> LineCodec.decodeBytes("not*base64"));
    }

    @Test
    void messageRoundTripWithHeader() {
        Message request = new Message(new MessageId(P3, 17), MessageType.REQUEST, P5, "notes.txt", 12,
                Map.of(P1, 4, P3, 7, P5, 2), null);
        Line line = LineCodec.toLine(request);
        assertEquals("REQUEST|id=3.17|to=5|res=notes.txt|lc=12|vc=1:4,3:7,5:2|.", LineCodec.encode(line));
        assertEquals(request, LineCodec.toMessage(LineCodec.decode(LineCodec.encode(line))));

        Message chunk = new Message(new MessageId(P1, 88), MessageType.CHUNK, P3, "photo|1.jpg", 40,
                Map.of(P1, 12), Map.of("index", "7", "ver", "1:2", "data", "iVBORw0K"));
        String text = LineCodec.encode(LineCodec.toLine(chunk).with(LineCodec.LS, 57));
        assertEquals("CHUNK|ls=57|id=1.88|to=3|res=photo\\p1.jpg|lc=40|vc=1:12|data=iVBORw0K|index=7|ver=1:2|.", text);
        assertEquals(chunk, LineCodec.toMessage(LineCodec.decode(text)), "ls is not part of the payload");

        Message noResource = Message.of(new MessageId(P1, 1), MessageType.PING, P3);
        assertEquals(noResource, LineCodec.toMessage(LineCodec.toLine(noResource)));
    }

    @Test
    void reservedPayloadKeysAreRefused() {
        Message bad = new Message(new MessageId(P1, 1), MessageType.CHUNK, P3, null, 0, null, Map.of("lc", "9"));
        assertThrows(IllegalArgumentException.class, () -> LineCodec.toLine(bad));
    }

    @Test
    void lineCutAnywhereBeforeItsEndMarkerIsRejected() {
        String text = LineCodec.encode(LineCodec.toLine(new Message(new MessageId(P3, 17), MessageType.REQUEST, P5,
                "notes.txt", 12, Map.of(P3, 7), null)));
        for (int cut = 0; cut < text.length(); cut++) {
            String partial = text.substring(0, cut);
            assertThrows(LineFormatException.class, () -> LineCodec.decode(partial), "cut at " + cut + ": " + partial);
        }
        assertTrue(LineCodec.decode(text).has("lc"));
    }

    @Test
    void malformedLinesAreRejected() {
        String[] bad = {"", "|.", "NOPE|.", "REGISTER|name|.", "REGISTER|=x|.", "REGISTER|a=1|a=2|.",
            "REGISTER|name=bad\\q|.", "REGISTER|name=dangling\\|.", "register|.", "REGISTER|name=C"};
        for (String text : bad) {
            assertThrows(LineFormatException.class, () -> LineCodec.decode(text), text);
        }
        assertThrows(LineFormatException.class, () -> LineCodec.toMessage(LineCodec.decode("REQUEST|id=x|to=1|lc=1|vc=|.")));
        assertThrows(LineFormatException.class, () -> LineCodec.toMessage(LineCodec.decode("REQUEST|id=1.1|to=2|lc=-1|vc=|.")));
        assertThrows(LineFormatException.class, () -> LineCodec.toMessage(LineCodec.decode("REQUEST|id=1.1|to=2|lc=1|vc=1:x|.")));
    }

    @Test
    void indexedPeerFields() {
        PeerInfo a = new PeerInfo(P1, "Alice | admin", "192.168.1.10", 6001);
        Line line = Line.of("REGISTER_OK").withAll(a.toFields("peer.0.")).with("peers", 1);
        assertEquals(a, PeerInfo.fromFields(LineCodec.decode(LineCodec.encode(line)), "peer.0."));
    }

    @Test
    void vectorsAndIdLists() {
        assertEquals("1:4,3:7", LineCodec.formatVector(Map.of(P3, 7, P1, 4)));
        assertEquals(Map.of(P3, 7, P1, 4), LineCodec.parseVector("1:4,3:7"));
        assertEquals(Map.of(), LineCodec.parseVector(""));
        assertEquals("1,3", LineCodec.formatIds(java.util.List.of(P1, P3)));
        assertEquals(java.util.List.of(P1, P3), LineCodec.parseIds("1,3"));
    }
}
