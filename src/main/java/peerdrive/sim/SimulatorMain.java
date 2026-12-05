package peerdrive.sim;

import java.io.PrintStream;
import java.util.List;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.events.EventKind;
import peerdrive.events.EventRecord;

/**
 * Part 1 entry point (CLI layer): parses arguments, runs the simulator, prints events and the end-of-run
 * summary. All printing of Part 1 happens here and in {@link ConsoleEventPrinter}, never in the core.
 *
 * <pre>
 * java -cp target/classes peerdrive.sim.SimulatorMain --n 3 --events 10 --cs-requests 2 --seed 42
 * </pre>
 */
public final class SimulatorMain {

    private static final int MAX_LISTED = 10;
    private static final int TOTAL_ORDER_WIDTH = 100;

    private SimulatorMain() {
    }

    public static void main(String[] args) throws InterruptedException {
        SimConfig config;
        try {
            config = parse(args);
        } catch (HelpRequested e) {
            System.out.println(usage());
            return;
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println();
            System.err.println(usage());
            System.exit(2);
            return;
        }

        PrintStream out = System.out;
        out.printf("PeerDrive simulator: N=%d, events/process=%d, CS requests/process=%d, delay=[%d, %d] ms, "
                + "seed=%d%n%n", config.processes(), config.eventsPerProcess(), config.csRequests(),
                config.minDelayMs(), config.maxDelayMs(), config.seed());

        Simulator simulator = new Simulator(config);
        simulator.events().subscribe(new ConsoleEventPrinter(out, config.processes()));
        SimulationResult result;
        try {
            result = simulator.run();
        } catch (SimulationException e) {
            System.err.println();
            System.err.println("SIMULATION FAILED: " + e.getMessage());
            if (e.getCause() != null) {
                e.getCause().printStackTrace();
            }
            System.exit(1);
            return;
        }
        printSummary(out, result);
    }

    /** Prints the end-of-run summary (also shown by the GUI). */
    public static void printSummary(PrintStream out, SimulationResult result) {
        List<EventRecord> events = result.events();
        out.println();
        out.println("=== Run summary ===");
        out.printf("Events: %d (internal %d, send %d, receive %d)%n", events.size(),
                result.count(EventKind.INTERNAL), result.count(EventKind.SEND), result.count(EventKind.RECEIVE));
        out.printf("Messages: %d sent, %d received%n", result.messagesSent(), result.count(EventKind.RECEIVE));

        section(out, "Out-of-order deliveries (non-FIFO channels)");
        List<OutOfOrderDelivery> outOfOrder = result.outOfOrder();
        if (outOfOrder.isEmpty()) {
            out.println("(none in this run)");
        }
        outOfOrder.stream().limit(MAX_LISTED).forEach(d -> out.printf(
                "%s -> %s: %s received before %s, although it was sent after it%n",
                d.sender(), d.receiver(), d.receivedFirst(), d.receivedSecond()));
        more(out, outOfOrder.size());

        section(out, "Total order (Lamport)");
        printTotalOrder(out, SimulationAnalysis.totalOrder(events));
        List<String> violations = SimulationAnalysis.clockViolations(events);
        out.println(violations.isEmpty()
                ? "Clock check OK: for every pair, e -> e' implies H(e) < H(e'), and every send is before its receive."
                : "CLOCK CHECK FAILED: " + violations);

        section(out, "Causality examples (Mattern)");
        List<CausalPair> examples = SimulationAnalysis.causalityExamples(events, 3);
        if (examples.isEmpty()) {
            out.println("(not enough events on different processes)");
        }
        for (CausalPair pair : examples) {
            EventRecord e = pair.first();
            EventRecord f = pair.second();
            if (pair.ordering() == Ordering.BEFORE) {
                out.printf("%-6s -> %-6s  V(%s)=%s < V(%s)=%s%n", e.name(), f.name(),
                        e.name(), VectorClock.format(e.vector()), f.name(), VectorClock.format(f.vector()));
            } else {
                out.printf("%-6s || %-6s  V(%s)=%s and V(%s)=%s are not comparable%n", e.name(), f.name(),
                        e.name(), VectorClock.format(e.vector()), f.name(), VectorClock.format(f.vector()));
            }
        }

        section(out, "Lamport limitation detected");
        List<CausalPair> limitations = SimulationAnalysis.lamportLimitations(events);
        if (limitations.isEmpty()) {
            out.println("(no pair in this run: try more processes or events)");
        }
        limitations.stream().limit(3).forEach(pair -> {
            EventRecord e = pair.first();
            EventRecord f = pair.second();
            out.printf("H(%s)=%d < H(%s)=%d, yet %s || %s (no causal dependency): V(%s)=%s, V(%s)=%s%n",
                    e.name(), e.lamport(), f.name(), f.lamport(), e.name(), f.name(),
                    e.name(), VectorClock.format(e.vector()), f.name(), VectorClock.format(f.vector()));
        });
        if (limitations.size() > 3) {
            out.printf("... %d such pairs in total: H(e) < H(e') does not imply e -> e'.%n", limitations.size());
        }

        section(out, "Ricart-Agrawala");
        MutexStats mutex = result.mutex();
        out.printf("Requests: %d, entries: %d -> liveness %s%n", mutex.requests(), mutex.entries(),
                mutex.live() ? "OK" : "FAILED");
        out.printf("Most processes in the critical section at once: %d -> safety %s%n", mutex.maxInCS(),
                mutex.safe() ? "OK" : "VIOLATED");
        out.printf("Messages: %d REQUEST + %d REPLY = %d, expected 2(N-1) x entries = %d -> %s",
                mutex.requestMessages(), mutex.replyMessages(), mutex.messages(), mutex.expectedMessages(),
                mutex.messages() == mutex.expectedMessages() ? "OK" : "MISMATCH");
        out.println(mutex.entries() == 0 ? "" : String.format(" (%.1f per entry)", mutex.messagesPerEntry()));
        out.println();
        out.println("All threads stopped.");
    }

