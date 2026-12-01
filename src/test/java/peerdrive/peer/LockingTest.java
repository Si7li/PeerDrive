package peerdrive.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** M2.3: the Part 1 Ricart–Agrawala class over sockets, one instance per file. */
@Timeout(120)
class LockingTest {

    @TempDir
    Path dir;

    private final AtomicInteger inCS = new AtomicInteger();
    private final AtomicInteger violations = new AtomicInteger();
    private final AtomicInteger entries = new AtomicInteger();
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();

    /** A thread that locks and releases {@code file} {@code cycles} times, checking mutual exclusion. */
    private Thread locker(Peer peer, String file, int cycles, long seed) {
        Thread thread = new Thread(() -> {
            Random random = new Random(seed);
            try {
                for (int i = 0; i < cycles; i++) {
                    peer.lock(file);
                    if (inCS.incrementAndGet() > 1) {
                        violations.incrementAndGet();
                    }
                    entries.incrementAndGet();
                    Thread.sleep(random.nextInt(15));
                    inCS.decrementAndGet();
                    peer.release(file);
                    Thread.sleep(random.nextInt(15));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failures.add(t);
            }
        }, "locker-" + peer.self().name());
        thread.start();
        return thread;
    }

    private static void joinAll(List<Thread> threads, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        for (Thread t : threads) {
            t.join(Math.max(1, deadline - System.currentTimeMillis()));
            assertTrue(!t.isAlive(), t.getName() + " never got the lock (liveness)");
        }
    }

    @Test
    void twoPeersAtTheSameMomentOneWaits() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Cluster.await(() -> a.memberIds().size() == 2, 3000, "B known to A");
            List<Thread> threads = List.of(new Thread(() -> lockQuietly(a)), new Thread(() -> lockQuietly(b)));
            threads.forEach(Thread::start);
            Cluster.await(() -> a.holdsLock("notes.txt") || b.holdsLock("notes.txt"), 5000, "one enters");
            Thread.sleep(200);
            assertTrue(a.holdsLock("notes.txt") ^ b.holdsLock("notes.txt"), "exactly one holds the lock");
            Peer holder = a.holdsLock("notes.txt") ? a : b;
            Peer waiter = holder == a ? b : a;
            assertTrue(waiter.lockStates().get("notes.txt").startsWith("REQUESTING"));
            assertTrue(holder.lockStates().get("notes.txt").contains("deferred"), "the waiter's REQUEST is deferred");
            holder.release("notes.txt");
            Cluster.await(() -> waiter.holdsLock("notes.txt"), 5000, "the other enters after release");
            waiter.release("notes.txt");
            for (Thread t : threads) {
                t.join();
            }
        }
    }

    private static void lockQuietly(Peer peer) {
        try {
            peer.lock("notes.txt");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void waiterProceedsWhenThePeerItWaitsOnCrashes() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Cluster.await(() -> b.memberIds().size() == 3 && c.memberIds().size() == 3, 3000, "all known");
            b.lock("notes.txt");
            Thread waiter = new Thread(() -> lockQuietly(c));
            waiter.start();
            Cluster.await(() -> c.lockStates().getOrDefault("notes.txt", "").contains("waiting for [P2]"), 5000,
                    "C waits for B only");
            cluster.crash(b); // B dies while holding the lock
            waiter.join(5000);
            assertTrue(c.holdsLock("notes.txt"), "C proceeds once the tracker confirms B is gone");
            assertTrue(cluster.saw("C", "left"), "PEER_LEFT reached C");
            c.release("notes.txt");
        }
    }

    @Test
    void fivePeersRandomLockReleaseCyclesAreSafe() throws Exception {
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            List<Peer> peers = new ArrayList<>(List.of(a));
            for (String name : List.of("B", "C", "D", "E")) {
                peers.add(cluster.join(name, a));
            }
            for (Peer p : peers) {
                Cluster.await(() -> p.memberIds().size() == 5, 5000, "membership");
            }
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < peers.size(); i++) {
                threads.add(locker(peers.get(i), "notes.txt", 8, i));
                threads.add(locker(peers.get(i), "other.txt", 0, i)); // second file exists, unused
            }
            joinAll(threads, 90_000);
            assertEquals(List.of(), failures);
            assertEquals(0, violations.get(), "safety");
            assertEquals(5 * 8, entries.get(), "liveness: every request served");
        }
    }

    @Test
    void newcomersRequestingWithLowClocksNeverBreakSafety() throws Exception {
        // PROJECT_PLAN.md §3.4 option A: peers keep requesting while new peers join and request at once.
        try (Cluster cluster = new Cluster(dir)) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Cluster.await(() -> c.memberIds().size() == 3, 3000, "membership");
            List<Thread> threads = new ArrayList<>();
            threads.add(locker(a, "notes.txt", 15, 1));
            threads.add(locker(b, "notes.txt", 15, 2));
            threads.add(locker(c, "notes.txt", 15, 3));
            for (String name : List.of("D", "E", "F")) {
                Thread.sleep(150);
                Peer newcomer = cluster.join(name, a); // its Lamport clock starts at 0
                threads.add(locker(newcomer, "notes.txt", 5, name.charAt(0)));
            }
            joinAll(threads, 90_000);
            assertEquals(List.of(), failures);
            assertEquals(0, violations.get(), "safety with variable membership");
            assertEquals(3 * 15 + 3 * 5, entries.get(), "every request served");
        }
    }
}
