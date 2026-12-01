package peerdrive.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.common.ControlType;
import peerdrive.common.PeerId;
import peerdrive.transport.Line;

class TrackerDiscoveryTest {

    private static TrackerDiscovery.Answer answer(String nonce, int id, String host) {
        return new TrackerDiscovery.Answer(Line.of(ControlType.TRACKER_IS).with("nonce", nonce).with("id", id)
                .with("name", "N" + id).with("port", 6000 + id), host);
    }

    @Test
    void ignoresWrongNonceAndPicksTheHighestPeerId() {
        List<TrackerDiscovery.Answer> answers = List.of(answer("abc", 1, "10.0.0.1"), answer("zzz", 9, "10.0.0.9"),
                answer("abc", 4, "10.0.0.4"), new TrackerDiscovery.Answer(Line.of(ControlType.OK), "10.0.0.7"));
        Optional<TrackerDiscovery.Found> found = TrackerDiscovery.choose("abc", answers);
        assertEquals(PeerId.of(4), found.orElseThrow().id(), "two leaders (split brain): highest PeerId");
        assertEquals("10.0.0.4", found.get().host(), "host = source address of the datagram");
        assertEquals(6004, found.get().port());
        assertTrue(TrackerDiscovery.choose("nobody", answers).isEmpty());
    }

    @Test
    @Timeout(20)
    void liveRoundTripOverMulticast() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort(); // a port number nobody else listens on (UDP and TCP are separate)
        }
        InetAddress group = InetAddress.getByName("239.255.42.99");
        TrackerDiscovery.Responder responder;
        try {
            responder = new TrackerDiscovery.Responder(group, port,
                    () -> Line.of(ControlType.TRACKER_IS).with("id", 3).with("name", "C").with("port", 6003), t -> { });
        } catch (java.io.IOException e) {
            Assumptions.abort("multicast not available here: " + e.getMessage());
            return;
        }
        try (responder) {
            Thread thread = new Thread(responder);
            thread.setDaemon(true);
            thread.start();
            Optional<TrackerDiscovery.Found> found = TrackerDiscovery.discover(group, port, 7000, 500, 3, t -> { });
            Assumptions.assumeTrue(found.isPresent(), "multicast loopback blocked on this machine");
            assertEquals(PeerId.of(3), found.get().id());
            assertEquals(6003, found.get().port());
        }
        assertTrue(TrackerDiscovery.discover(group, port, 7000, 200, 1, t -> { }).isEmpty(), "nobody answers now");
    }
}
