package peerdrive.common;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import peerdrive.transport.Line;

/**
 * Identity and address of a peer: what the tracker hands out and peers keep in their member list.
 *
 * @param id   PeerId assigned by the tracker
 * @param name human-readable name given on the command line ({@code --name})
 * @param host host or IP where the peer's server socket is reachable
 * @param port TCP port of the peer's server socket
 */
public record PeerInfo(PeerId id, String name, String host, int port) {

    public PeerInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(host, "host");
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("invalid port " + port);
        }
    }

    public PeerInfo withHost(String newHost) {
        return new PeerInfo(id, name, newHost, port);
    }

    /** Writes this peer as payload fields {@code <prefix>id}, {@code <prefix>name}, ... (PROJECT_PLAN.md §5.2.1). */
    public Map<String, String> toFields(String prefix) {
        Map<String, String> fields = new TreeMap<>();
        fields.put(prefix + "id", String.valueOf(id.value()));
        fields.put(prefix + "name", name);
        fields.put(prefix + "host", host);
        fields.put(prefix + "port", String.valueOf(port));
        return fields;
    }

    public static PeerInfo fromFields(Line line, String prefix) {
        return new PeerInfo(PeerId.of(line.intValue(prefix + "id")), line.require(prefix + "name"),
                line.require(prefix + "host"), line.intValue(prefix + "port"));
    }

    /** {@code P3 (C) 192.168.1.10:6003}. */
    @Override
    public String toString() {
        return id + " (" + name + ") " + host + ":" + port;
    }
}
