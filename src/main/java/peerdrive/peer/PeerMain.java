package peerdrive.peer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.file.Path;

/**
 * Part 2 entry point: one peer with its command line (CLI layer).
 *
 * <pre>
 * java -cp target/classes peerdrive.peer.PeerMain --name A --port 6001 --dir peerA --bootstrap
 * java -cp target/classes peerdrive.peer.PeerMain --name B --port 6002 --dir peerB            (multicast)
 * java -cp target/classes peerdrive.peer.PeerMain --name C --port 6003 --dir peerC --join localhost:6001
 * </pre>
 *
 * Ctrl+C stops the peer <b>without</b> {@code LEAVE} (a crash, for the failure scenarios); {@code quit} leaves
 * cleanly.
 */
public final class PeerMain {

    private PeerMain() {
    }

    public static void main(String[] args) throws InterruptedException {
        Options options;
        try {
            options = parse(args);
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
        Cli cli = new Cli(System.out, options.verbose());
        System.out.println("PeerDrive peer " + options.config().name() + " starting on port " + options.config().port()
                + ", folder " + options.config().dir().toAbsolutePath());
        Peer peer;
        try {
            peer = Peer.start(options.config(), cli);
        } catch (IOException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
            return;
        }
        cli.attach(peer);
        try {
            Charset console = System.console() != null ? System.console().charset() : Charset.defaultCharset();
            cli.run(new BufferedReader(new InputStreamReader(System.in, console)));
        } catch (IOException e) {
            System.err.println("Error reading commands: " + e.getMessage());
            peer.quit();
        }
        System.out.println("Bye.");
        System.exit(0);
    }

    /** Parsed command line: the peer's configuration and whether to print chunk-level events. */
    public record Options(PeerConfig config, boolean verbose) {
    }

    /**
     * Parses the peer options (also used by the GUI).
     *
     * @throws IllegalArgumentException on a missing or invalid option
     */
    public static Options parse(String[] args) {
        String name = null;
        Integer port = null;
        String dir = null;
        boolean bootstrap = false;
        String join = null;
        boolean multicast = true;
        String mcast = TrackerDiscovery.DEFAULT_GROUP + ":" + TrackerDiscovery.DEFAULT_PORT;
        int chunkSize = PeerConfig.DEFAULT_CHUNK_SIZE;
        long chunkDelay = 0;
        long heartbeat = 1000;
        long timeout = 5000;
        long election = 1500;
        boolean verbose = false;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            switch (option) {
                case "--help", "-h" -> throw new HelpRequested();
                case "--bootstrap" -> bootstrap = true;
                case "--no-multicast" -> multicast = false;
                case "--verbose" -> verbose = true;
                default -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("missing value after " + option);
                    }
                    String value = args[++i];
                    switch (option) {
                        case "--name" -> name = value;
                        case "--port" -> port = parseInt(option, value);
                        case "--dir" -> dir = value;
                        case "--join" -> join = value;
                        case "--mcast" -> mcast = value;
                        case "--chunk-size" -> chunkSize = parseInt(option, value);
                        case "--chunk-delay-ms" -> chunkDelay = parseInt(option, value);
                        case "--heartbeat-ms" -> heartbeat = parseInt(option, value);
                        case "--timeout-ms" -> timeout = parseInt(option, value);
                        case "--election-timeout-ms" -> election = parseInt(option, value);
                        default -> throw new IllegalArgumentException("unknown option " + option);
                    }
                }
            }
        }
        if (name == null || port == null) {
            throw new IllegalArgumentException("--name and --port are required");
        }
        String[] group = hostPort("--mcast", mcast);
        PeerConfig config = PeerConfig.defaults(name, port, Path.of(dir == null ? "peer" + name : dir))
                .withMulticast(multicast, group[0], Integer.parseInt(group[1]))
                .withChunks(chunkSize, chunkDelay)
                .withTimings(heartbeat, timeout, election, 2 * election, 5000 + 2 * chunkDelay);
        if (bootstrap) {
            config = config.withBootstrap();
        }
        if (join != null) {
            String[] contact = hostPort("--join", join);
            config = config.withJoin(contact[0], Integer.parseInt(contact[1]));
        }
        return new Options(config, verbose);
    }

    private static String[] hostPort(String option, String value) {
        int colon = value.lastIndexOf(':');
        if (colon < 1 || colon == value.length() - 1) {
            throw new IllegalArgumentException(option + " expects host:port, got '" + value + "'");
        }
        parseInt(option, value.substring(colon + 1));
        return new String[] {value.substring(0, colon), value.substring(colon + 1)};
    }

    private static int parseInt(String option, String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects an integer, got '" + value + "'");
        }
    }

    public static String usage() {
        return """
                Usage: java -cp target/classes peerdrive.peer.PeerMain --name <A> --port <p> [options]
                  --name <name>             peer name (required)
                  --port <port>             TCP port of this peer (required)
                  --dir <folder>            folder for this peer's files (default peer<name>)
                  --bootstrap               first peer: becomes P1 and the tracker
                  --join <host:port>        any running peer, used when multicast discovery finds nobody
                  --no-multicast            no multicast discovery (then --join is needed) and no answers
                  --mcast <group:port>      discovery group (default %s:%d)
                  --chunk-size <bytes>      chunk size (default %d, max 1 MB)
                  --chunk-delay-ms <ms>     slow down each chunk request (demo of parallel downloads)
                  --heartbeat-ms <ms>       heartbeat period (default 1000)
                  --timeout-ms <ms>         failure timeout, at least 3 x heartbeat (default 5000)
                  --election-timeout-ms <ms> wait for ALIVE during an election (default 1500)
                  --verbose                 also print chunk and bitfield messages and transport details
                  --help                    show this help
                """.formatted(TrackerDiscovery.DEFAULT_GROUP, TrackerDiscovery.DEFAULT_PORT, PeerConfig.DEFAULT_CHUNK_SIZE)
                + Cli.HELP;
    }

    /** Thrown by {@link #parse} for {@code --help}. */
    public static final class HelpRequested extends RuntimeException {
        private static final long serialVersionUID = 1L;

        HelpRequested() {
            super(null, null, false, false);
        }
    }
}
