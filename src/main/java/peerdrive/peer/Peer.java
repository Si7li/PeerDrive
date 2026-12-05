package peerdrive.peer;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import peerdrive.clock.ProcessClock;
import peerdrive.clock.VectorClock;
import peerdrive.common.ControlType;
import peerdrive.common.Manifest;
import peerdrive.common.Message;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.common.Threads;
import peerdrive.election.BullyElection;
import peerdrive.events.EventBus;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.tracker.TrackerService;
import peerdrive.transport.Line;
import peerdrive.transport.LineCodec;
import peerdrive.transport.LineFormatException;
import peerdrive.transport.SocketTransport;

/**
 * One PeerDrive peer (Part 2 core, PROJECT_PLAN.md §5). Every peer runs the same code; the current leader also
 * hosts the {@link TrackerService}. The peer never prints: it reports {@link PeerEvent}s to its
 * {@link PeerListener} and clock events ({@link EventRecord}s) to {@link #events()}.
 *
 * <p>What it wires together:
 * <ul>
 *   <li>{@link SocketTransport}: links to other peers (line protocol, queue + writer per destination) and
 *       one-shot requests (registration, tracker requests).</li>
 *   <li>{@link Membership} kept in sync from {@code PEER_JOINED} / {@code PEER_LEFT}; suspicion on socket errors,
 *       confirmed by the tracker (§3.4).</li>
 *   <li>{@link ProcessClock}: Lamport and vector clocks updated on every peer message.</li>
 *   <li>{@link LockManager}: one Ricart–Agrawala instance per file, the Part 1 class unchanged.</li>
 *   <li>{@link BullyElection} when the leader is lost; {@link TrackerService} when this peer is the leader.</li>
 *   <li>{@link FileStore} and {@link DownloadManager} for files, chunks and versions.</li>
 *   <li>{@link TrackerDiscovery}: finding the tracker by multicast, answering while leader.</li>
 * </ul>
 *
 * <p>Threads (Ch4): transport accept/reader/writer threads; a {@link ScheduledExecutorService} for heartbeats,
 * tracker timeouts and election timers; a single-thread executor for lines the hosted tracker sends to this
 * peer itself; a cached pool for downloads and background work; the multicast listener. Commands
 * ({@link #lock}, {@link #get}, ...) run on the caller's thread and may block it, never message handling.
 */
public final class Peer implements AutoCloseable {

    private static final int TRACKER_REQUEST_TIMEOUT_MS = 3000;

    private final PeerConfig config;
    private final PeerListener listener;
    private final EventBus events = new EventBus();
    private final SocketTransport transport;
    private final Membership membership = new Membership();
    private final FileStore store;
    private final Replies replies = new Replies();
    private final ScheduledExecutorService scheduler;
    private final ExecutorService localDelivery;
    private final ExecutorService workers;
    private final TrackerClient trackerClient;
    /** Serializes changes of the leader role (becoming tracker, accepting a leader, losing the leader). */
    private final Object leaderLock = new Object();
    /** Files this peer follows. Guarded by itself. */
    private final Set<String> subscriptions = new TreeSet<>();
    /** Newest manifest seen per file (from UPDATEs), for syncing during an election gap. Guarded by itself. */
    private final Map<String, Manifest> latestKnown = new TreeMap<>();
    /** Files being downloaded right now. Guarded by itself (also its monitor for waiting). */
    private final Set<String> downloading = new HashSet<>();

    private volatile PeerInfo self;
    private volatile ProcessClock clock;
    private volatile LockManager locks;
    private volatile BullyElection election;
    private volatile DownloadManager downloader;
    private volatile TrackerService tracker;
    private volatile long lastAckMs;
    private volatile boolean closed;
    /** Set when {@code LEAVE} was sent: connection losses are expected from then on. */
    private volatile boolean leaving;
    private volatile TrackerDiscovery.Responder responder;

    private Peer(PeerConfig config, PeerListener listener) throws IOException {
        this.config = config;
        this.listener = listener;
        this.store = new FileStore(config.dir());
        this.transport = new SocketTransport(config.port(), new TransportCallbacks(), config.retryMs());
        String tag = "-" + transport.port() + "-";
        this.scheduler = Executors.newScheduledThreadPool(2, Threads.named("peer-timer" + tag));
        this.localDelivery = Executors.newSingleThreadExecutor(Threads.named("peer-local" + tag));
        this.workers = Executors.newCachedThreadPool(Threads.named("peer-work" + tag));
        this.trackerClient = new TrackerClient(membership, () -> self.id(), () -> tracker, TRACKER_REQUEST_TIMEOUT_MS);
    }

