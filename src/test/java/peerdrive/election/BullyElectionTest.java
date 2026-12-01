package peerdrive.election;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.common.PeerId;
import peerdrive.transport.Line;

@Timeout(10)
class BullyElectionTest {

    private static final PeerId P2 = PeerId.of(2);
    private static final PeerId P3 = PeerId.of(3);
    private static final PeerId P4 = PeerId.of(4);

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    /** Records what the election does. */
    static final class Fake implements BullyElection.Actions {
        final Set<PeerId> members;
        final List<String> sent = new CopyOnWriteArrayList<>();
        final AtomicBoolean leader = new AtomicBoolean();
        volatile PeerId accepted;

        Fake(Set<PeerId> members) {
            this.members = members;
        }

        @Override
        public Collection<PeerId> members() {
            return members;
        }

        @Override
        public void send(PeerId to, Line line) {
            sent.add(line.type() + "->" + to);
        }

        @Override
        public boolean isLeader() {
            return leader.get();
        }

        @Override
        public void becomeLeader() {
            leader.set(true);
        }

        @Override
        public void acceptLeader(PeerId id) {
            accepted = id;
        }

        @Override
        public void event(String text) {
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            Thread.sleep(5);
        }
    }

    @Test
    void decisionLogic() {
        assertEquals(List.of(P3, P4), BullyElection.higherMembers(P2, Set.of(PeerId.of(1), P2, P4, P3)));
        assertEquals(P4, BullyElection.winner(Set.of(P2, P4, P3)));
    }

    @Test
    void highestMemberWinsAtOnce() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        new BullyElection(P4, fake, scheduler, 1000, 1000).start("test");
        await(fake.leader::get);
        assertEquals(List.of(), fake.sent, "nobody to ask");
    }

    @Test
    void winsWhenNoHigherPeerAnswers() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        new BullyElection(P2, fake, scheduler, 50, 1000).start("test");
        assertEquals(List.of("ELECTION->P3", "ELECTION->P4"), fake.sent);
        await(fake.leader::get);
    }

    @Test
    void aliveMakesItWaitForCoordinator() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        BullyElection election = new BullyElection(P2, fake, scheduler, 50, 5000);
        election.start("test");
        election.onAlive(P4);
        Thread.sleep(150);
        assertTrue(!fake.leader.get() && election.running(), "a higher peer is alive: wait");
        election.onCoordinator(P4);
        await(() -> fake.accepted != null);
        assertEquals(P4, fake.accepted);
    }

    @Test
    void restartsWhenTheCoordinatorNeverComes() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3));
        BullyElection election = new BullyElection(P2, fake, scheduler, 30, 60);
        election.start("test");
        election.onAlive(P3); // ... and then P3 dies before announcing itself
        await(() -> fake.sent.size() >= 2);
        assertEquals(List.of("ELECTION->P3", "ELECTION->P3"), fake.sent.subList(0, 2), "second round");
    }

    @Test
    void lowerElectionGetsAliveAndStartsOwnElection() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        BullyElection election = new BullyElection(P3, fake, scheduler, 50, 1000);
        election.onElection(P2);
        assertTrue(fake.sent.contains("ALIVE->P2"));
        assertTrue(fake.sent.contains("ELECTION->P4"));
    }

    @Test
    void leaderAnswersElectionWithCoordinatorAndLowerCoordinatorWithItsOwn() {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        fake.leader.set(true);
        BullyElection election = new BullyElection(P3, fake, scheduler, 50, 1000);
        election.onElection(P2);
        assertEquals(List.of("ALIVE->P2", "COORDINATOR->P2"), fake.sent);
        election.onCoordinator(P2);
        assertEquals("COORDINATOR->P2", fake.sent.get(2));
    }

    @Test
    void leaderStepsDownForAHigherCoordinator() throws InterruptedException {
        Fake fake = new Fake(Set.of(P2, P3, P4));
        fake.leader.set(true);
        new BullyElection(P3, fake, scheduler, 50, 1000).onCoordinator(P4);
        await(() -> fake.accepted != null);
        assertEquals(P4, fake.accepted);
    }
}
