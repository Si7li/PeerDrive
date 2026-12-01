package peerdrive.peer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import peerdrive.clock.ProcessClock;
import peerdrive.common.Message;
import peerdrive.common.PeerId;
import peerdrive.mutex.MutexState;
import peerdrive.mutex.RicartAgrawala;
import peerdrive.transport.Transport;

/**
 * One {@link RicartAgrawala} instance per file, created on demand (also when a REQUEST arrives for a file this
 * peer never locked, so it can answer). The very same class as in Part 1, over {@link Transport}.
 *
 * <p><b>Deadlock prevention (§3.6):</b> a peer holds or requests at most one lock at a time; a second
 * {@link #lock} is refused. This is the course's "a process holds only one resource at a time" rule, so a
 * cycle of waits cannot form.
 */
final class LockManager {

    private final Transport transport;
    private final ProcessClock clock;
    private final Supplier<? extends Collection<PeerId>> members;

    /** Guarded by this. */
    private final Map<String, RicartAgrawala> mutexes = new TreeMap<>();
    /** File locked or being requested, or null. Guarded by this. */
    private String current;

    LockManager(Transport transport, ProcessClock clock, Supplier<? extends Collection<PeerId>> members) {
        this.transport = transport;
        this.clock = clock;
        this.members = members;
    }

    synchronized RicartAgrawala mutex(String file) {
        return mutexes.computeIfAbsent(file, f -> new RicartAgrawala(f, transport, clock, members));
    }

    /** Blocks until the lock on {@code file} is granted. */
    void lock(String file) throws InterruptedException {
        RicartAgrawala mutex;
        synchronized (this) {
            if (current != null) {
                throw new IllegalStateException("already " + (holds(current) ? "holding" : "requesting")
                        + " the lock on " + current + ": one lock at a time (deadlock prevention)");
            }
            current = file;
            mutex = mutex(file);
        }
        try {
            mutex.requestCS();
        } catch (InterruptedException | RuntimeException e) {
            synchronized (this) {
                current = null;
            }
            throw e;
        }
    }

    void release(String file) {
        RicartAgrawala mutex;
        synchronized (this) {
            if (!file.equals(current) || mutex(file).state() != MutexState.CRITICAL_SECTION) {
                throw new IllegalStateException("you do not hold the lock on " + file);
            }
            mutex = mutex(file);
        }
        mutex.releaseCS();
        synchronized (this) {
            current = null;
        }
    }

    synchronized boolean holds(String file) {
        return file.equals(current) && mutex(file).state() == MutexState.CRITICAL_SECTION;
    }

    synchronized String current() {
        return current;
    }

    void onMessage(Message message) {
        mutex(message.resource()).onMessage(message);
    }

    /** A member left or was confirmed dead: remove it from every At and FA (§3.4). */
    void memberRemoved(PeerId peer) {
        List<RicartAgrawala> all;
        synchronized (this) {
            all = new ArrayList<>(mutexes.values());
        }
        all.forEach(m -> m.memberRemoved(peer));
    }

    /** Files whose lock is not in the NOT_REQUESTING state, with their state. */
    synchronized Map<String, String> states() {
        Map<String, String> result = new TreeMap<>();
        mutexes.forEach((file, mutex) -> {
            MutexState state = mutex.state();
            if (state != MutexState.NOT_REQUESTING || !mutex.deferredRequesters().isEmpty()) {
                String text = state.toString();
                if (state == MutexState.REQUESTING) {
                    text += " (request (" + mutex.requestTime() + "," + transport.self().value() + "), waiting for "
                            + mutex.awaiting() + ")";
                }
                if (!mutex.deferredRequesters().isEmpty()) {
                    text += ", deferred " + mutex.deferredRequesters();
                }
                result.put(file, text);
            }
        });
        return result;
    }
}
