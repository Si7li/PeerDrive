package peerdrive.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import peerdrive.common.Manifest;
import peerdrive.common.PeerId;

/** M2.7: bully election of the tracker and recovery. */
@Timeout(120)
class ElectionTest {

    @TempDir
    Path dir;

    /** Every alive peer agrees that {@code expected} is the tracker, and exactly one peer runs it. */
    private static void awaitLeader(Cluster cluster, Peer expected) throws InterruptedException {
        Cluster.await(() -> cluster.alive().stream().allMatch(p -> expected.self().id().equals(p.leader()))
                && cluster.alive().stream().filter(Peer::isTracker).count() == 1 && expected.isTracker(), 10_000,
                "everybody follows " + expected.self().id());
    }

    private static Set<PeerId> ids(List<Peer> peers) {
        return peers.stream().map(p -> p.self().id()).collect(Collectors.toSet());
    }

    @Test
    void highestPeerTakesOverAndEverythingKeepsWorking() throws Exception {
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(1024, 0))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Peer d = cluster.join("D", a);
            Path notes = dir.resolve("src").resolve("notes.txt");
            Files.createDirectories(notes.getParent());
            Files.writeString(notes, "v1\n");
            a.share(notes);
            b.get("notes.txt");
            c.subscribe("notes.txt");

            cluster.crash(a); // the tracker's PC dies
            awaitLeader(cluster, d);
            assertTrue(cluster.saw("D", "I am the new tracker"));
            for (Peer p : List.of(b, c, d)) {
                Cluster.await(() -> p.memberIds().equals(ids(List.of(b, c, d))), 5000, "peers correct at " + p.self().name());
            }
            Cluster.await(() -> {
                try {
                    List<Peer.FileEntry> files = c.files();
                    return files.size() == 1 && files.get(0).holders().equals(List.of(b.self().id()))
                            && files.get(0).subscribers().equals(List.of(c.self().id()));
                } catch (TrackerUnavailableException e) {
                    return false;
                }
            }, 5000, "catalog and subscriptions rebuilt from re-registrations");

            b.lock("notes.txt");
            b.edit("notes.txt", "edited by B after the election");
            Manifest v2 = b.release("notes.txt");
            Cluster.await(() -> v2.equals(c.localManifest("notes.txt")), 5000, "C notified through the new tracker");

            Peer e = cluster.join("E", b); // B redirects to D
            assertEquals(PeerId.of(5), e.self().id(), "higher than every previous id");
            assertEquals(d.self().id(), e.leader(), "the joining higher peer does not take over");
            awaitLeader(cluster, d);

            cluster.crash(d); // kill the new tracker right away: E (5) is now the highest
            awaitLeader(cluster, e);
            cluster.crash(e);
            awaitLeader(cluster, c);
        }
    }

    @Test
    void lockingAndEditingDoNotNeedTheTracker() throws Exception {
        // Only the tracker dies. Its loss is handled locally (removed from At / FA at once, §3.4), so locking
        // and editing go on whether the election is still running or already over.
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(1024, 0))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Peer d = cluster.join("D", a);
            Path notes = dir.resolve("src").resolve("notes.txt");
            Files.createDirectories(notes.getParent());
            Files.writeString(notes, "v1\n");
            a.share(notes);
            b.get("notes.txt");
            c.get("notes.txt");
            Cluster.await(() -> b.memberIds().size() == 4 && c.memberIds().size() == 4, 3000, "membership");

            cluster.crash(a);
            b.lock("notes.txt"); // right away: A may still be in B's snapshot S, its removal unblocks the wait
            b.edit("notes.txt", "written right after the tracker died");
            Manifest v2 = b.release("notes.txt"); // PUBLISH, or UPDATE to every peer if no tracker yet
            c.lock("notes.txt"); // syncs with B's version (from the tracker, or the UPDATE seen in degraded mode)
            assertEquals(v2, c.localManifest("notes.txt"));
            c.edit("notes.txt", "and by C");
            c.release("notes.txt");
            awaitLeader(cluster, d);
            assertTrue(cluster.saw("B", "tracker P1 lost"));
        }
    }

    @Test
    void degradedModeUpdateDuringAnElectionGap() throws Exception {
        // Deterministic gap: B is made to forget the tracker, as between a leader loss and the COORDINATOR.
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(1024, 0))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Peer d = cluster.join("D", a);
            Path notes = dir.resolve("src").resolve("notes.txt");
            Files.createDirectories(notes.getParent());
            Files.writeString(notes, "v1\n");
            a.share(notes);
            b.get("notes.txt");
            c.subscribe("notes.txt");
            Cluster.await(() -> b.memberIds().size() == 4, 3000, "membership");

            b.forgetTrackerForTest();
            b.lock("notes.txt"); // Ricart-Agrawala does not need the tracker
            assertTrue(cluster.saw("B", "no tracker right now"), "sync used the latest version seen");
            b.edit("notes.txt", "edited by B during the gap");
            Manifest v2 = b.release("notes.txt");
            assertTrue(cluster.saw("B", "degraded mode"));
            Cluster.await(() -> v2.equals(c.localManifest("notes.txt")), 5000, "subscriber C got the direct UPDATE");
            assertTrue(cluster.saw("C", "UPDATE"));
            assertTrue(!cluster.saw("D", "UPDATE"), "D is not subscribed: it ignores the direct UPDATE");
            assertEquals(null, d.localManifest("notes.txt"));
        }
    }

    @Test
    void repeatedLeaderCrashesDuringLockActivityAreSafe() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            List<Peer> all = new ArrayList<>(List.of(a));
            for (String name : List.of("B", "C", "D", "E", "F")) {
                all.add(cluster.join(name, a));
            }
            for (Peer p : all) {
                Cluster.await(() -> p.memberIds().size() == 6, 5000, "membership");
            }
            AtomicInteger inCS = new AtomicInteger();
            AtomicInteger violations = new AtomicInteger();
            AtomicInteger entries = new AtomicInteger();
            AtomicBoolean stop = new AtomicBoolean();
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            List<Thread> lockers = new ArrayList<>();
            for (Peer p : all.subList(1, 4)) { // B, C, D: never killed
                Thread t = new Thread(() -> {
                    Random random = new Random(p.self().id().value());
                    try {
                        while (!stop.get()) {
                            p.lock("notes.txt");
                            if (inCS.incrementAndGet() > 1) {
                                violations.incrementAndGet();
                            }
                            entries.incrementAndGet();
                            Thread.sleep(random.nextInt(10));
                            inCS.decrementAndGet();
                            p.release("notes.txt");
                            Thread.sleep(random.nextInt(20));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                });
                t.start();
                lockers.add(t);
            }
            // Leaders in turn: A (bootstrap), then F, E, D as the highest alive.
            Peer leader = a;
            for (Peer next : List.of(all.get(5), all.get(4), all.get(3))) {
                Thread.sleep(300);
                int before = entries.get();
                cluster.crash(leader);
                awaitLeader(cluster, next);
                Cluster.await(() -> entries.get() > before + 3, 10_000, "locking continues");
                leader = next;
            }
            stop.set(true);
            for (Thread t : lockers) {
                t.join(10_000);
                assertTrue(!t.isAlive(), "a locker is stuck");
            }
            assertEquals(List.of(), failures);
            assertEquals(0, violations.get(), "Ricart-Agrawala safety across 3 leader crashes");
            assertTrue(entries.get() > 10);
        }
    }
}
