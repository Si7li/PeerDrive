package peerdrive.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

/** M2.1 and M2.2 checks with real sockets. */
@Timeout(60)
class MembershipAndClocksTest {

    @TempDir
    Path dir;

    @Test
    void joinRedirectAndCrashDetection() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", b); // B is not the tracker: JOIN_REDIRECT to A
            Peer d = cluster.join("D", a);
            assertTrue(cluster.saw("C", "JOIN_REDIRECT"));
            assertEquals(PeerId.of(3), c.self().id());

            Set<PeerId> all = Set.of(PeerId.of(1), PeerId.of(2), PeerId.of(3), PeerId.of(4));
            for (Peer p : List.of(a, b, c, d)) {
                Cluster.await(() -> p.memberIds().equals(all), 5000, p.self().name() + " sees everybody");
                assertEquals(PeerId.of(1), p.leader());
            }

            cluster.crash(c); // no LEAVE
            for (Peer p : List.of(a, b, d)) {
                Cluster.await(() -> !p.memberIds().contains(PeerId.of(3)), 5000, "C removed at " + p.self().name());
            }
            assertTrue(cluster.saw("A", "left (timeout)"), "the tracker's heartbeat timeout confirmed it");

            b.quit(); // clean LEAVE
            Cluster.await(() -> !a.memberIds().contains(PeerId.of(2)) && !d.memberIds().contains(PeerId.of(2)),
                    3000, "B left cleanly");
            assertTrue(cluster.saw("A", "left (leave)"));
        }
    }

    @Test
    void pingShowsClockUpdatesOnBothSides() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            List<EventRecord> eventsA = new CopyOnWriteArrayList<>();
            List<EventRecord> eventsB = new CopyOnWriteArrayList<>();
            a.events().subscribe(eventsA::add);
            b.events().subscribe(eventsB::add);

            a.ping(b.self().id());
            Cluster.await(() -> !eventsB.isEmpty(), 3000, "PING received");
            b.ping(a.self().id());
            Cluster.await(() -> eventsA.size() == 2, 3000, "PING back");

            EventRecord sendA = eventsA.get(0);
            EventRecord recvB = eventsB.get(0);
            assertEquals(EventKind.SEND, sendA.kind());
            assertEquals(MessageType.PING, recvB.message().type());
            assertEquals(1, sendA.lamport());
            assertEquals(2, recvB.lamport(), "max(0, 1) + 1: lc decoded from the line");
            assertEquals(java.util.Map.of(PeerId.of(1), 1, PeerId.of(2), 1), recvB.vector(), "vc decoded and merged");
            EventRecord recvA = eventsA.get(1);
            assertEquals(4, recvA.lamport(), "B sent at 3, A: max(1, 3) + 1");
            assertEquals(java.util.Map.of(PeerId.of(1), 2, PeerId.of(2), 2), recvA.vector());
        }
    }
}
