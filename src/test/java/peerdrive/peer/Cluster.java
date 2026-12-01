package peerdrive.peer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

/**
 * Several peers in one JVM on localhost, each with its own port and folder (PROJECT_PLAN.md §6). Multicast is
 * off (tests use {@code --join}) and timings are short. Set {@code -Dpeerdrive.debug=true} to print events.
 */
final class Cluster implements AutoCloseable {

    static final boolean DEBUG = Boolean.getBoolean("peerdrive.debug");

    final Path root;
    final List<Peer> peers = new CopyOnWriteArrayList<>();
    final Map<String, List<PeerEvent>> events = new ConcurrentHashMap<>();
    private final UnaryOperator<PeerConfig> tuning;

    Cluster(Path root) {
        this(root, UnaryOperator.identity());
    }

    Cluster(Path root, UnaryOperator<PeerConfig> tuning) {
        this.root = root;
        this.tuning = tuning;
    }

    PeerConfig config(String name) {
        return tuning.apply(PeerConfig.defaults(name, 0, root.resolve(name))
                .withMulticast(false, TrackerDiscovery.DEFAULT_GROUP, TrackerDiscovery.DEFAULT_PORT)
                .withTimings(100, 600, 250, 600, 2000)
                .withRetry(100));
    }

    private PeerListener listener(String name) {
        List<PeerEvent> log = events.computeIfAbsent(name, n -> new CopyOnWriteArrayList<>());
        return event -> {
            log.add(event);
            if (DEBUG) {
                System.out.println("[" + name + "] " + event.kind() + " " + event.text());
            }
        };
    }

    Peer bootstrap(String name) throws IOException, InterruptedException {
        return add(Peer.start(config(name).withBootstrap(), listener(name)));
    }

    Peer join(String name, Peer contact) throws IOException, InterruptedException {
        return add(Peer.start(config(name).withJoin("localhost", contact.port()), listener(name)));
    }

    private Peer add(Peer peer) {
        peers.add(peer);
        return peer;
    }

    /** Simulates a crash: everything stops, no LEAVE. */
    void crash(Peer peer) {
        peer.close();
        peers.remove(peer);
    }

    List<Peer> alive() {
        return new ArrayList<>(peers);
    }

    boolean saw(String name, String text) {
        return events.getOrDefault(name, List.of()).stream().anyMatch(e -> e.text().contains(text));
    }

    static void await(BooleanSupplier condition, long timeoutMs, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out after " + timeoutMs + " ms waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    @Override
    public void close() {
        peers.forEach(Peer::close);
        peers.clear();
    }
}
