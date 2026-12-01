package peerdrive.peer;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import peerdrive.common.ControlType;
import peerdrive.common.PeerId;
import peerdrive.transport.Line;
import peerdrive.transport.LineCodec;
import peerdrive.transport.LineFormatException;

/**
 * Multicast discovery of the current tracker (PROJECT_PLAN.md §5.2.2), with the chapter 5 UDP tools
 * ({@link MulticastSocket}, {@link DatagramPacket}).
 *
 * <ul>
 *   <li><b>Request:</b> a starting peer sends {@code WHO_IS_TRACKER|nonce=..|port=..|.} to the group with TTL 1,
 *       waits up to {@code timeoutMs} for answers and retries.</li>
 *   <li><b>Answer:</b> only the current leader answers, {@code TRACKER_IS|id|name|nonce|port|.}, by unicast to
 *       the sender. The leader's host is the source address of the answer datagram.</li>
 *   <li>Answers with the wrong nonce are ignored; if several leaders answer (split brain) the highest PeerId
 *       wins, as the bully rule would decide.</li>
 * </ul>
 */
public final class TrackerDiscovery {

    public static final String DEFAULT_GROUP = "239.255.42.42";
    public static final int DEFAULT_PORT = 4446;
    private static final int MAX_DATAGRAM = 1024;

    private TrackerDiscovery() {
    }

    /** Address of the tracker found by discovery. */
    public record Found(PeerId id, String name, String host, int port) {
    }

    /** An answer datagram: its decoded line and its source address. */
    record Answer(Line line, String sourceHost) {
    }

    /** Picks the answer to use: right type and nonce, highest PeerId. */
    static Optional<Found> choose(String nonce, List<Answer> answers) {
        Found best = null;
        for (Answer answer : answers) {
            Line line = answer.line();
            if (!line.is(ControlType.TRACKER_IS) || !nonce.equals(line.get("nonce"))) {
                continue;
            }
            try {
                Found found = new Found(PeerId.of(line.intValue("id")), line.require("name"), answer.sourceHost(),
                        line.intValue("port"));
                if (best == null || found.id().compareTo(best.id()) > 0) {
                    best = found;
                }
            } catch (RuntimeException e) {
                // malformed answer: ignore it
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Asks the group who the tracker is.
     *
     * @return the tracker, or empty if nobody answered after {@code attempts} tries
     */
    public static Optional<Found> discover(InetAddress group, int groupPort, int myTcpPort, int timeoutMs, int attempts,
            Consumer<String> log) {
        String nonce = HexFormat.of().formatHex(new SecureRandom().generateSeed(4));
        byte[] request = LineCodec.encode(Line.of(ControlType.WHO_IS_TRACKER).with("nonce", nonce)
                .with("port", myTcpPort)).getBytes(StandardCharsets.UTF_8);
        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setTimeToLive(1); // stay on the local network
            socket.setSoTimeout(timeoutMs);
            for (int attempt = 1; attempt <= attempts; attempt++) {
                log.accept("multicast WHO_IS_TRACKER to " + group.getHostAddress() + ":" + groupPort
                        + " (attempt " + attempt + "/" + attempts + ")");
                socket.send(new DatagramPacket(request, request.length, group, groupPort));
                List<Answer> answers = new ArrayList<>();
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (true) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        break;
                    }
                    socket.setSoTimeout((int) remaining);
                    DatagramPacket packet = new DatagramPacket(new byte[MAX_DATAGRAM], MAX_DATAGRAM);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    try {
                        Line line = LineCodec.decode(new String(packet.getData(), 0, packet.getLength(),
                                StandardCharsets.UTF_8).strip());
                        answers.add(new Answer(line, packet.getAddress().getHostAddress()));
                    } catch (LineFormatException e) {
                        log.accept("ignored a malformed discovery answer: " + e.getMessage());
                    }
                }
                Optional<Found> found = choose(nonce, answers);
                if (found.isPresent()) {
                    log.accept("TRACKER_IS from " + found.get().host() + ": tracker is " + found.get().id()
                            + " (" + found.get().name() + ") port " + found.get().port());
                    return found;
                }
            }
        } catch (IOException e) {
            log.accept("multicast discovery failed: " + e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * The listener every peer runs: answers {@code WHO_IS_TRACKER} while this peer is the leader, ignores it
     * otherwise.
     */
    public static final class Responder implements Runnable, AutoCloseable {
        private final InetAddress group;
        private final MulticastSocket socket;
        private final Supplier<Line> answerIfLeader;
        private final Consumer<String> log;
        private volatile boolean closed;

        /**
         * @param answerIfLeader the {@code TRACKER_IS} line without nonce while this peer is the leader, or
         *                       {@code null} when it is not
         */
        @SuppressWarnings("deprecation") // joinGroup(InetAddress): the course form, still supported
        public Responder(InetAddress group, int port, Supplier<Line> answerIfLeader, Consumer<String> log)
                throws IOException {
            this.group = Objects.requireNonNull(group, "group");
            this.answerIfLeader = answerIfLeader;
            this.log = log;
            this.socket = new MulticastSocket(port); // address reuse: several peers on one PC can listen
            socket.joinGroup(group);
        }

        @Override
        public void run() {
            byte[] buffer = new byte[MAX_DATAGRAM];
            while (!closed) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (IOException e) {
                    if (!closed) {
                        log.accept("discovery listener: " + e.getMessage());
                    }
                    return;
                }
                try {
                    Line request = LineCodec.decode(new String(packet.getData(), 0, packet.getLength(),
                            StandardCharsets.UTF_8).strip());
                    if (!request.is(ControlType.WHO_IS_TRACKER)) {
                        continue;
                    }
                    Line answer = answerIfLeader.get();
                    if (answer == null) {
                        continue; // not the leader: stay quiet
                    }
                    byte[] data = LineCodec.encode(answer.with("nonce", request.require("nonce")))
                            .getBytes(StandardCharsets.UTF_8);
                    socket.send(new DatagramPacket(data, data.length, packet.getSocketAddress()));
                    log.accept("answered WHO_IS_TRACKER from " + packet.getAddress().getHostAddress() + ":"
                            + request.get("port"));
                } catch (LineFormatException | IOException e) {
                    log.accept("ignored a discovery datagram: " + e.getMessage());
                }
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public void close() {
            closed = true;
            try {
                socket.leaveGroup(group);
            } catch (IOException e) {
                // closing anyway
            }
            socket.close();
        }
    }
}
