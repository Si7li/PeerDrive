package peerdrive.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

/**
 * What the chronogramme draws (PROJECT_PLAN.md M1.7), computed from {@link EventRecord}s only: no Swing, so it
 * can be tested. One line per process, one dot per event, one arrow per delivered message, and the
 * Ricart–Agrawala periods (waiting for the REPLYs, then inside the critical section).
 *
 * <p>Two horizontal layouts:
 * <ul>
 *   <li>{@link Layout#LAMPORT}: column = Lamport date H. Since every event ticks the clock by one, this is also
 *       the most compact drawing that keeps every arrow pointing right.</li>
 *   <li>{@link Layout#OBSERVED}: column = position in the order the events were recorded (one event per column),
 *       closer to the real timing of the run.</li>
 * </ul>
 *
 * <p>Not thread-safe: the GUI uses it from the Swing thread only.
 */
public final class ChronogramModel {

    /** Horizontal placement of the events. */
    public enum Layout {
        LAMPORT,
        OBSERVED
    }

    /** One message drawn as an arrow from its send event to its receive event. */
    public record Arrow(EventRecord send, EventRecord receive, Message message) {
    }

    /** Kind of a highlighted period on a process line. */
    public enum PeriodKind {
        /** From the REQUEST to the entry: waiting for every REPLY. */
        WAITING,
        /** From ENTER to EXIT. */
        CRITICAL_SECTION
    }

    /**
     * A period on one process line, from one event to another.
     *
     * @param end the closing event, or {@code null} while the period is still open (drawn to the last event)
     */
    public record Period(PeerId process, PeriodKind kind, String resource, EventRecord start, EventRecord end) {
    }

    private final List<EventRecord> events = new ArrayList<>();
    private final Map<EventRecord, Integer> observedIndex = new HashMap<>();
    private final Map<MessageId, EventRecord> sendOf = new HashMap<>();
    private final List<Arrow> arrows = new ArrayList<>();
    private final List<Period> periods = new ArrayList<>();
    private final Map<PeerId, Integer> openWaiting = new HashMap<>();
    private final Map<PeerId, Integer> openCs = new HashMap<>();
    private final Map<PeerId, EventRecord> lastOf = new HashMap<>();
    private final TreeSet<PeerId> processes = new TreeSet<>();
    private int maxLamport;

    public ChronogramModel() {
    }

    /** Model with processes P1..Pn shown even before they have events. */
    public ChronogramModel(int n) {
        for (int i = 1; i <= n; i++) {
            processes.add(PeerId.of(i));
        }
    }

    /** Adds the next recorded event (events must come in recording order: a send before its receive). */
    public void add(EventRecord event) {
        observedIndex.put(event, events.size());
        events.add(event);
        processes.add(event.process());
        lastOf.put(event.process(), event);
        maxLamport = Math.max(maxLamport, event.lamport());

        switch (event.kind()) {
            case SEND -> event.messages().forEach(m -> sendOf.put(m.id(), event));
            case RECEIVE -> {
                Message message = event.message();
                EventRecord send = sendOf.get(message.id());
                if (send != null) {
                    arrows.add(new Arrow(send, event, message));
                }
            }
            case INTERNAL -> {
            }
        }

        PeerId p = event.process();
        switch (event.mark()) {
            case CS_REQUEST -> {
                openWaiting.put(p, periods.size());
                periods.add(new Period(p, PeriodKind.WAITING, resourceOf(event), event, null));
            }
            case CS_ENTER -> {
                close(openWaiting.remove(p), event);
                openCs.put(p, periods.size());
                periods.add(new Period(p, PeriodKind.CRITICAL_SECTION, resourceOf(event), event, null));
            }
            case CS_EXIT -> close(openCs.remove(p), event);
            case CS_DEFER, NONE -> {
            }
        }
    }

    public void addAll(List<EventRecord> records) {
        records.forEach(this::add);
    }

    private void close(Integer index, EventRecord end) {
        if (index != null) {
            Period open = periods.get(index);
            periods.set(index, new Period(open.process(), open.kind(), open.resource(), open.start(), end));
        }
    }

    private static String resourceOf(EventRecord event) {
        Message message = event.message();
        if (message != null && message.resource() != null) {
            return message.resource();
        }
        String note = event.note();
        if (note != null && note.startsWith("CS(") && note.endsWith(")")) {
            return note.substring(3, note.length() - 1);
        }
        return null;
    }

    public List<EventRecord> events() {
        return Collections.unmodifiableList(events);
    }

    public List<Arrow> arrows() {
        return Collections.unmodifiableList(arrows);
    }

    public List<Period> periods() {
        return Collections.unmodifiableList(periods);
    }

    /** Processes in id order (P1 on top). */
    public List<PeerId> processes() {
        return List.copyOf(processes);
    }

    /** Row of a process: 0 for the first one. */
    public int row(PeerId process) {
        return processes.headSet(process).size();
    }

    /** Last recorded event of a process, or {@code null}. */
    public EventRecord last(PeerId process) {
        return lastOf.get(process);
    }

    /** Column of an event in the given layout. */
    public int column(EventRecord event, Layout layout) {
        return layout == Layout.LAMPORT ? event.lamport() : observedIndex.getOrDefault(event, 0) + 1;
    }

    /** Number of columns needed by the given layout (the highest column). */
    public int columns(Layout layout) {
        return layout == Layout.LAMPORT ? maxLamport : events.size();
    }

    /**
     * Where {@code event} stands relative to {@code selected}, from the vector clocks (Mattern):
     * {@code BEFORE} if event → selected, {@code AFTER} if selected → event, {@code CONCURRENT} if neither,
     * {@code EQUAL} for the selected event itself.
     */
    public static Ordering relation(EventRecord event, EventRecord selected) {
        if (event == selected) {
            return Ordering.EQUAL;
        }
        Ordering ordering = VectorClock.compare(event.vector(), selected.vector());
        // Two distinct events never have equal vectors (each one ticks its own entry); be safe anyway.
        return ordering == Ordering.EQUAL ? Ordering.CONCURRENT : ordering;
    }

    /** How many events are before, after, and concurrent with {@code selected}. */
    public Map<Ordering, Integer> relationCounts(EventRecord selected) {
        Map<Ordering, Integer> counts = new TreeMap<>();
        for (Ordering o : Ordering.values()) {
            counts.put(o, 0);
        }
        for (EventRecord event : events) {
            counts.merge(relation(event, selected), 1, Integer::sum);
        }
        return counts;
    }

    /** Messages sent but not received yet. */
    public int inFlight() {
        long sent = events.stream().filter(e -> e.kind() == EventKind.SEND).mapToLong(e -> e.messages().size()).sum();
        return (int) (sent - arrows.size());
    }
}
