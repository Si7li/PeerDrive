package peerdrive.transport;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import peerdrive.common.Message;
import peerdrive.common.PeerId;

/**
 * The simulated network of Part 1: connects the {@link SimulatedTransport}s of all processes.
 *
 * <p>Each message is delivered to the destination's inbox after a random delay in
 * {@code [minDelayMs, maxDelayMs]}, scheduled on a {@link ScheduledExecutorService}. Two messages on the
 * same channel can therefore arrive in a different order than they were sent (non-FIFO channels).
 *
 * <p>The network also counts messages "in flight" (sent but not yet fully handled by the receiver), so the
 * simulator can wait until the system is quiet before stopping the receivers. That wait uses
 * {@code wait()} / {@code notifyAll()} on this object's monitor.
 */
public final class SimulatedNetwork {

    private final int minDelayMs;
    private final int maxDelayMs;
    private final ScheduledExecutorService scheduler;

    /** Guarded by {@code this}. */
    private final Map<PeerId, SimulatedTransport> transports = new HashMap<>();
    /** Messages sent and not yet handled by their receiver. Guarded by {@code this}. */
    private int inFlight;
    /** Set when a process fails, so that waiting for quiescence stops. Guarded by {@code this}. */
    private boolean aborted;

    public SimulatedNetwork(int minDelayMs, int maxDelayMs) {
        if (minDelayMs < 0 || maxDelayMs < minDelayMs) {
            throw new IllegalArgumentException(
                    "need 0 <= minDelayMs <= maxDelayMs, got " + minDelayMs + ", " + maxDelayMs);
        }
        this.minDelayMs = minDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.scheduler = Executors.newScheduledThreadPool(2, namedThreads("sim-delay-"));
    }

    /**
     * Creates the transport of one process.
     *
     * @param delayRandom the random generator used for the delays of the messages this process sends
     *                    (one per process, so a seed replays the same delays; PROJECT_PLAN.md M1.1)
     */
    public synchronized SimulatedTransport register(PeerId id, Random delayRandom) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(delayRandom, "delayRandom");
        if (transports.containsKey(id)) {
            throw new IllegalArgumentException(id + " is already registered");
        }
        SimulatedTransport transport = new SimulatedTransport(id, this, delayRandom);
        transports.put(id, transport);
        return transport;
    }

    /** Draws a delay for one message, from the sender's own random generator. */
    int nextDelay(Random delayRandom) {
        return minDelayMs + delayRandom.nextInt(maxDelayMs - minDelayMs + 1);
    }

    /** Schedules delivery of {@code message} to {@code to} after {@code delayMs}. */
    void route(PeerId to, Message message, int delayMs) {
        SimulatedTransport target;
        synchronized (this) {
            target = transports.get(to);
            if (target == null) {
                throw new IllegalArgumentException("unknown destination " + to);
            }
            inFlight++;
        }
        scheduler.schedule(() -> target.enqueue(message), delayMs, TimeUnit.MILLISECONDS);
    }

    /** Called by a receiver after its handler has finished with a message. */
    synchronized void messageHandled() {
        inFlight--;
        if (inFlight == 0) {
            notifyAll();
        }
    }

    /**
     * Blocks until every sent message has been delivered and handled, or the timeout expires, or the run is
     * aborted. Call it only once the workers have stopped sending, otherwise "quiet" may not last.
     *
     * @return {@code true} if the network became quiet, {@code false} on timeout or abort
     */
    public synchronized boolean awaitQuiescence(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (inFlight > 0 && !aborted) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return false;
            }
            wait(remaining);
        }
        return !aborted;
    }

    /** Stops any wait for quiescence, e.g. because a process thread failed. */
    public synchronized void abort() {
        aborted = true;
        notifyAll();
    }

    /** Number of messages sent but not yet handled. */
    public synchronized int inFlight() {
        return inFlight;
    }

    /** Stops the delay executor: {@code shutdown()} then {@code awaitTermination()}. */
    public void shutdown() throws InterruptedException {
        scheduler.shutdown();
        if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
            scheduler.shutdownNow();
        }
    }

    private static ThreadFactory namedThreads(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> new Thread(runnable, prefix + counter.incrementAndGet());
    }
}