    private static void printTotalOrder(PrintStream out, List<EventRecord> ordered) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < ordered.size(); i++) {
            String item = (i == 0 ? "" : " << ") + ordered.get(i).name();
            if (line.length() + item.length() > TOTAL_ORDER_WIDTH && line.length() > 0) {
                out.println(line);
                line.setLength(0);
                item = "<< " + ordered.get(i).name();
            }
            line.append(item);
        }
        if (line.length() > 0) {
            out.println(line);
        }
    }

    private static void section(PrintStream out, String title) {
        out.println();
        out.println("=== " + title + " ===");
    }

    private static void more(PrintStream out, int total) {
        if (total > MAX_LISTED) {
            out.printf("... and %d more%n", total - MAX_LISTED);
        }
    }

    /**
     * Parses the simulator options (also used by the GUI).
     *
     * @throws IllegalArgumentException on an unknown or invalid option
     */
    public static SimConfig parse(String[] args) {
        int processes = SimConfig.DEFAULT_PROCESSES;
        int events = SimConfig.DEFAULT_EVENTS_PER_PROCESS;
        int csRequests = SimConfig.DEFAULT_CS_REQUESTS;
        int minDelay = SimConfig.DEFAULT_MIN_DELAY_MS;
        int maxDelay = SimConfig.DEFAULT_MAX_DELAY_MS;
        int maxPause = SimConfig.DEFAULT_MAX_PAUSE_MS;
        long seed = System.nanoTime(); // printed in the header, so any run can be replayed

        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (option.equals("--help") || option.equals("-h")) {
                throw new HelpRequested();
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value after " + option);
            }
            String value = args[++i];
            switch (option) {
                case "--n" -> processes = parseInt(option, value);
                case "--events" -> events = parseInt(option, value);
                case "--cs-requests" -> csRequests = parseInt(option, value);
                case "--min-delay" -> minDelay = parseInt(option, value);
                case "--max-delay" -> maxDelay = parseInt(option, value);
                case "--max-pause" -> maxPause = parseInt(option, value);
                case "--seed" -> seed = parseLong(option, value);
                default -> throw new IllegalArgumentException("unknown option " + option);
            }
        }
        return new SimConfig(processes, events, csRequests, minDelay, maxDelay, maxPause, SimConfig.DEFAULT_SEND_PERCENT, seed);
    }

    public static String usage() {
        return """
                Usage: java -cp target/classes peerdrive.sim.SimulatorMain [options]
                  --n <count>         number of processes N (default %d)
                  --events <count>    actions per process: internal events or sends (default %d)
                  --cs-requests <n>   critical-section requests per process, Ricart-Agrawala (default %d)
                  --min-delay <ms>    minimum message delay (default %d)
                  --max-delay <ms>    maximum message delay (default %d)
                  --max-pause <ms>    maximum pause between two actions of a process (default %d)
                  --seed <number>     seed for all random choices and delays (default: random, printed)
                  --help              show this help"""
                .formatted(SimConfig.DEFAULT_PROCESSES, SimConfig.DEFAULT_EVENTS_PER_PROCESS, SimConfig.DEFAULT_CS_REQUESTS,
                        SimConfig.DEFAULT_MIN_DELAY_MS, SimConfig.DEFAULT_MAX_DELAY_MS, SimConfig.DEFAULT_MAX_PAUSE_MS);
    }

    private static int parseInt(String option, String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects an integer, got '" + value + "'");
        }
    }

    private static long parseLong(String option, String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects an integer, got '" + value + "'");
        }
    }

    /** Thrown by {@link #parse} when {@code --help} is given. */
    public static final class HelpRequested extends RuntimeException {
        private static final long serialVersionUID = 1L;

        HelpRequested() {
            super(null, null, false, false);
        }
    }
}
