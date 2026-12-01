package peerdrive.election;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import peerdrive.common.ControlType;
import peerdrive.common.PeerId;
import peerdrive.transport.Line;

/**
 * Bully election of the tracker (PROJECT_PLAN.md §3.5): the highest alive PeerId wins.
 *
 * <ol>
 *   <li>The initiator sends {@code ELECTION} to every member with a higher PeerId.</li>
 *   <li>A higher peer receiving {@code ELECTION} answers {@code ALIVE} and starts its own election.</li>
 *   <li>No {@code ALIVE} within {@code electionTimeoutMs}: the initiator wins, becomes leader and sends
 *       {@code COORDINATOR} to every member.</li>
 *   <li>An {@code ALIVE} arrived: wait up to {@code coordinatorTimeoutMs} for a {@code COORDINATOR}; if none
 *       arrives, restart the election.</li>
 *   <li>A peer with no higher member wins at once.</li>
 * </ol>
 *
 * <p>Variant choices: elections only happen when the leader is lost (a higher peer that joins later does not
 * take over); a leader receiving {@code COORDINATOR} from a higher peer steps down, from a lower peer answers
 * with its own {@code COORDINATOR}; a leader receiving {@code ELECTION} answers {@code ALIVE} and
 * {@code COORDINATOR} instead of starting an election.
 *
 * <p>Concurrency: state guarded by this object's monitor; timeouts run on the given scheduler and are
 * ignored when they belong to an older round. {@link Actions#becomeLeader()} and
 * {@link Actions#acceptLeader(PeerId)} are called outside the monitor (on the scheduler), so the peer can do
 * real work there.
 */
public final class BullyElection {

    /** What the election needs from the peer. */
    public interface Actions {
        /** Current members (ids), with or without this peer. */
        Collection<PeerId> members();

        /** Sends an election line to a member. Must never block. */
        void send(PeerId to, Line line);

        /** Whether this peer currently runs the tracker. */
        boolean isLeader();

        /** This peer won: start the tracker and announce {@code COORDINATOR} to every member. */
        void becomeLeader();

        /** Another peer is the leader: point the tracker client at it and re-register. */
        void acceptLeader(PeerId leader);

        /** For the logs. */
        void event(String text);
    }

    private final PeerId self;
    private final Actions actions;
    private final ScheduledExecutorService scheduler;
    private final long electionTimeoutMs;
    private final long coordinatorTimeoutMs;

    // Guarded by this.
    private boolean running;
    /** This peer won and is starting its tracker: answer ELECTIONs with ALIVE only, COORDINATOR follows. */
    private boolean won;
    private boolean aliveReceived;
    private int round;

    public BullyElection(PeerId self, Actions actions, ScheduledExecutorService scheduler, long electionTimeoutMs,
            long coordinatorTimeoutMs) {
        this.self = Objects.requireNonNull(self, "self");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.electionTimeoutMs = electionTimeoutMs;
        this.coordinatorTimeoutMs = coordinatorTimeoutMs;
    }

    /** Members with a higher PeerId than {@code self}: the ones an election must ask. */
    public static List<PeerId> higherMembers(PeerId self, Collection<PeerId> members) {
        return members.stream().filter(id -> id.compareTo(self) > 0).sorted().toList();
    }

    /** Who wins an election among the alive members: the highest PeerId. */
    public static PeerId winner(Collection<PeerId> alive) {
        return alive.stream().max(PeerId::compareTo).orElseThrow();
    }

    /** Starts an election, unless one is already running. */
    public synchronized void start(String reason) {
        if (running) {
            return;
        }
        running = true;
        won = false;
        aliveReceived = false;
        int myRound = ++round;
        List<PeerId> higher = higherMembers(self, actions.members());
        actions.event("election started (" + reason + "), asking " + (higher.isEmpty() ? "nobody" : higher));
        if (higher.isEmpty()) {
            win();
            return;
        }
        for (PeerId peer : higher) {
            actions.send(peer, Line.of(ControlType.ELECTION));
        }
        schedule(myRound, electionTimeoutMs, this::onElectionTimeout);
    }

    private synchronized void onElectionTimeout(int myRound) {
        if (!running || myRound != round) {
            return;
        }
        if (!aliveReceived) {
            actions.event("no ALIVE within " + electionTimeoutMs + " ms");
            win();
        } else {
            schedule(myRound, coordinatorTimeoutMs, this::onCoordinatorTimeout);
        }
    }

    private synchronized void onCoordinatorTimeout(int myRound) {
        if (!running || myRound != round) {
            return;
        }
        actions.event("no COORDINATOR within " + coordinatorTimeoutMs + " ms: restarting the election");
        running = false;
        start("no COORDINATOR");
    }

    /** Must hold the monitor. */
    private void win() {
        running = false;
        won = true;
        round++;
        actions.event("I won the election");
        scheduler.execute(actions::becomeLeader);
    }

    /** {@code ELECTION} from a lower peer. */
    public synchronized void onElection(PeerId from) {
        if (from.compareTo(self) >= 0) {
            return; // only lower peers ask us
        }
        actions.send(from, Line.of(ControlType.ALIVE));
        if (actions.isLeader()) {
            actions.send(from, Line.of(ControlType.COORDINATOR));
            return;
        }
        if (won) {
            return; // our COORDINATOR goes to every member as soon as the tracker runs
        }
        start("ELECTION from " + from);
    }

    /** {@code ALIVE} from a higher peer: it will take over. */
    public synchronized void onAlive(PeerId from) {
        if (running && from.compareTo(self) > 0) {
            aliveReceived = true;
            actions.event("ALIVE from " + from + ", waiting for its COORDINATOR");
        }
    }

    /** {@code COORDINATOR} from {@code from}: it claims to be the leader. */
    public synchronized void onCoordinator(PeerId from) {
        if (from.equals(self)) {
            return;
        }
        if (from.compareTo(self) < 0 && actions.isLeader()) {
            actions.event("COORDINATOR from lower " + from + " while I am the leader: answering with mine");
            actions.send(from, Line.of(ControlType.COORDINATOR));
            return;
        }
        running = false;
        won = false;
        round++;
        scheduler.execute(() -> actions.acceptLeader(from));
    }

    public synchronized boolean running() {
        return running;
    }

    private void schedule(int myRound, long delayMs, java.util.function.IntConsumer task) {
        scheduler.schedule(() -> task.accept(myRound), delayMs, TimeUnit.MILLISECONDS);
    }
}
