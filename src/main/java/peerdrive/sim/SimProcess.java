package peerdrive.sim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import peerdrive.clock.ProcessClock;
import peerdrive.common.Message;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventMark;
import peerdrive.mutex.RicartAgrawala;
import peerdrive.transport.SimulatedTransport;

/**
 * One simulated process (a "machine" simulated by threads, Ch4). Communicates only through its
 * {@link SimulatedTransport}; shares no state with other processes except the event log and the
 * {@link CriticalSectionMonitor} instrumentation.
 *
 * <p>Two threads per process:
 * <ul>
 *   <li><b>worker</b> ({@link #run()}): performs {@code eventsPerProcess} actions (an internal event or an APP
 *       message to a random other process) and {@code csRequests} critical-section requests, in a random
 *       order, with a random pause after each;</li>
 *   <li><b>receiver</b> ({@link #receiver()}): takes messages from the inbox and handles them (APP messages
 *       are just received; REQUEST and REPLY go to Ricart–Agrawala), until interrupted.</li>
 * </ul>
 *
 * <p>Thread safety: the clocks, the event counter and the message numbers live in the process's
 * {@link ProcessClock}, whose methods are {@code synchronized}; the Ricart–Agrawala state lives in the
 * {@link RicartAgrawala} instance, also behind its own monitor. The worker blocks inside
 * {@code requestCS()} while the receiver keeps answering requests.
 *
 * <p>Determinism: only the worker uses the behaviour random generator, so its draws do not depend on thread
 * scheduling. The receiver never draws from it.
 */
public final class SimProcess implements Runnable {

    /** Name of the single shared resource of Part 1. */
    public static final String RESOURCE = "cs";

    private final PeerId id;
    private final List<PeerId> others;
    private final SimulatedTransport transport;
    private final Random random;
    private final SimConfig config;
    private final ProcessClock clock;
    private final RicartAgrawala mutex;
    private final CriticalSectionMonitor monitor;

    /**
     * @param members all process IDs, including this one
     * @param random  behaviour random generator of this process, seeded {@code seed + id}
     */
    SimProcess(PeerId id, List<PeerId> members, SimulatedTransport transport, Random random, SimConfig config,
            ProcessClock clock, CriticalSectionMonitor monitor) {
        this.id = Objects.requireNonNull(id, "id");
        this.others = members.stream().filter(member -> !member.equals(id)).toList();
        this.transport = Objects.requireNonNull(transport, "transport");
        this.random = Objects.requireNonNull(random, "random");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.monitor = Objects.requireNonNull(monitor, "monitor");
        if (!transport.self().equals(id) || !clock.self().equals(id)) {
            throw new IllegalArgumentException("transport and clock must belong to " + id);
        }
        List<PeerId> fixedMembers = List.copyOf(members);
        this.mutex = new RicartAgrawala(RESOURCE, transport, clock, () -> fixedMembers);
        transport.setHandler(this::onMessage);
    }

    public PeerId id() {
        return id;
    }

    /** Worker body. Stops early, cleanly, if the thread is interrupted. */
    @Override
    public void run() {
        try {
            for (boolean csAction : plan()) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (csAction) {
                    criticalSection();
                } else if (!others.isEmpty() && random.nextInt(100) < config.sendPercent()) {
                    sendApp(others.get(random.nextInt(others.size())));
                } else {
                    clock.internal(EventMark.NONE, null);
                }
                Thread.sleep(random.nextInt(config.maxPauseMs() + 1));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // stop requested: keep the flag and end the thread
        }
    }

    /** The worker's actions in a random order: {@code true} = critical-section request. */
    private List<Boolean> plan() {
        List<Boolean> actions = new ArrayList<>(Collections.nCopies(config.eventsPerProcess(), false));
        actions.addAll(Collections.nCopies(config.csRequests(), true));
        Collections.shuffle(actions, random);
        return actions;
    }

    private void criticalSection() throws InterruptedException {
        monitor.requested();
        mutex.requestCS(); // blocks until every REPLY arrived
        monitor.entered(id); // fails loudly if someone else is inside
        try {
            Thread.sleep(random.nextInt(config.maxPauseMs() + 1)); // hold the critical section a little
        } finally {
            monitor.leaving();
            mutex.releaseCS(); // also when interrupted, so nobody stays blocked on our deferred REPLYs
        }
    }

    private void sendApp(PeerId to) {
        Message message = clock.send(MessageType.APP, null, to).message();
        transport.send(to, message); // after the send event is recorded, so it is logged before the receive
    }

    private void onMessage(Message message) {
        switch (message.type()) {
            case REQUEST, REPLY -> mutex.onMessage(message);
            default -> clock.receive(message, EventMark.NONE, null);
        }
    }

    /** Body of the receiver thread, as a {@link Runnable}. Interruption is the normal way to stop it. */
    public Runnable receiver() {
        return () -> {
            try {
                transport.receiveLoop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // normal end of the run
            }
        };
    }
}
