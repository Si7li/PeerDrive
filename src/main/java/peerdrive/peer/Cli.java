package peerdrive.peer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import peerdrive.clock.VectorClock;
import peerdrive.common.Manifest;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.events.EventFormat;
import peerdrive.events.EventListener;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;

/**
 * Command-line layer of a peer (PROJECT_PLAN.md §5.6): reads commands, prints {@link PeerEvent}s and clock
 * events. All printing of Part 2 happens here; the core only reports events.
 */
public final class Cli implements PeerListener, EventListener {

    static final String HELP = """
            Commands:
              peers                     list members (id, name, host, port), marking the tracker
              files                     list the catalog (name, version, holders)
              share <path>              add a local file to the shared catalog
              get <file>                download the latest version (chunks from every holder)
              subscribe <file>          follow updates of a file
              unsubscribe <file>
              lock <file>               request exclusive access (Ricart-Agrawala; blocks until granted)
              edit <file> "<text>"      append a line (requires the lock)
              release <file>            publish the new version and release the lock
              clock                     show the Lamport clock and the vector clock
              status                    lock states, tracker, election, suspected peers
              ping <peerId>             debug: send a PING and watch the clocks on both sides
              help                      this list
              quit                      clean LEAVE and exit""";

    private final PrintStream out;
    private final boolean verbose;
    private volatile Peer peer;

    public Cli(PrintStream out, boolean verbose) {
        this.out = out;
        this.verbose = verbose;
    }

    void attach(Peer p) {
        this.peer = p;
        p.events().subscribe(this);
    }

    // ---------------------------------------------------------------- events

    @Override
    public void onPeerEvent(PeerEvent event) {
        String tag = switch (event.kind()) {
            case MEMBERSHIP -> "member";
            case TRACKER -> "tracker";
            case ELECTION -> "election";
            case LOCK -> "lock";
            case FILE -> "file";
            case DOWNLOAD -> "download";
            case NETWORK -> "net";
            case WARNING -> "WARNING";
            case ERROR -> "ERROR";
            case INFO -> "info";
        };
        print("[" + tag + "] " + event.text());
    }

    /** Clock events: Ricart–Agrawala and PING always, the rest (chunks, bitfields) only with --verbose. */
    @Override
    public void onEvent(EventRecord event) {
        boolean interesting = event.mark() != EventMark.NONE || event.message() == null
                || event.message().type() == MessageType.REQUEST || event.message().type() == MessageType.REPLY
                || event.message().type() == MessageType.PING;
        if (!interesting && !verbose) {
            return;
        }
        print("[" + event.process() + "] " + pad(event.name(), 6) + pad("H=(" + event.process().value() + ","
                + event.lamport() + ")", 10) + pad("V=" + VectorClock.format(event.vector()), 18)
                + pad(EventFormat.label(event), 6) + EventFormat.body(event));
    }

    private synchronized void print(String line) {
        out.println(line);
    }

    private static String pad(String text, int width) {
        return text + " ".repeat(Math.max(0, width - text.length())) + " ";
    }

    // ---------------------------------------------------------------- commands

    /** Reads and runs commands until {@code quit} or end of input. */
    void run(BufferedReader in) throws IOException {
        print("Type 'help' for the list of commands.");
        String line;
        while ((line = in.readLine()) != null) {
            line = line.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (!execute(line)) {
                return;
            }
        }
        peer.quit(); // end of input: leave cleanly
    }

    /** @return {@code false} when the peer quit */
    boolean execute(String line) {
        String[] parts = line.split("\\s+", 2);
        String command = parts[0].toLowerCase();
        String arg = parts.length > 1 ? parts[1].strip() : "";
        try {
            switch (command) {
                case "peers" -> printPeers();
                case "files" -> printFiles();
                case "share" -> peer.share(Path.of(require(arg, "share <path>")));
                case "get" -> peer.get(require(arg, "get <file>"));
                case "subscribe" -> peer.subscribe(require(arg, "subscribe <file>"));
                case "unsubscribe" -> peer.unsubscribe(require(arg, "unsubscribe <file>"));
                case "lock" -> peer.lock(require(arg, "lock <file>"));
                case "edit" -> edit(arg);
                case "release" -> {
                    Manifest published = peer.release(require(arg, "release <file>"));
                    if (published == null) {
                        print("(no edit: nothing published)");
                    }
                }
                case "clock" -> print(peer.clockText());
                case "status" -> printStatus();
                case "ping" -> peer.ping(PeerId.of(Integer.parseInt(require(arg, "ping <peerId>").replaceFirst("^[Pp]", ""))));
                case "help", "?" -> print(HELP);
                case "quit", "exit" -> {
                    print("Leaving...");
                    peer.quit();
                    return false;
                }
                default -> print("Unknown command '" + command + "'. Type 'help'.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            print("interrupted");
        } catch (TrackerUnavailableException e) {
            print("Tracker unavailable: " + e.getMessage());
        } catch (IOException | RuntimeException e) {
            print("Error: " + e.getMessage());
        }
        return !peer.isClosed();
    }

    private void edit(String arg) throws IOException {
        String[] parts = arg.split("\\s+", 2);
        if (parts.length < 2 || parts[0].isEmpty()) {
            throw new IllegalArgumentException("usage: edit <file> \"<text>\"");
        }
        String text = parts[1].strip();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1);
        }
        peer.edit(parts[0], text);
    }

    private static String require(String arg, String usage) {
        if (arg.isEmpty()) {
            throw new IllegalArgumentException("usage: " + usage);
        }
        return arg;
    }

    private void printPeers() {
        PeerId leader = peer.leader();
        Set<PeerId> suspected = peer.suspected();
        print("Members (" + peer.peers().size() + "):");
        for (PeerInfo info : peer.peers()) {
            String marks = (info.id().equals(leader) ? "  [TRACKER]" : "")
                    + (info.id().equals(peer.self().id()) ? "  (me)" : "")
                    + (suspected.contains(info.id()) ? "  SUSPECTED" : "");
            print(String.format("  %-4s %-10s %s:%d%s", info.id(), info.name(), info.host(), info.port(), marks));
        }
        if (leader == null) {
            print("  (no tracker right now: election in progress)");
        }
    }

    private void printFiles() throws TrackerUnavailableException {
        List<Peer.FileEntry> files = peer.files();
        if (files.isEmpty()) {
            print("(catalog is empty)");
        }
        for (Peer.FileEntry entry : files) {
            Manifest m = entry.manifest();
            Manifest local = peer.localManifest(m.name());
            String mine = local == null ? "" : local.versionText().equals(m.versionText()) ? "  (have it)" : "  (have older)";
            print(String.format("  %-20s v%-14s %10d B  holders %s  subscribers %s%s", m.name(),
                    VectorClock.format(m.version()), m.size(), entry.holders(), entry.subscribers(), mine));
        }
    }

    private void printStatus() {
        print("Me: " + peer.self() + (peer.isTracker() ? "  [TRACKER]" : ""));
        print("Tracker: " + (peer.leader() == null ? "none (election in progress)" : peer.leader())
                + (peer.electionRunning() ? "  (election running)" : ""));
        print("Suspected: " + (peer.suspected().isEmpty() ? "none" : peer.suspected()));
        Map<String, String> locks = peer.lockStates();
        print("Locks: " + (locks.isEmpty() ? "none" : locks.entrySet().stream()
                .map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining("; "))));
        print("Subscriptions: " + (peer.subscriptions().isEmpty() ? "none" : peer.subscriptions()));
        print(peer.clockText());
    }
}
