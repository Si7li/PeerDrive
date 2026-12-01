package peerdrive.sim;

import java.io.PrintStream;
import java.util.Objects;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import peerdrive.clock.VectorClock;
import peerdrive.common.PeerId;
import peerdrive.events.EventFormat;
import peerdrive.events.EventListener;
import peerdrive.events.EventRecord;

/**
 * CLI layer: prints each event as one line, with its Lamport date {@code (i, H)} and vector clock. Not part
 * of the core; the GUI will replace it later.
 *
 * <pre>
 * [P1] e12   H=(1,2)  V={1:2, 2:0, 3:0}  SEND   APP m1.1 -&gt; P2
 * [P2] e21   H=(2,3)  V={1:2, 2:1, 3:0}  RECV   APP m1.1 from P1
 * [P1] e14   H=(1,7)  V={1:4, 2:1, 3:1}  SEND   REQUEST(cs, 7) -&gt; P2, P3
 * [P3] e35   H=(3,8)  V={1:4, 2:1, 3:5}  DEFER  REQUEST(cs, 7) m1.3 from P1  ((7,1) &gt; (5,3))
 * </pre>
 *
 * <p>For N up to 5 the vector shows every process ({@code 0} for missing entries). For larger N it shows only
 * the non-zero entries and goes at the end of the line, so the other columns stay aligned.
 */
public final class ConsoleEventPrinter implements EventListener {

    private final PrintStream out;
    private final int processes;
    private final int processWidth;
    private final int dateWidth;
    private final int vectorWidth;

    /** @param processes number of processes, used to align the columns */
    public ConsoleEventPrinter(PrintStream out, int processes) {
        this.out = Objects.requireNonNull(out, "out");
        this.processes = processes;
        this.processWidth = ("[P" + processes + "]").length();
        this.dateWidth = ("H=(" + processes + ",99)").length();
        this.vectorWidth = processes <= 5 ? 2 + processes * 4 + (processes - 1) * 2 : 0;
    }

    @Override
    public void onEvent(EventRecord event) {
        out.println(format(event));
    }

    String format(EventRecord event) {
        String start = pad("[" + event.process() + "]", processWidth)
                + pad(event.name(), 5)
                + pad("H=(" + event.process().value() + "," + event.lamport() + ")", dateWidth);
        String rest = pad(EventFormat.label(event), 6) + EventFormat.body(event);
        if (processes > 5) {
            // Long vectors go last so the other columns stay aligned.
            return start + rest.stripTrailing() + "  V=" + vector(event.vector());
        }
        return (start + pad("V=" + vector(event.vector()), vectorWidth + 2) + rest).stripTrailing();
    }

    private String vector(Map<PeerId, Integer> vector) {
        if (processes > 5) {
            return VectorClock.format(vector);
        }
        SortedMap<PeerId, Integer> full = new TreeMap<>();
        for (int i = 1; i <= processes; i++) {
            full.put(PeerId.of(i), 0);
        }
        full.putAll(vector);
        return VectorClock.format(full);
    }

    /** Pads {@code text} with spaces to {@code width}, then adds one separating space. */
    private static String pad(String text, int width) {
        return text + " ".repeat(Math.max(0, width - text.length())) + " ";
    }
}
