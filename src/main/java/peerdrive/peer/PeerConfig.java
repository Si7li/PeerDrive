package peerdrive.peer;

import java.nio.file.Path;
import java.util.Objects;
import peerdrive.common.Manifest;

/**
 * Settings of one peer (command-line options of {@code PeerMain}, PROJECT_PLAN.md §5.1).
 *
 * @param name                 human-readable name ({@code --name})
 * @param port                 TCP port of the server socket ({@code --port}); 0 picks a free port (tests)
 * @param dir                  folder holding this peer's files ({@code --dir})
 * @param bootstrap            first peer: becomes PeerId 1 and the tracker ({@code --bootstrap})
 * @param joinHost             fallback contact when multicast finds nobody ({@code --join host:port}), or null
 * @param joinPort             port of the fallback contact
 * @param multicast            use multicast discovery ({@code --no-multicast} turns it off)
 * @param mcastGroup           discovery group ({@code --mcast group:port})
 * @param mcastPort            discovery port
 * @param chunkSize            chunk size in bytes ({@code --chunk-size}, max 1 MB)
 * @param chunkDelayMs         demo throttle before each chunk request ({@code --chunk-delay-ms})
 * @param heartbeatMs          heartbeat period
 * @param timeoutMs            silence after which a peer (or the leader) is considered dead
 * @param electionTimeoutMs    wait for ALIVE
 * @param coordinatorTimeoutMs wait for COORDINATOR after an ALIVE
 * @param discoveryTimeoutMs   wait for TRACKER_IS per attempt
 * @param chunkTimeoutMs       wait for a BITFIELD or CHUNK answer
 * @param retryMs              pause between reconnection attempts
 */
public record PeerConfig(
        String name,
        int port,
        Path dir,
        boolean bootstrap,
        String joinHost,
        int joinPort,
        boolean multicast,
        String mcastGroup,
        int mcastPort,
        int chunkSize,
        long chunkDelayMs,
        long heartbeatMs,
        long timeoutMs,
        long electionTimeoutMs,
        long coordinatorTimeoutMs,
        int discoveryTimeoutMs,
        long chunkTimeoutMs,
        long retryMs) {

    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024;
    public static final int MAX_PARALLEL_SOURCES = 4;

    public PeerConfig {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(dir, "dir");
        Objects.requireNonNull(mcastGroup, "mcastGroup");
        if (name.isBlank()) {
            throw new IllegalArgumentException("--name must not be empty");
        }
        if (chunkSize < 1 || chunkSize > Manifest.MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("--chunk-size must be in [1, " + Manifest.MAX_CHUNK_SIZE + "]");
        }
        if (timeoutMs < 3 * heartbeatMs) {
            throw new IllegalArgumentException("timeout (" + timeoutMs + " ms) must be at least 3 x heartbeat ("
                    + heartbeatMs + " ms)");
        }
        if (bootstrap && joinHost != null) {
            throw new IllegalArgumentException("--bootstrap and --join cannot be used together");
        }
    }

    /** Defaults for a peer named {@code name} on {@code port} storing files in {@code dir}. */
    public static PeerConfig defaults(String name, int port, Path dir) {
        return new PeerConfig(name, port, dir, false, null, 0, true, TrackerDiscovery.DEFAULT_GROUP,
                TrackerDiscovery.DEFAULT_PORT, DEFAULT_CHUNK_SIZE, 0, 1000, 5000, 1500, 3000, 1000, 5000, 500);
    }

    public PeerConfig withBootstrap() {
        return new PeerConfig(name, port, dir, true, null, 0, multicast, mcastGroup, mcastPort, chunkSize,
                chunkDelayMs, heartbeatMs, timeoutMs, electionTimeoutMs, coordinatorTimeoutMs, discoveryTimeoutMs,
                chunkTimeoutMs, retryMs);
    }

    public PeerConfig withJoin(String host, int contactPort) {
        return new PeerConfig(name, port, dir, false, host, contactPort, multicast, mcastGroup, mcastPort, chunkSize,
                chunkDelayMs, heartbeatMs, timeoutMs, electionTimeoutMs, coordinatorTimeoutMs, discoveryTimeoutMs,
                chunkTimeoutMs, retryMs);
    }

    public PeerConfig withMulticast(boolean enabled, String group, int groupPort) {
        return new PeerConfig(name, port, dir, bootstrap, joinHost, joinPort, enabled, group, groupPort, chunkSize,
                chunkDelayMs, heartbeatMs, timeoutMs, electionTimeoutMs, coordinatorTimeoutMs, discoveryTimeoutMs,
                chunkTimeoutMs, retryMs);
    }

    public PeerConfig withChunks(int size, long delayMs) {
        return new PeerConfig(name, port, dir, bootstrap, joinHost, joinPort, multicast, mcastGroup, mcastPort, size,
                delayMs, heartbeatMs, timeoutMs, electionTimeoutMs, coordinatorTimeoutMs, discoveryTimeoutMs,
                chunkTimeoutMs, retryMs);
    }

    public PeerConfig withRetry(long reconnectMs) {
        return new PeerConfig(name, port, dir, bootstrap, joinHost, joinPort, multicast, mcastGroup, mcastPort,
                chunkSize, chunkDelayMs, heartbeatMs, timeoutMs, electionTimeoutMs, coordinatorTimeoutMs,
                discoveryTimeoutMs, chunkTimeoutMs, reconnectMs);
    }

    /** Heartbeat, failure timeout, election timeouts and chunk timeout together. */
    public PeerConfig withTimings(long heartbeat, long timeout, long election, long coordinator, long chunkTimeout) {
        return new PeerConfig(name, port, dir, bootstrap, joinHost, joinPort, multicast, mcastGroup, mcastPort,
                chunkSize, chunkDelayMs, heartbeat, timeout, election, coordinator, discoveryTimeoutMs, chunkTimeout,
                retryMs);
    }
}
