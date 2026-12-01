package peerdrive.sim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.stream.IntStream;
import peerdrive.clock.ProcessClock;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventBus;
import peerdrive.events.EventRecord;
import peerdrive.transport.SimulatedNetwork;

/**
 * Runs one simulation: N processes, each with a worker and a receiver thread, connected by a
 * {@link SimulatedNetwork}.
 *
 * <p>Lifecycle of a run (Ch4 tools):
 * <ol>
 *   <li>start every receiver, then every worker ({@code Thread.start()} on {@link Runnable}s);</li>
 *   <li>{@code join()} the workers: each stops after its configured number of actions (a worker that does
 *       not finish in time is stuck waiting for the critical section: liveness failure);</li>
 *   <li>wait until the network is quiet (every sent message delivered and handled);</li>
 *   <li>{@code interrupt()} every thread (receivers are blocked in {@code take()}), {@code join()} them all;</li>
 *   <li>{@code shutdown()} + {@code awaitTermination()} the delay executor.</li>
 * </ol>
 * Steps 4 and 5 always run, even when the run fails, so no thread is left behind.
 *
 * <p>Subscribe to {@link #events()} before calling {@link #run()} to observe events as they happen.
 */
public final class Simulator {

    /** How long to wait for in-flight messages once the workers are done. */
    static final long QUIESCENCE_TIMEOUT_MS = 30_000;
    /**
     * How long the workers may take in total. A worker still running after that is stuck in
     * {@code requestCS()}: a liveness failure.
     */
    static final long WORKER_TIMEOUT_MS = 120_000;

    private final SimConfig config;
    private final EventBus events = new EventBus();
    private boolean started;

    public Simulator(SimConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public SimConfig config() {
        return config;
    }

    /** The event bus of this run. */
    public EventBus events() {
        return events;
    }

    /**
     * Runs the simulation to the end. Can be called only once per {@code Simulator}.
     *
     * @throws SimulationException  if a process thread failed (including a safety violation), a worker never
     *                              finished (liveness) or the network did not become quiet
     * @throws InterruptedException if the calling thread is interrupted (all threads are still stopped)
     */
    public SimulationResult run() throws InterruptedException {
        synchronized (this) {
            if (started) {
                throw new IllegalStateException("a Simulator can run only once");
            }
            started = true;
        }

        SimulatedNetwork network = new SimulatedNetwork(config.minDelayMs(), config.maxDelayMs());
        List<PeerId> ids = IntStream.rangeClosed(1, config.processes()).mapToObj(PeerId::of).toList();

        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        Thread.UncaughtExceptionHandler onFailure = (thread, error) -> {
            failures.add(new SimulationException(thread.getName() + " failed: " + error, error));
            network.abort();
        };

        CriticalSectionMonitor monitor = new CriticalSectionMonitor();
        List<Thread> workers = new ArrayList<>();
        List<Thread> receivers = new ArrayList<>();
        for (PeerId id : ids) {
            SimProcess process = new SimProcess(id, ids,
                    network.register(id, new Random(config.delaySeed(id.value()))),
                    new Random(config.behaviourSeed(id.value())), config,
                    new ProcessClock(id, events::publish), monitor);
            Thread receiver = new Thread(process.receiver(), id + "-receiver");
            Thread worker = new Thread(process, id + "-worker");
            receiver.setUncaughtExceptionHandler(onFailure);
            worker.setUncaughtExceptionHandler(onFailure);
            receivers.add(receiver);
            workers.add(worker);
        }

        boolean quiet = false;
        List<String> stuck = new ArrayList<>();
        try {
            receivers.forEach(Thread::start);
            workers.forEach(Thread::start);
            long deadline = System.currentTimeMillis() + WORKER_TIMEOUT_MS;
            for (Thread worker : workers) {
                worker.join(Math.max(1, deadline - System.currentTimeMillis()));
                if (worker.isAlive()) {
                    stuck.add(worker.getName());
                }
            }
            if (stuck.isEmpty()) {
                quiet = network.awaitQuiescence(QUIESCENCE_TIMEOUT_MS);
            }
        } finally {
            stopAll(workers, receivers, network);
        }

        if (!failures.isEmpty()) {
            SimulationException error = new SimulationException("simulation failed", failures.get(0));
            failures.stream().skip(1).forEach(error::addSuppressed);
            throw error;
        }
        if (!stuck.isEmpty()) {
            throw new SimulationException("LIVENESS FAILURE: " + stuck + " still running after "
                    + WORKER_TIMEOUT_MS + " ms (" + monitor.entries() + " of " + monitor.requests()
                    + " critical-section requests served)");
        }
        if (!quiet) {
            throw new SimulationException("network did not become quiet within " + QUIESCENCE_TIMEOUT_MS
                    + " ms: " + network.inFlight() + " message(s) still in flight");
        }

        List<EventRecord> records = events.records();
        MutexStats mutex = new MutexStats(config.processes(), monitor.requests(), monitor.entries(),
                monitor.maxInCS(), SimulationAnalysis.messagesSent(records, MessageType.REQUEST),
                SimulationAnalysis.messagesSent(records, MessageType.REPLY));
        return new SimulationResult(config, records, SimulationAnalysis.outOfOrderDeliveries(records), mutex);
    }

    private static void stopAll(List<Thread> workers, List<Thread> receivers, SimulatedNetwork network)
            throws InterruptedException {
        workers.forEach(Thread::interrupt);
        receivers.forEach(Thread::interrupt);
        for (Thread thread : workers) {
            thread.join();
        }
        for (Thread thread : receivers) {
            thread.join();
        }
        network.shutdown();
    }
}
