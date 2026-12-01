package peerdrive.sim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import peerdrive.clock.LamportDate;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

/**
 * End-of-run analysis of the recorded events. Pure functions: no threads, no printing.
 */
public final class SimulationAnalysis {

    private SimulationAnalysis() {
    }

    /** Lamport date {@code (H, i)} of an event. */
    public static LamportDate date(EventRecord event) {
        return new LamportDate(event.lamport(), event.process());
    }

    /**
     * Total order of all events (Ch2 §4): sorted by {@code (H, i)}. Two events of the same process never have
     * the same H, so the order is strict.
     */
    public static List<EventRecord> totalOrder(List<EventRecord> events) {
        return events.stream().sorted(Comparator.comparing(SimulationAnalysis::date)).toList();
    }

    /** How two events are related, from their vector clocks. */
    public static Ordering compare(EventRecord e, EventRecord f) {
        return VectorClock.compare(e.vector(), f.vector());
    }

    /**
     * Examples of causality between events of <b>different</b> processes: up to {@code max} pairs
     * {@code e → e'} and up to {@code max} pairs {@code e ‖ e'}, the earliest first (by the total order of
     * e'), at most one pair of each kind per e' and each e used once, so the examples are spread over the run.
     */
    public static List<CausalPair> causalityExamples(List<EventRecord> events, int max) {
        List<EventRecord> ordered = totalOrder(events);
        List<CausalPair> before = new ArrayList<>();
        List<CausalPair> concurrent = new ArrayList<>();
        Set<EventRecord> used = new HashSet<>();
        for (int j = 0; j < ordered.size() && (before.size() < max || concurrent.size() < max); j++) {
            EventRecord second = ordered.get(j);
            boolean beforeFound = false;
            boolean concurrentFound = false;
            for (int i = j - 1; i >= 0 && !(beforeFound && concurrentFound); i--) {
                EventRecord first = ordered.get(i);
                if (first.process().equals(second.process()) || used.contains(first)) {
                    continue;
                }
                Ordering ordering = compare(first, second);
                if (ordering == Ordering.BEFORE && !beforeFound && before.size() < max) {
                    before.add(new CausalPair(first, second, ordering));
                    used.add(first);
                    beforeFound = true;
                } else if (ordering == Ordering.CONCURRENT && !concurrentFound && concurrent.size() < max) {
                    concurrent.add(new CausalPair(first, second, ordering));
                    used.add(first);
                    concurrentFound = true;
                }
            }
        }
        List<CausalPair> result = new ArrayList<>(before);
        result.addAll(concurrent);
        return List.copyOf(result);
    }

    /**
     * Lamport's limitation (Ch2): pairs where {@code H(e) < H(e')} although e and e' are concurrent, so the
     * Lamport dates suggest an order that does not exist. Sorted by {@code (H(e'), H(e))}, so the first pairs
     * are early in the run and easy to find in the log.
     */
    public static List<CausalPair> lamportLimitations(List<EventRecord> events) {
        List<CausalPair> result = new ArrayList<>();
        for (EventRecord e : events) {
            for (EventRecord f : events) {
                if (e.lamport() < f.lamport() && compare(e, f) == Ordering.CONCURRENT) {
                    result.add(new CausalPair(e, f, Ordering.CONCURRENT));
                }
            }
        }
        result.sort(Comparator.<CausalPair>comparingInt(p -> p.second().lamport())
                .thenComparingInt(p -> p.first().lamport())
                .thenComparing(p -> p.first().process())
                .thenComparing(p -> p.second().process()));
        return List.copyOf(result);
    }

    /**
     * Checks that the recorded clocks respect the course properties: {@code e → e'} implies
     * {@code H(e) < H(e')} for every pair (clock condition), and every send is causally before its receive.
     *
     * @return a description of each violation (empty when the clocks are consistent)
     */
    public static List<String> clockViolations(List<EventRecord> events) {
        List<String> problems = new ArrayList<>();
        for (EventRecord e : events) {
            for (EventRecord f : events) {
                if (compare(e, f) == Ordering.BEFORE && e.lamport() >= f.lamport()) {
                    problems.add(e.name() + " -> " + f.name() + " but H=" + e.lamport() + " >= " + f.lamport());
                }
            }
        }
        Map<MessageId, EventRecord> sends = new HashMap<>();
        for (EventRecord e : events) {
            if (e.kind() == EventKind.SEND) {
                e.messages().forEach(m -> sends.put(m.id(), e));
            }
        }
        for (EventRecord r : events) {
            if (r.kind() == EventKind.RECEIVE) {
                EventRecord s = sends.get(r.message().id());
                if (s == null) {
                    problems.add(r.name() + " received " + r.message().id() + " that was never sent");
                } else if (compare(s, r) != Ordering.BEFORE) {
                    problems.add(s.name() + " (send) is not before " + r.name() + " (receive)");
                }
            }
        }
        return problems;
    }

    /** Counts the REQUEST and REPLY messages sent in the run. */
    static long messagesSent(List<EventRecord> events, MessageType type) {
        return events.stream()
                .filter(e -> e.kind() == EventKind.SEND)
                .flatMap(e -> e.messages().stream())
                .filter(m -> m.type() == type)
                .count();
    }

    /**
     * Finds messages delivered out of order on the same channel.
     *
     * <p>For each receiver and sender, walks the receive events in the receiver's own order and keeps the
     * highest sequence number seen so far. A message with a lower sequence number than that arrived after a
     * message that was sent later.
     *
     * @param events events in an order where each process's events appear in index order (the order of
     *               {@link peerdrive.events.EventBus#records()})
     */
    public static List<OutOfOrderDelivery> outOfOrderDeliveries(List<EventRecord> events) {
        Map<PeerId, Map<PeerId, MessageId>> latestByReceiverAndSender = new HashMap<>();
        List<OutOfOrderDelivery> result = new ArrayList<>();
        for (EventRecord event : events) {
            if (event.kind() != EventKind.RECEIVE) {
                continue;
            }
            MessageId id = event.message().id();
            Map<PeerId, MessageId> latestBySender =
                    latestByReceiverAndSender.computeIfAbsent(event.process(), receiver -> new HashMap<>());
            MessageId latest = latestBySender.get(id.sender());
            if (latest != null && id.seq() < latest.seq()) {
                result.add(new OutOfOrderDelivery(id.sender(), event.process(), latest, id));
            } else {
                latestBySender.put(id.sender(), id);
            }
        }
        return List.copyOf(result);
    }
}