    /**
     * Starts a peer: binds its port, finds the tracker (bootstrap, multicast discovery, then {@code --join}),
     * registers, and starts heartbeats and the discovery listener.
     *
     * @throws IOException if the port cannot be bound or no tracker can be found or reached
     */
    public static Peer start(PeerConfig config, PeerListener listener) throws IOException, InterruptedException {
        Peer peer = new Peer(config, listener);
        try {
            peer.joinGroup();
            peer.startServices();
            return peer;
        } catch (IOException | InterruptedException | RuntimeException e) {
            peer.close();
            throw e;
        }
    }

    // ================================================================= joining

    private void joinGroup() throws IOException, InterruptedException {
        if (config.bootstrap()) {
            initIdentity(new PeerInfo(PeerId.of(1), config.name(), "localhost", transport.port()));
            becomeTracker("bootstrap");
            return;
        }
        String host = null;
        int port = 0;
        if (config.multicast()) {
            Optional<TrackerDiscovery.Found> found = TrackerDiscovery.discover(
                    InetAddress.getByName(config.mcastGroup()), config.mcastPort(), transport.port(),
                    config.discoveryTimeoutMs(), 3, text -> event(PeerEvent.Kind.INFO, text));
            if (found.isPresent()) {
                host = found.get().host();
                port = found.get().port();
            }
        }
        if (host == null && config.joinHost() != null) {
            if (config.multicast()) {
                event(PeerEvent.Kind.INFO, "no answer to multicast discovery: falling back to --join "
                        + config.joinHost() + ":" + config.joinPort());
            }
            host = config.joinHost();
            port = config.joinPort();
        }
        if (host == null) {
            throw new IOException("no tracker found: " + (config.multicast()
                    ? "nobody answered the multicast discovery" : "multicast discovery is disabled")
                    + " and no --join was given. Start the first peer with --bootstrap, or give --join <host:port>"
                    + " of any running peer (needed when the network blocks multicast).");
        }

        String nonce = HexFormat.of().formatHex(new SecureRandom().generateSeed(6));
        Line register = Line.of(ControlType.REGISTER).with("name", config.name()).with("port", transport.port())
                .with("nonce", nonce);
        Line answer = null;
        for (int hop = 0; hop < 5; hop++) {
            event(PeerEvent.Kind.INFO, "REGISTER with " + host + ":" + port);
            answer = requestWithRetry(host, port, register);
            if (answer.is(ControlType.JOIN_REDIRECT)) {
                String leaderHost = answer.require("host");
                int leaderPort = answer.intValue("port");
                event(PeerEvent.Kind.INFO, host + ":" + port + " is not the tracker: JOIN_REDIRECT to "
                        + answer.get("id") + " at " + leaderHost + ":" + leaderPort);
                host = leaderHost;
                port = leaderPort;
                continue;
            }
            break;
        }
        if (answer == null || !answer.is(ControlType.REGISTER_OK)) {
            throw new IOException("registration failed: "
                    + (answer == null ? "no answer" : answer.get("reason") != null ? answer.get("reason") : answer));
        }
        initIdentity(new PeerInfo(PeerId.of(answer.intValue("id")), config.name(), "localhost", transport.port()));
        applyMemberList(answer);
        event(PeerEvent.Kind.INFO, "registered as " + self.id() + ", tracker is " + membership.get(membership.leader()));
    }

