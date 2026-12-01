package peerdrive.mutex;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import peerdrive.clock.LamportDate;
import peerdrive.clock.ProcessClock;
import peerdrive.common.Message;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.transport.Transport;

/**
 * Ricart–Agrawala distributed mutual exclusion for <b>one</b> resource (Ch3 §1.12, PROJECT_PLAN.md §3.3).
 * Part 1 uses one instance for the shared resource; Part 2 uses one instance per file. The same class runs
 * unchanged over the simulated transport and over sockets: it only knows {@link Transport}, the process's
 * clocks and a membership supplier.
 *
 * <p>State: {@code state}, request date {@code (Hreq, i)}, {@code S} (snapshot of the other members taken at
 * request time), {@code At} (members whose REPLY is still awaited) and {@code FA} (deferred requesters).
 *
 * <ul>
 *   <li><b>requestCS():</b> {@code H = H + 1; Hreq = H; state = REQUESTING}; {@code S = members − {self}};
 *       {@code At = S}; REQUEST(resource, Hreq, i) to every member of At; {@code while (At ≠ ∅) wait()};
 *       {@code state = CRITICAL_SECTION}.</li>
 *   <li><b>On REQUEST(Hj, j):</b> defer (add j to FA) if {@code state == CRITICAL_SECTION}, or
 *       {@code state == REQUESTING} and ({@code (Hreq, i) < (Hj, j)} or {@code j ∉ S}); otherwise REPLY at
 *       once. The {@code j ∉ S} condition is the one deviation from the course, needed when members join
 *       (§3.4, "option A"); with fixed membership every j is in S and the rule is the course rule.</li>
 *   <li><b>On REPLY from j:</b> remove j from At; if At becomes empty, {@code notifyAll()}.</li>
 *   <li><b>releaseCS():</b> {@code state = NOT_REQUESTING}; REPLY to every member of FA; clear FA.</li>
 * </ul>
 *
 * <p>The Lamport receive rule is applied to every received message (inside {@link ProcessClock#receive}).
 * Entering the critical section is recorded as an internal event, leaving it as the send event of the
 * deferred REPLYs (an internal event when there are none).
 *
 * <p>Concurrency (Ch4): all state is guarded by this object's monitor. {@code requestCS()} blocks with
 * {@code wait()} in a {@code while} loop; the REPLY that empties At calls {@code notifyAll()}.
 * {@link Transport#send} never blocks, so it is called while holding the monitor. The clock's monitor is a
 * leaf lock, so the lock order is always RA instance, then clock.
 *
 * <p>Deadlock prevention (§3.6): an instance accepts only one request at a time; the caller (the peer)
 * makes sure a process holds or requests at most one resource at a time.
 */
public final class RicartAgrawala {

    private final String resource;
    private final Transport transport;
    private final ProcessClock clock;
    private final Supplier<? extends Collection<PeerId>> members;
    private final PeerId self;

    // All fields below are guarded by this.
    private MutexState state = MutexState.NOT_REQUESTING;
    /** Hreq, the Lamport date of the current request. */
    private int requestTime;
    /** S: the other members when the current request was made. */
    private final Set<PeerId> snapshot = new TreeSet<>();
    /** At: members of S whose REPLY has not arrived yet. */
    private final Set<PeerId> awaited = new TreeSet<>();
    /** FA: requesters whose REPLY is deferred until release, in arrival order. */
    private final Set<PeerId> deferred = new LinkedHashSet<>();
    /** Set when a waiting request was interrupted: the process is stopping. */
    private boolean closed;

    /**
     * @param resource  name of the resource (file name in Part 2), carried by every REQUEST and REPLY
     * @param transport transport of this process
     * @param clock     logical time of this process (shared with everything else the process does)
     * @param members   current members, with or without this process; read once per request (snapshot S)
     */
    public RicartAgrawala(String resource, Transport transport, ProcessClock clock,
            Supplier<? extends Collection<PeerId>> members) {
        this.resource = Objects.requireNonNull(resource, "resource");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.members = Objects.requireNonNull(members, "members");
        this.self = transport.self();
        if (!clock.self().equals(self)) {
            throw new IllegalArgumentException("clock of " + clock.self() + " used with transport of " + self);
        }
    }

    public String resource() {
        return resource;
    }

