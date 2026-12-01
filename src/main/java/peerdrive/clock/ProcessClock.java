package peerdrive.clock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventListener;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;

/**
 * The logical time of one process: its {@link LamportClock}, its {@link VectorClock}, its event counter and
 * its message sequence numbers. <b>Every event of the process goes through this object</b>, which applies
 * the clock rules (§3.1, §3.2), dates the event, stamps outgoing messages and reports an
 * {@link EventRecord} to the sink.
 *
 * <p>Thread safety: all methods are {@code synchronized}, so the clock update, the event index and the
 * publication of the record happen as one step. Events of one process are therefore reported in index
 * order, with increasing dates. This monitor is a leaf lock: it only calls the sink, never back into the
 * caller, so callers (for example {@code RicartAgrawala}) may call it while holding their own monitor.
 *
 * <p>Sending: {@link #send} creates the messages but does <b>not</b> send them. The caller passes them to
 * its transport afterwards, so the send event is always reported before any receive event of the same
 * message.
 */
public final class ProcessClock {

    private final PeerId self;
    private final LamportClock lamport = new LamportClock();
    private final VectorClock vector;
    private final EventListener sink;

    /** Guarded by {@code this}. */
    private int eventCount;
    /** Sequence number of the last message created. Guarded by {@code this}. */
    private long lastSeq;

    public ProcessClock(PeerId self, EventListener sink) {
        this.self = Objects.requireNonNull(self, "self");
        this.vector = new VectorClock(self);
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    public PeerId self() {
        return self;
    }

    /** Internal event. */
    public synchronized EventRecord internal(EventMark mark, String note) {
        int h = lamport.tick();
        SortedMap<PeerId, Integer> v = vector.tick();
        return record(EventKind.INTERNAL, h, v, List.of(), mark, note);
    }

    /**
     * Send event: one clock increment, then one message per destination, all carrying the new dates.
     *
     * @param destinations at least one
     * @return the event; its {@link EventRecord#messages()} are the messages to hand to the transport
     */
    public synchronized EventRecord send(MessageType type, String resource, Collection<PeerId> destinations,
            Map<String, String> payload, EventMark mark, String note) {
        Objects.requireNonNull(type, "type");
        if (destinations.isEmpty()) {
            throw new IllegalArgumentException("a send event needs at least one destination");
        }
        int h = lamport.tick();
        SortedMap<PeerId, Integer> v = vector.tick();
        List<Message> messages = new ArrayList<>(destinations.size());
        for (PeerId to : destinations) {
            if (to.equals(self)) {
                throw new IllegalArgumentException(self + " cannot send a message to itself");
            }
            messages.add(new Message(new MessageId(self, ++lastSeq), type, to, resource, h, v, payload));
        }
        return record(EventKind.SEND, h, v, messages, mark, note);
    }

    /** Send event of a single message without payload, mark or note. */
    public EventRecord send(MessageType type, String resource, PeerId to) {
        return send(type, resource, List.of(to), Map.of(), EventMark.NONE, null);
    }

    /** Receive event: applies the Lamport and Mattern receive rules with the message's dates. */
    public synchronized EventRecord receive(Message message, EventMark mark, String note) {
        if (!message.to().equals(self)) {
            throw new IllegalArgumentException(self + " received a message addressed to " + message.to());
        }
        int h = lamport.onReceive(message.lamport());
        SortedMap<PeerId, Integer> v = vector.onReceive(message.vector());
        return record(EventKind.RECEIVE, h, v, List.of(message), mark, note);
    }

    /** Current Lamport value. */
    public synchronized int lamportTime() {
        return lamport.get();
    }

    /** Copy of the current vector clock. */
    public synchronized SortedMap<PeerId, Integer> vectorTime() {
        return vector.snapshot();
    }

    /** Number of events so far. */
    public synchronized int eventCount() {
        return eventCount;
    }

    private EventRecord record(EventKind kind, int h, SortedMap<PeerId, Integer> v, List<Message> messages,
            EventMark mark, String note) {
        EventRecord event = new EventRecord(self, ++eventCount, kind, h, v, messages, mark, note);
        sink.onEvent(event);
        return event;
    }
}
