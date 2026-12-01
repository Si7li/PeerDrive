package peerdrive.tracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import peerdrive.common.ControlType;
import peerdrive.common.Manifest;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.transport.Line;

class TrackerServiceTest {

    private static final PeerId P1 = PeerId.of(1);

    record Sent(PeerId to, Line line) {
    }

    private final List<Sent> sent = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000);
    private final TrackerService tracker = new TrackerService(new PeerInfo(P1, "A", "localhost", 6001), List.of(), 0,
            100, 500, (to, line) -> sent.add(new Sent(to, line)), text -> { }, now::get);

    private Line register(String name, String nonce) {
        return tracker.handle(Line.of(ControlType.REGISTER).with("name", name).with("port", 6000 + name.charAt(0))
                .with("nonce", nonce), "10.0.0." + name.charAt(0), "10.0.0.1");
    }

    private List<Line> sentTo(PeerId to, ControlType type) {
        return sent.stream().filter(s -> s.to().equals(to) && s.line().is(type)).map(Sent::line).toList();
    }

    private static Manifest manifest(String name, Map<PeerId, Integer> version) {
        return new Manifest(name, 3, 1024, List.of("aa"), version, version.keySet().iterator().next());
    }

    @Test
    void idsAreAssignedInIncreasingOrderAndAnnounced() {
        Line b = register("B", "n1");
        Line c = register("C", "n2");
        assertEquals("2", b.get("id"));
        assertEquals("3", c.get("id"));
        assertEquals("1", c.get("leader"));
        assertEquals(3, c.intValue("peers"));
        assertEquals("10.0.0.1", c.get("peer.0.host"), "the leader is shown with the address the newcomer reached");
        assertEquals(1, sentTo(PeerId.of(2), ControlType.PEER_JOINED).size(), "B hears that C joined");
        assertEquals(2, sentTo(P1, ControlType.PEER_JOINED).size(), "the leader's own peer hears both");
    }

    @Test
    void repeatedRegisterWithTheSameNonceGetsTheSamePeerId() {
        Line first = register("B", "same-nonce");
        int announcements = sent.size();
        Line again = register("B", "same-nonce");
        assertEquals(first.get("id"), again.get("id"));
        assertEquals(announcements, sent.size(), "no second PEER_JOINED");
        assertEquals("3", register("C", "other").get("id"));
    }

    @Test
    void reRegistrationKeepsTheIdAndIdsContinueAboveTheHighestSeen() {
        Line ok = tracker.handle(Line.of(ControlType.REGISTER).with("name", "D").with("port", 6004).with("id", 7)
                .with("maxSeen", 9), "10.0.0.4", "10.0.0.1");
        assertEquals("7", ok.get("id"));
        assertEquals("10", register("E", "n").get("id"), "never reuses 8 or 9: they may have existed");
    }

    @Test
    void silentMembersAreAnnouncedAsLeft() {
        register("B", "n1");
        register("C", "n2");
        now.addAndGet(300);
        tracker.onHeartbeat(PeerId.of(2));
        assertEquals(1, sentTo(PeerId.of(2), ControlType.HEARTBEAT_ACK).size());
        now.addAndGet(300); // C silent for 600 ms > 500, B for 300 ms
        tracker.checkTimeouts();
        List<Line> left = sentTo(PeerId.of(2), ControlType.PEER_LEFT);
        assertEquals(1, left.size());
        assertEquals("3", left.get(0).get("id"));
        assertEquals("timeout", left.get(0).get("reason"));
        assertEquals(2, tracker.members().size());
    }

    @Test
    void suspicionIsConfirmedOrRejected() {
        register("B", "n1");
        register("C", "n2");
        Line alive = tracker.handle(Line.of(ControlType.SUSPECT).with("from", 2).with("id", 3), "", "");
        assertTrue(alive.is(ControlType.PEER_ALIVE), "C registered just now");

        now.addAndGet(250); // > 2 heartbeats without news from C
        tracker.onHeartbeat(PeerId.of(2));
        Line pending = tracker.handle(Line.of(ControlType.SUSPECT).with("from", 2).with("id", 3), "", "");
        assertEquals("pending", pending.get("status"));

        Line unknown = tracker.handle(Line.of(ControlType.SUSPECT).with("from", 2).with("id", 42), "", "");
        assertTrue(unknown.is(ControlType.PEER_LEFT));
    }

    @Test
    void publishNotifiesOnlySubscribers() {
        register("B", "n1");
        register("C", "n2");
        register("D", "n3");
        PeerId b = PeerId.of(2);
        PeerId c = PeerId.of(3);
        PeerId d = PeerId.of(4);
        tracker.handle(Line.of(ControlType.SUBSCRIBE).with("from", 2).with("name", "notes.txt"), "", "");
        tracker.handle(Line.of(ControlType.SUBSCRIBE).with("from", 3).with("name", "notes.txt"), "", "");
        tracker.handle(Line.of(ControlType.SHARE).with("from", 1).withAll(manifest("notes.txt", Map.of(P1, 1)).toFields("")), "", "");

        Line ok = tracker.handle(Line.of(ControlType.PUBLISH).with("from", 2)
                .withAll(manifest("notes.txt", Map.of(P1, 1, b, 1)).toFields("")), "", "");
        assertTrue(ok.is(ControlType.OK));
        assertEquals(0, sentTo(b, ControlType.UPDATE).size(), "not to the publisher");
        assertEquals(1, sentTo(c, ControlType.UPDATE).size());
        assertEquals(0, sentTo(d, ControlType.UPDATE).size(), "D did not subscribe");
        assertEquals(java.util.Set.of(b), tracker.holderIds("notes.txt"));

        Line stale = tracker.handle(Line.of(ControlType.PUBLISH).with("from", 3)
                .withAll(manifest("notes.txt", Map.of(P1, 1)).toFields("")), "", "");
        assertTrue(stale.is(ControlType.ERROR), "an older version is refused");
    }

    @Test
    void holdersGrowWhenPeersShareTheSameVersion() {
        register("B", "n1");
        Manifest m = manifest("photo.jpg", Map.of(P1, 1));
        tracker.handle(Line.of(ControlType.SHARE).with("from", 1).withAll(m.toFields("")), "", "");
        tracker.handle(Line.of(ControlType.SHARE).with("from", 2).withAll(m.toFields("")), "", "");
        Line holders = tracker.handle(Line.of(ControlType.WHO_HAS).with("from", 2).with("name", "photo.jpg"), "", "");
        assertEquals("1,2", holders.get("holders"));
        Line files = tracker.handle(Line.of(ControlType.LIST_FILES).with("from", 2), "", "");
        assertEquals("photo.jpg", files.get("file.0.name"));
    }

    @Test
    void requestsFromNonMembersAreRefused() {
        Line answer = tracker.handle(Line.of(ControlType.LIST_FILES).with("from", 9), "", "");
        assertTrue(answer.is(ControlType.PEER_LEFT));
    }
}
