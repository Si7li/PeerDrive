package peerdrive.clock;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import peerdrive.common.PeerId;

/**
 * Mattern vector clock of one process (Ch2 §5, PROJECT_PLAN.md §3.2).
 *
 * <p><b>Adaptation for a variable N:</b> the course uses an array of size N. Here the clock is a map
 * {@code PeerId -> Integer} and a missing entry counts as 0, so processes can join at any time without
 * resizing anything. The rules are unchanged:
 * <ul>
 *   <li>every event (internal, send, receive) increments the own entry: {@code V[i] = V[i] + 1};</li>
 *   <li>a sent message carries a copy of {@code V};</li>
 *   <li>on receive, {@code V[x] = max(V[x], m.V[x])} for every x, plus the own increment.</li>
 * </ul>
 *
 * <p>Thread-safe: every method is {@code synchronized}.
 */
public final class VectorClock {

    private final PeerId self;
    /** Guarded by {@code this}. */
    private final TreeMap<PeerId, Integer> entries = new TreeMap<>();

    public VectorClock(PeerId self) {
        this.self = Objects.requireNonNull(self, "self");
    }

    public PeerId self() {
        return self;
    }

    /** Internal or send event. @return a copy of the clock after the event */
    public synchronized SortedMap<PeerId, Integer> tick() {
        entries.merge(self, 1, Integer::sum);
        return snapshot();
    }

    /** Receive event of a message carrying {@code received}. @return a copy of the clock after the event */
    public synchronized SortedMap<PeerId, Integer> onReceive(Map<PeerId, Integer> received) {
        received.forEach((peer, value) -> {
            if (value < 0) {
                throw new IllegalArgumentException("negative vector entry " + peer + ":" + value);
            }
            entries.merge(peer, value, Math::max);
        });
        return tick();
    }

    /** Value of one entry (0 when missing). */
    public synchronized int get(PeerId peer) {
        return entries.getOrDefault(peer, 0);
    }

    /** Immutable copy of the current clock, sorted by PeerId. */
    public synchronized SortedMap<PeerId, Integer> snapshot() {
        return Collections.unmodifiableSortedMap(new TreeMap<>(entries));
    }

    /**
     * Compares two vector clocks (missing entries count as 0).
     *
     * <ul>
     *   <li>{@code V ≤ W} iff for all k, {@code V[k] ≤ W[k]};</li>
     *   <li>{@code V < W} iff {@code V ≤ W} and {@code V ≠ W}: {@link Ordering#BEFORE};</li>
     *   <li>neither {@code V ≤ W} nor {@code W ≤ V}: {@link Ordering#CONCURRENT}.</li>
     * </ul>
     */
    public static Ordering compare(Map<PeerId, Integer> v, Map<PeerId, Integer> w) {
        boolean vLessOrEqual = true;
        boolean wLessOrEqual = true;
        Set<PeerId> keys = new HashSet<>(v.keySet());
        keys.addAll(w.keySet());
        for (PeerId k : keys) {
            int a = v.getOrDefault(k, 0);
            int b = w.getOrDefault(k, 0);
            if (a > b) {
                vLessOrEqual = false;
            }
            if (b > a) {
                wLessOrEqual = false;
            }
        }
        if (vLessOrEqual && wLessOrEqual) {
            return Ordering.EQUAL;
        }
        if (vLessOrEqual) {
            return Ordering.BEFORE;
        }
        if (wLessOrEqual) {
            return Ordering.AFTER;
        }
        return Ordering.CONCURRENT;
    }

    /** Course-style text, e.g. {@code {1:2, 2:3, 3:1}}. */
    public static String format(Map<PeerId, Integer> vector) {
        StringBuilder text = new StringBuilder("{");
        new TreeMap<>(vector).forEach((peer, value) -> {
            if (text.length() > 1) {
                text.append(", ");
            }
            text.append(peer.value()).append(':').append(value);
        });
        return text.append('}').toString();
    }
}