    /** REGISTER is idempotent thanks to its nonce, so it can simply be sent again after a network error. */
    private static Line requestWithRetry(String host, int port, Line request) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return SocketTransport.request(host, port, request, TRACKER_REQUEST_TIMEOUT_MS);
            } catch (IOException e) {
                last = e;
                Thread.sleep(300);
            }
        }
        throw last;
    }

    private void initIdentity(PeerInfo info) {
        self = info;
        transport.start(info.id());
        transport.setHandler(this::onMessage);
        clock = new ProcessClock(info.id(), events::publish);
        locks = new LockManager(transport, clock, membership::ids);
        election = new BullyElection(info.id(), new ElectionActions(), scheduler, config.electionTimeoutMs(),
                config.coordinatorTimeoutMs());
        downloader = new DownloadManager(info.id(), store, this::sendPeerMessage, replies, workers,
                PeerConfig.MAX_PARALLEL_SOURCES, config.chunkTimeoutMs(), config.chunkDelayMs(), this::event);
        membership.add(info);
    }

    /** Members, leader and highest id from a {@code REGISTER_OK}. */
    private void applyMemberList(Line ok) {
        int count = ok.intValue("peers");
        for (int i = 0; i < count; i++) {
            PeerInfo info = PeerInfo.fromFields(ok, "peer." + i + ".");
            if (info.id().equals(self.id())) {
                continue;
            }
            if (membership.add(info)) {
                event(PeerEvent.Kind.MEMBERSHIP, "member " + info);
            }
            if (membership.contains(info.id())) {
                transport.addPeer(info.id(), info.host(), info.port());
            }
        }
        membership.sawId(ok.intValue("maxSeen", 0));
        lastAckMs = System.currentTimeMillis();
        membership.setLeader(PeerId.of(ok.intValue("leader")));
    }

    private void startServices() {
        lastAckMs = System.currentTimeMillis();
        scheduler.scheduleAtFixedRate(this::heartbeatTick, config.heartbeatMs(), config.heartbeatMs(),
                TimeUnit.MILLISECONDS);
        if (config.multicast()) {
            try {
                TrackerDiscovery.Responder r = new TrackerDiscovery.Responder(InetAddress.getByName(config.mcastGroup()),
                        config.mcastPort(), this::trackerIsAnswer, text -> event(PeerEvent.Kind.TRACKER, text));
                responder = r;
                Thread thread = new Thread(r, "discovery-" + transport.port());
                thread.setDaemon(true);
                thread.start();
            } catch (IOException e) {
                event(PeerEvent.Kind.WARNING, "cannot listen for multicast discovery (" + e.getMessage()
                        + "): new peers will need --join");
            }
        }
    }

    private Line trackerIsAnswer() {
        PeerInfo me = self;
        if (tracker == null || me == null || closed) {
            return null;
        }
        return Line.of(ControlType.TRACKER_IS).with("id", me.id().value()).with("name", me.name())
                .with("port", transport.port());
    }

    // ================================================================= heartbeats, failures

    private void heartbeatTick() {
        try {
            if (closed || leaving) {
                return;
            }
            PeerId leader = membership.leader();
            if (leader == null) {
                return;
            }
            if (leader.equals(self.id())) {
                TrackerService t = tracker;
                if (t != null) {
                    t.checkTimeouts();
                }
                return;
            }
            transport.sendControl(leader, Line.of(ControlType.HEARTBEAT));
            long silence = System.currentTimeMillis() - lastAckMs;
            if (silence > config.timeoutMs()) {
                leaderLost(leader, "no HEARTBEAT_ACK for " + silence + " ms");
            }
        } catch (RuntimeException e) {
            event(PeerEvent.Kind.WARNING, "heartbeat task: " + e);
        }
    }

    /** The leader is dead: remove it at once (no tracker can confirm it) and start an election (§3.4, §3.5). */
    private void leaderLost(PeerId lost, String reason) {
        synchronized (leaderLock) {
            if (closed || leaving || !lost.equals(membership.leader())) {
                return;
            }
            event(PeerEvent.Kind.ELECTION, "tracker " + lost + " lost: " + reason);
            membership.setLeader(null);
        }
        removeMember(lost, "tracker lost");
        election.start("tracker " + lost + " lost");
    }

    private void removeMember(PeerId id, String reason) {
        PeerInfo info = membership.remove(id);
        if (info == null) {
            return;
        }
        transport.removePeer(id);
        LockManager l = locks;
        if (l != null) {
            l.memberRemoved(id);
        }
        replies.sourceGone(id);
        event(PeerEvent.Kind.MEMBERSHIP, info + " left (" + reason + ")");
    }

    private void onLinkDown(PeerId peer, String reason) {
        if (closed || leaving || self == null) {
            return;
        }
        if (peer.equals(membership.leader())) {
            leaderLost(peer, reason);
            return;
        }
        if (membership.suspect(peer)) {
            event(PeerEvent.Kind.MEMBERSHIP, peer + " SUSPECTED (" + reason + "): asking the tracker to confirm");
            runInBackground(() -> reportSuspicion(peer));
        }
    }

    private void reportSuspicion(PeerId peer) {
        try {
            Line answer = trackerClient.request(Line.of(ControlType.SUSPECT).with("id", peer.value()));
            if (answer.is(ControlType.PEER_ALIVE)) {
                if (membership.clearSuspicion(peer)) {
                    event(PeerEvent.Kind.MEMBERSHIP, "tracker: " + peer + " is alive (PEER_ALIVE), suspicion cleared;"
                            + " queued messages wait for the reconnection");
                }
            } else if (answer.is(ControlType.PEER_LEFT)) {
                removeMember(peer, "confirmed by the tracker");
            } else {
                event(PeerEvent.Kind.MEMBERSHIP, "tracker will confirm " + peer + " at its heartbeat deadline");
            }
        } catch (TrackerUnavailableException e) {
            event(PeerEvent.Kind.MEMBERSHIP, peer + " stays suspected: " + e.getMessage());
        }
    }

    // ================================================================= control lines

    private void onControl(PeerId from, Line line) {
        if (closed) {
            return;
        }
        ControlType type;
        try {
            type = ControlType.valueOf(line.type());
        } catch (IllegalArgumentException e) {
            return;
        }
        switch (type) {
            case HEARTBEAT -> {
                TrackerService t = tracker;
                if (t != null) {
                    t.onHeartbeat(from);
                }
            }
            case HEARTBEAT_ACK -> {
                if (from.equals(membership.leader())) {
                    lastAckMs = System.currentTimeMillis();
                }
            }
            case PEER_JOINED -> onPeerJoined(PeerInfo.fromFields(line, ""));
            case PEER_LEFT -> onPeerLeft(from, PeerId.of(line.intValue("id")), line.get("reason"));
            case UPDATE -> onUpdate(Manifest.fromFields(line, ""), LineCodec.parseIds(line.get("holders")));
            case ELECTION -> election.onElection(from);
            case ALIVE -> election.onAlive(from);
            case COORDINATOR -> election.onCoordinator(from);
            default -> event(PeerEvent.Kind.NETWORK, "unexpected " + type + " from " + from);
        }
    }

    private void onPeerJoined(PeerInfo info) {
        if (info.id().equals(self.id())) {
            return;
        }
        if (membership.add(info)) {
            transport.addPeer(info.id(), info.host(), info.port());
            event(PeerEvent.Kind.MEMBERSHIP, info + " joined");
        }
    }

    private void onPeerLeft(PeerId from, PeerId id, String reason) {
        if (!from.equals(membership.leader()) && !from.equals(self.id())) {
            return; // only the tracker announces departures
        }
        if (id.equals(self.id())) {
            if (leaving) {
                return; // our own LEAVE, or a heartbeat that crossed it
            }
            event(PeerEvent.Kind.ERROR, "the tracker declared this peer dead (" + reason + "): stopping");
            runInBackground(this::close);
            return;
        }
        if (id.equals(membership.leader())) {
            leaderLost(id, "the tracker left");
        } else {
            removeMember(id, reason == null ? "left" : reason);
        }
    }

    private void onUpdate(Manifest manifest, List<PeerId> holders) {
        synchronized (latestKnown) {
            Manifest known = latestKnown.get(manifest.name());
            if (known == null || manifest.isNewerThan(known)) {
                latestKnown.put(manifest.name(), manifest);
            }
        }
        boolean subscribed;
        synchronized (subscriptions) {
            subscribed = subscriptions.contains(manifest.name());
        }
        if (!subscribed) {
            return; // degraded-mode UPDATEs reach everyone; only subscribers react
        }
        event(PeerEvent.Kind.FILE, "UPDATE: " + manifest + " published by " + manifest.author());
        Manifest local = store.manifest(manifest.name());
        if (local != null && !manifest.isNewerThan(local)) {
            return;
        }
        List<PeerId> sources = holders.isEmpty() ? List.of(manifest.author()) : holders;
        runInBackground(() -> {
            try {
                fetch(manifest, sources);
            } catch (IOException e) {
                event(PeerEvent.Kind.WARNING, "automatic download of " + manifest.name() + " failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** A one-shot request: handled by the hosted tracker, or redirected to the leader. */
    private Line onRequest(Line request, InetAddress remote, InetAddress local) {
        TrackerService t = tracker;
        if (t != null) {
            return t.handle(request, remote.getHostAddress(), local.getHostAddress());
        }
        PeerId leader = membership.leader();
        PeerInfo info = leader == null ? null : membership.get(leader);
        if (info == null) {
            return Line.of(ControlType.ERROR).with("reason", "no tracker right now (election in progress), retry");
        }
        return Line.of(ControlType.JOIN_REDIRECT).withAll(info.toFields(""));
    }

    // ================================================================= tracker role and election

    /** Lines the hosted tracker sends: to other members over links, to this peer itself in order, locally. */
    private void trackerOutbox(PeerId to, Line line) {
        PeerId me = self.id();
        if (to.equals(me)) {
            try {
                localDelivery.execute(() -> onControl(me, line.with("from", me.value())));
            } catch (RejectedExecutionException e) {
                // closing
            }
        } else {
            transport.sendControl(to, line);
        }
    }

    private void becomeTracker(String reason) {
        TrackerService t;
        PeerId previous;
        synchronized (leaderLock) {
            if (closed || tracker != null) {
                return;
            }
            previous = membership.leader();
            List<PeerInfo> others = membership.all().stream().filter(p -> !p.id().equals(self.id())
                    && !p.id().equals(previous)).toList();
            t = new TrackerService(self, others, membership.maxIdSeen(), config.heartbeatMs(), config.timeoutMs(),
                    this::trackerOutbox, text -> event(PeerEvent.Kind.TRACKER, text), System::currentTimeMillis);
            tracker = t;
            membership.setLeader(self.id());
        }
        if (previous != null && !previous.equals(self.id())) {
            removeMember(previous, "replaced by the new tracker");
        }
        t.handle(registerLine(), self.host(), self.host()); // own files and subscriptions
        event(PeerEvent.Kind.TRACKER, reason.equals("bootstrap") ? "I am the tracker (bootstrap)"
                : "I am the new tracker (" + reason + ")");
        for (PeerId member : membership.ids()) {
            if (!member.equals(self.id())) {
                transport.sendControl(member, Line.of(ControlType.COORDINATOR).with("name", config.name()));
            }
        }
    }

    private void acceptLeader(PeerId leader) {
        PeerId previous;
        synchronized (leaderLock) {
            if (closed) {
                return;
            }
            if (!membership.contains(leader)) {
                event(PeerEvent.Kind.WARNING, "COORDINATOR from " + leader + ", which is not a member: ignored");
                return;
            }
            TrackerService t = tracker;
            if (t != null) {
                t.stop();
                tracker = null;
                event(PeerEvent.Kind.TRACKER, "stepping down: " + leader + " has a higher PeerId");
            }
            previous = membership.leader();
            membership.setLeader(leader);
            lastAckMs = System.currentTimeMillis();
        }
        if (previous != null && !previous.equals(self.id()) && !previous.equals(leader)) {
            removeMember(previous, "replaced by the new tracker");
        }
        event(PeerEvent.Kind.ELECTION, "new tracker: " + membership.get(leader));
        reregister();
    }

    /** After an election: re-register with the existing PeerId, files and subscriptions (§3.5). */
    private void reregister() {
        try {
            Line ok = trackerClient.request(registerLine());
            if (!ok.is(ControlType.REGISTER_OK)) {
                event(PeerEvent.Kind.WARNING, "re-registration refused: " + ok.get("reason"));
                return;
            }
            applyMemberList(ok);
            event(PeerEvent.Kind.TRACKER, "re-registered with the new tracker " + membership.leader());
            for (PeerId peer : membership.suspected()) {
                reportSuspicion(peer);
            }
        } catch (TrackerUnavailableException e) {
            event(PeerEvent.Kind.WARNING, "re-registration failed: " + e.getMessage());
        }
    }

    /** {@code REGISTER} with the existing id, the highest id seen, held manifests and subscriptions. */
    private Line registerLine() {
        Line line = Line.of(ControlType.REGISTER).with("name", config.name()).with("port", transport.port())
                .with("id", self.id().value()).with("maxSeen", membership.maxIdSeen());
        List<Manifest> held = new ArrayList<>(store.all().values());
        line = line.with("files", held.size());
        for (int i = 0; i < held.size(); i++) {
            line = line.withAll(held.get(i).toFields("file." + i + "."));
        }
        List<String> subs;
        synchronized (subscriptions) {
            subs = new ArrayList<>(subscriptions);
        }
        line = line.with("subs", subs.size());
        for (int i = 0; i < subs.size(); i++) {
            line = line.with("sub." + i, subs.get(i));
        }
        return line;
    }

    private final class ElectionActions implements BullyElection.Actions {
        @Override
        public Collection<PeerId> members() {
            return membership.ids();
        }

        @Override
        public void send(PeerId to, Line line) {
            transport.sendControl(to, line);
        }

        @Override
        public boolean isLeader() {
            return tracker != null;
        }

        @Override
        public void becomeLeader() {
            becomeTracker("won the election");
        }

        @Override
        public void acceptLeader(PeerId leader) {
            Peer.this.acceptLeader(leader);
        }

        @Override
        public void event(String text) {
            Peer.this.event(PeerEvent.Kind.ELECTION, text);
        }
    }

    // ================================================================= peer messages

    private void onMessage(Message message) {
        if (closed) {
            return;
        }
        String file = message.resource();
        String version = message.payload().getOrDefault("ver", "");
        switch (message.type()) {
            case REQUEST, REPLY -> locks.onMessage(message);
            case GET_BITFIELD -> {
                clock.receive(message, EventMark.NONE, null);
                sendPeerMessage(message.from(), MessageType.BITFIELD, file,
                        Map.of("ver", version, "bits", store.bitfield(file, version)));
            }
            case BITFIELD -> {
                clock.receive(message, EventMark.NONE, null);
                replies.deliver(new Replies.Key(MessageType.BITFIELD, file, version, -1, message.from()), message);
            }
            case GET_CHUNK -> {
                clock.receive(message, EventMark.NONE, null);
                String index = message.payload().getOrDefault("index", "-1");
                Map<String, String> payload = new TreeMap<>(Map.of("ver", version, "index", index));
                try {
                    byte[] data = store.readChunk(file, version, Integer.parseInt(index));
                    if (data == null) {
                        payload.put("error", "version " + version + " of " + file + " not held");
                    } else {
                        payload.put("data", LineCodec.encodeBytes(data));
                    }
                } catch (IOException | RuntimeException e) {
                    payload.put("error", String.valueOf(e.getMessage()));
                }
                sendPeerMessage(message.from(), MessageType.CHUNK, file, payload);
            }
            case CHUNK -> {
                clock.receive(message, EventMark.NONE, null);
                int index = Integer.parseInt(message.payload().getOrDefault("index", "-1"));
                replies.deliver(new Replies.Key(MessageType.CHUNK, file, version, index, message.from()), message);
            }
            default -> clock.receive(message, EventMark.NONE, null); // PING, HAVE
        }
    }

    /** One send event (clocks), then hand the message to the transport. */
    private void sendPeerMessage(PeerId to, MessageType type, String file, Map<String, String> payload) {
        EventRecord sent = clock.send(type, file, List.of(to), payload, EventMark.NONE, null);
        transport.send(to, sent.message());
    }

    // ================================================================= commands

    /** Debug {@code ping}: one PING message, to see the clock updates on both sides. */
    public void ping(PeerId to) {
        if (!membership.contains(to) || to.equals(self.id())) {
            throw new IllegalArgumentException(to + " is not another member");
        }
        sendPeerMessage(to, MessageType.PING, null, Map.of());
    }

    /** One catalog entry, as listed by the tracker. */
    public record FileEntry(Manifest manifest, List<PeerId> holders, List<PeerId> subscribers) {
    }

    public List<FileEntry> files() throws TrackerUnavailableException {
        Line answer = trackerClient.request(Line.of(ControlType.LIST_FILES));
        if (!answer.is(ControlType.FILES)) {
            throw new TrackerUnavailableException("tracker answered " + answer);
        }
        List<FileEntry> result = new ArrayList<>();
        int count = answer.intValue("files");
        for (int i = 0; i < count; i++) {
            String prefix = "file." + i + ".";
            result.add(new FileEntry(Manifest.fromFields(answer, prefix), LineCodec.parseIds(answer.get(prefix + "holders")),
                    LineCodec.parseIds(answer.get(prefix + "subscribers"))));
        }
        return result;
    }

    /** Adds a local file to the shared catalog. */
    public Manifest share(Path path) throws IOException, TrackerUnavailableException {
        Manifest manifest = store.addLocal(path, config.chunkSize(), self.id());
        Line answer = trackerClient.request(Line.of(ControlType.SHARE).withAll(manifest.toFields("")));
        if (answer.is(ControlType.ERROR)) {
            throw new IOException("tracker refused: " + answer.get("reason"));
        }
        event(PeerEvent.Kind.FILE, "shared " + manifest + " (" + manifest.chunkCount() + " chunks)");
        return manifest;
    }

    /** Downloads the latest version of a file (from every holder in parallel). */
    public Manifest get(String name) throws IOException, TrackerUnavailableException, InterruptedException {
        Line answer = trackerClient.request(Line.of(ControlType.WHO_HAS).with("name", name));
        if (!answer.is(ControlType.HOLDERS)) {
            throw new IOException(String.valueOf(answer.get("reason")));
        }
        Manifest latest = Manifest.fromFields(answer, "");
        Manifest local = store.manifest(name);
        if (local != null && local.versionText().equals(latest.versionText()) && local.hashes().equals(latest.hashes())) {
            event(PeerEvent.Kind.DOWNLOAD, name + " is already up to date (" + local + ")");
            return local;
        }
        return fetch(latest, LineCodec.parseIds(answer.get("holders")));
    }

    /**
     * Downloads a version, retrying once with fresh holders, then tells the tracker we hold it. If the same file
     * is already being downloaded (an automatic download after an UPDATE and a sync before editing can overlap),
     * waits for that download first ({@code wait}/{@code notifyAll}) and skips the work if it brought the version.
     */
    private Manifest fetch(Manifest target, List<PeerId> holders) throws IOException, InterruptedException {
        synchronized (downloading) {
            while (downloading.contains(target.name())) {
                downloading.wait();
            }
            Manifest local = store.manifest(target.name());
            if (local != null && !target.isNewerThan(local)) {
                return local; // the other download already brought this version (or a newer one)
            }
            downloading.add(target.name());
        }
        try {
            DownloadManager.Result result;
            try {
                result = downloader.download(target, holders);
            } catch (IOException first) {
                event(PeerEvent.Kind.DOWNLOAD, first.getMessage() + ": asking the tracker for holders again");
                List<PeerId> fresh = holders;
                try {
                    Line answer = trackerClient.request(Line.of(ControlType.WHO_HAS).with("name", target.name()));
                    if (answer.is(ControlType.HOLDERS) && Manifest.fromFields(answer, "").versionText()
                            .equals(target.versionText())) {
                        fresh = LineCodec.parseIds(answer.get("holders"));
                    }
                } catch (TrackerUnavailableException e) {
                    // retry with the same holders
                }
                result = downloader.download(target, fresh);
            }
            event(PeerEvent.Kind.DOWNLOAD, "download of " + target + " complete and verified; chunks by source: "
                    + result.chunksBySource() + (result.reused() > 0 ? ", reused locally: " + result.reused() : ""));
            try {
                trackerClient.request(Line.of(ControlType.SHARE).withAll(target.toFields("")));
            } catch (TrackerUnavailableException e) {
                // the tracker learns it at re-registration
            }
            return target;
        } finally {
            synchronized (downloading) {
                downloading.remove(target.name());
                downloading.notifyAll();
            }
        }
    }

    public void subscribe(String name) {
        Manifest.requireValidName(name);
        synchronized (subscriptions) {
            subscriptions.add(name);
        }
        notifyTracker(Line.of(ControlType.SUBSCRIBE).with("name", name));
        event(PeerEvent.Kind.FILE, "subscribed to " + name);
    }

    public void unsubscribe(String name) {
        synchronized (subscriptions) {
            subscriptions.remove(name);
        }
        notifyTracker(Line.of(ControlType.UNSUBSCRIBE).with("name", name));
        event(PeerEvent.Kind.FILE, "unsubscribed from " + name);
    }

    private void notifyTracker(Line request) {
        try {
            trackerClient.request(request);
        } catch (TrackerUnavailableException e) {
            event(PeerEvent.Kind.WARNING, e.getMessage() + " (kept locally, sent at re-registration)");
        }
    }

    /**
     * {@code lock}: Ricart–Agrawala for this file (blocks until every REPLY arrived), then syncs the local copy
     * with the latest version before any edit (§5.5).
     */
    public void lock(String name) throws InterruptedException {
        Manifest.requireValidName(name);
        event(PeerEvent.Kind.LOCK, "requesting the lock on " + name + " ...");
        locks.lock(name);
        event(PeerEvent.Kind.LOCK, "lock on " + name + " granted");
        try {
            syncBeforeEdit(name);
        } catch (IOException e) {
            event(PeerEvent.Kind.WARNING, "could not sync " + name + " before editing: " + e.getMessage());
        }
    }

    private void syncBeforeEdit(String name) throws IOException, InterruptedException {
        Manifest latest = null;
        List<PeerId> holders = List.of();
        try {
            Line answer = trackerClient.request(Line.of(ControlType.WHO_HAS).with("name", name));
            if (answer.is(ControlType.HOLDERS)) {
                latest = Manifest.fromFields(answer, "");
                holders = LineCodec.parseIds(answer.get("holders"));
            }
        } catch (TrackerUnavailableException e) {
            synchronized (latestKnown) {
                latest = latestKnown.get(name);
            }
            if (latest != null) {
                holders = List.of(latest.author());
            }
            event(PeerEvent.Kind.FILE, e.getMessage() + ": syncing with the latest version seen ("
                    + (latest == null ? "none" : latest) + ")");
        }
        Manifest local = store.manifest(name);
        if (latest == null) {
            event(PeerEvent.Kind.FILE, name + " is not in the catalog yet: it will be created on release");
        } else if (local == null || latest.isNewerThan(local)) {
            event(PeerEvent.Kind.FILE, "local copy of " + name + " is " + (local == null ? "missing" : "older (" + local + ")")
                    + ": downloading " + latest + " before editing");
            fetch(latest, holders);
        } else {
            event(PeerEvent.Kind.FILE, "local copy of " + name + " is up to date (" + local + ")");
        }
    }

    /** {@code edit}: appends a line to the working copy. Requires the lock. */
    public void edit(String name, String text) throws IOException {
        if (!locks.holds(name)) {
            throw new IllegalStateException("lock " + name + " first");
        }
        store.appendEdit(name, text);
        event(PeerEvent.Kind.FILE, "appended to " + name + " (published when you release the lock)");
    }

    /**
     * {@code release}: publishes the new version (version vector with the own entry incremented, PUBLISH to the
     * tracker or UPDATE to every known peer during an election gap), then releases the lock (deferred REPLYs).
     *
     * @return the published manifest, or {@code null} if nothing was edited
     */
    public Manifest release(String name) throws IOException {
        if (!locks.holds(name)) {
            throw new IllegalStateException("you do not hold the lock on " + name);
        }
        Manifest published = null;
        try {
            if (store.hasEdits(name)) {
                Manifest base = store.manifest(name);
                published = store.commitEdits(name, Manifest.nextVersion(base == null ? Map.of() : base.version(),
                        self.id()), self.id(), config.chunkSize());
                publish(published);
            }
        } finally {
            locks.release(name);
            event(PeerEvent.Kind.LOCK, "lock on " + name + " released");
        }
        return published;
    }

    private void publish(Manifest manifest) {
        try {
            Line answer = trackerClient.request(Line.of(ControlType.PUBLISH).withAll(manifest.toFields("")));
            if (answer.is(ControlType.ERROR)) {
                event(PeerEvent.Kind.WARNING, "tracker refused the new version: " + answer.get("reason"));
            } else {
                event(PeerEvent.Kind.FILE, "published " + manifest);
            }
        } catch (TrackerUnavailableException e) {
            event(PeerEvent.Kind.FILE, e.getMessage() + ": sending UPDATE " + manifest
                    + " directly to every known peer (degraded mode)");
            Line update = Line.of(ControlType.UPDATE).withAll(manifest.toFields(""))
                    .with("holders", String.valueOf(self.id().value()));
            for (PeerId member : membership.ids()) {
                if (!member.equals(self.id())) {
                    transport.sendControl(member, update);
                }
            }
        }
    }

    /** {@code quit}: clean {@code LEAVE}, then stop. */
    public void quit() {
        if (self != null && !closed) {
            leaving = true;
            try {
                trackerClient.request(Line.of(ControlType.LEAVE));
            } catch (TrackerUnavailableException e) {
                // leaving anyway: the others will time us out
            }
            try {
                Thread.sleep(100); // let our last lines (PEER_LEFT if we were the tracker) go out
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        close();
    }

    /** Stops every thread and closes every socket, without {@code LEAVE} (also used to simulate a crash). */
    @Override
    public void close() {
        synchronized (leaderLock) {
            if (closed) {
                return;
            }
            closed = true;
            TrackerService t = tracker;
            if (t != null) {
                t.stop();
            }
        }
        TrackerDiscovery.Responder r = responder;
        if (r != null) {
            r.close();
        }
        scheduler.shutdownNow();
        workers.shutdownNow();
        localDelivery.shutdownNow();
        transport.close();
        try {
            scheduler.awaitTermination(2, TimeUnit.SECONDS);
            workers.awaitTermination(2, TimeUnit.SECONDS);
            localDelivery.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ================================================================= state

    public PeerInfo self() {
        return self;
    }

    public PeerConfig config() {
        return config;
    }

    public int port() {
        return transport.port();
    }

    /** Clock events (sends, receives, locks) of this peer. */
    public EventBus events() {
        return events;
    }

    public List<PeerInfo> peers() {
        return membership.all();
    }

    public Set<PeerId> memberIds() {
        return membership.ids();
    }

    public PeerId leader() {
        return membership.leader();
    }

    public boolean isTracker() {
        return tracker != null;
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean electionRunning() {
        BullyElection e = election;
        return e != null && e.running();
    }

    public Set<PeerId> suspected() {
        return membership.suspected();
    }

    public Manifest localManifest(String name) {
        return store.manifest(name);
    }

    public Path fileOf(String name) {
        return store.path(name);
    }

    /** What the user sees: the working copy while there are unpublished edits, else the local file. */
    public Path currentCopy(String name) {
        return store.currentCopy(name);
    }

    /** True if {@code name} was edited and the edits are not published yet. */
    public boolean hasUnpublishedEdits(String name) {
        return store.hasEdits(name);
    }

    public boolean holdsLock(String name) {
        return locks.holds(name);
    }

    public Map<String, String> lockStates() {
        return locks.states();
    }

    public Set<String> subscriptions() {
        synchronized (subscriptions) {
            return Set.copyOf(subscriptions);
        }
    }

    /** Running downloads and the last finished one of each file (GUI progress bars). */
    public List<DownloadProgress> downloads() {
        return downloader.progress();
    }

    /** Highest number of sources that downloaded at the same time (semaphore check). */
    public int maxActiveSources() {
        return downloader.maxActiveSources();
    }

    /** {@code Lamport H=(2,15)  vector {1:3, 2:15}}. */
    public String clockText() {
        ProcessClock c = clock;
        return "Lamport H=(" + self.id().value() + "," + c.lamportTime() + ")  vector V=" + VectorClock.format(c.vectorTime());
    }

    /** Test hook: forget who the tracker is, as during an election gap (heartbeats stop being sent). */
    void forgetTrackerForTest() {
        membership.setLeader(null);
    }

    /** The hosted tracker (tests). */
    TrackerService trackerService() {
        return tracker;
    }

    // ================================================================= helpers

    private void event(PeerEvent.Kind kind, String text) {
        event(new PeerEvent(kind, text));
    }

    private void event(PeerEvent event) {
        try {
            listener.onPeerEvent(event);
        } catch (RuntimeException e) {
            // a broken listener must not break the peer
        }
    }

    private void runInBackground(Runnable task) {
        try {
            workers.execute(task);
        } catch (RejectedExecutionException e) {
            // closing
        }
    }

    /** Transport callbacks, forwarded to the peer. */
    private final class TransportCallbacks implements SocketTransport.Listener {
        @Override
        public void onControl(PeerId from, Line line) {
            try {
                Peer.this.onControl(from, line);
            } catch (LineFormatException | IllegalArgumentException e) {
                event(PeerEvent.Kind.NETWORK, "bad " + line.type() + " from " + from + ": " + e.getMessage());
            }
        }

        @Override
        public Line onRequest(Line request, InetAddress remote, InetAddress local) {
            return Peer.this.onRequest(request, remote, local);
        }

        @Override
        public void onLinkDown(PeerId peer, String reason) {
            Peer.this.onLinkDown(peer, reason);
        }

        @Override
        public void onLinkUp(PeerId peer) {
            if (membership.clearSuspicion(peer)) {
                event(PeerEvent.Kind.MEMBERSHIP, peer + " reachable again: no longer suspected, queued messages sent");
            }
        }

        @Override
        public void onDropped(String reason) {
            event(PeerEvent.Kind.NETWORK, "dropped: " + reason);
        }
    }
}