    /**
     * Requests the critical section and blocks until it is granted.
     *
     * @throws IllegalStateException if a request is already pending or held, or the instance is closed
     * @throws InterruptedException  if the thread is interrupted while waiting; the instance is then closed
     *                               (the process is stopping): deferred requesters get their REPLY and later
     *                               requests are answered at once
     */
    public synchronized void requestCS() throws InterruptedException {
        if (closed) {
            throw new IllegalStateException("mutex for " + resource + " is closed");
        }
        if (state != MutexState.NOT_REQUESTING) {
            throw new IllegalStateException("already " + state + " for " + resource);
        }
        state = MutexState.REQUESTING;
        snapshot.clear();
        for (PeerId member : members.get()) {
            if (!member.equals(self)) {
                snapshot.add(member);
            }
        }
        awaited.clear();
        awaited.addAll(snapshot);

        if (snapshot.isEmpty()) {
            // Alone: still H = H + 1 for the request, then enter at once.
            requestTime = clock.internal(EventMark.CS_REQUEST, "REQUEST(" + resource + "): no other member").lamport();
        } else {
            EventRecord request = clock.send(MessageType.REQUEST, resource, List.copyOf(snapshot), Map.of(),
                    EventMark.CS_REQUEST, null);
            requestTime = request.lamport();
            sendAll(request);
        }

        try {
            while (!awaited.isEmpty()) {
                wait();
            }
        } catch (InterruptedException e) {
            close();
            throw e;
        }
        state = MutexState.CRITICAL_SECTION;
        clock.internal(EventMark.CS_ENTER, "CS(" + resource + ")");
    }

    /**
     * Leaves the critical section and sends the deferred REPLYs.
     *
     * @throws IllegalStateException if this process is not in the critical section
     */
    public synchronized void releaseCS() {
        if (state != MutexState.CRITICAL_SECTION) {
            throw new IllegalStateException("not in the critical section of " + resource + " (" + state + ")");
        }
        state = MutexState.NOT_REQUESTING;
        snapshot.clear();
        replyToDeferred(EventMark.CS_EXIT, "CS(" + resource + ")");
    }

    /** Handles a REQUEST or REPLY for this resource. Called by the process's receiving thread. */
    public synchronized void onMessage(Message message) {
        if (!resource.equals(message.resource())) {
            throw new IllegalArgumentException("message for " + message.resource() + " given to mutex of " + resource);
        }
        switch (message.type()) {
            case REQUEST -> onRequest(message);
            case REPLY -> onReply(message);
            default -> throw new IllegalArgumentException("not a Ricart–Agrawala message: " + message.type());
        }
    }

    private void onRequest(Message request) {
        PeerId j = request.from();
        LamportDate theirs = new LamportDate(request.lamport(), j);
        boolean defer;
        String why;
        if (closed) {
            defer = false;
            why = "stopping";
        } else if (state == MutexState.CRITICAL_SECTION) {
            defer = true;
            why = "in CS";
        } else if (state == MutexState.REQUESTING) {
            LamportDate mine = new LamportDate(requestTime, self);
            if (mine.isBefore(theirs)) {
                defer = true;
                why = theirs + " > " + mine;
            } else if (!snapshot.contains(j)) {
                defer = true;
                why = j + " not in S, joined after my request " + mine;
            } else {
                defer = false;
                why = theirs + " < " + mine;
            }
        } else {
            defer = false;
            why = "not requesting";
        }

        if (defer) {
            deferred.add(j);
            clock.receive(request, EventMark.CS_DEFER, why);
        } else {
            clock.receive(request, EventMark.NONE, why + ", reply");
            sendAll(clock.send(MessageType.REPLY, resource, List.of(j), Map.of(), EventMark.NONE, null));
        }
    }

    private void onReply(Message reply) {
        clock.receive(reply, EventMark.NONE, null);
        if (state == MutexState.REQUESTING && awaited.remove(reply.from()) && awaited.isEmpty()) {
            notifyAll();
        }
    }

    /**
     * A member left cleanly or was confirmed dead (§3.4): it will never reply nor request again. Removes it
     * from At (waking the requester if At becomes empty) and from FA.
     */
    public synchronized void memberRemoved(PeerId peer) {
        deferred.remove(peer);
        if (awaited.remove(peer) && awaited.isEmpty() && state == MutexState.REQUESTING) {
            notifyAll();
        }
    }

    /** Called when a waiting request is interrupted: stop taking part, without blocking anyone. */
    private void close() {
        closed = true;
        state = MutexState.NOT_REQUESTING;
        awaited.clear();
        snapshot.clear();
        replyToDeferred(EventMark.NONE, "request for " + resource + " abandoned (stopping)");
    }

    private void replyToDeferred(EventMark mark, String note) {
        if (deferred.isEmpty()) {
            clock.internal(mark, note);
        } else {
            EventRecord replies = clock.send(MessageType.REPLY, resource, List.copyOf(deferred), Map.of(),
                    mark, note);
            deferred.clear();
            sendAll(replies);
        }
    }

    private void sendAll(EventRecord sendEvent) {
        for (Message message : sendEvent.messages()) {
            transport.send(message.to(), message);
        }
    }

    public synchronized MutexState state() {
        return state;
    }

    /** At: members whose REPLY is still awaited (empty unless requesting). */
    public synchronized Set<PeerId> awaiting() {
        return Set.copyOf(awaited);
    }

    /** FA: requesters waiting for this process to release. */
    public synchronized Set<PeerId> deferredRequesters() {
        return Set.copyOf(deferred);
    }

    /** Hreq of the current request (meaningful while requesting or in the critical section). */
    public synchronized int requestTime() {
        return requestTime;
    }
}
