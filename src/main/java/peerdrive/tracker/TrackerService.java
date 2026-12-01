package peerdrive.tracker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import peerdrive.clock.Ordering;
import peerdrive.common.ControlType;
import peerdrive.common.Manifest;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.transport.Line;
import peerdrive.transport.LineCodec;
import peerdrive.transport.LineFormatException;

/**
 * The tracker role (PROJECT_PLAN.md §5.1), hosted by the current leader peer: a directory of who is online,
 * which files exist (latest manifest and holders) and who wants to be notified. It never takes part in
 * locking and never relays file data.
 *
 * <ul>
 *   <li><b>Membership:</b> {@code REGISTER} assigns a new PeerId (strictly increasing, never reused) or accepts
 *       the existing one on re-registration, and broadcasts {@code PEER_JOINED}. A repeated {@code REGISTER}
 *       with the same nonce gets the same PeerId back. {@code HEARTBEAT} is answered with
 *       {@code HEARTBEAT_ACK}; no heartbeat for {@code timeoutMs}, or {@code LEAVE}, means
 *       {@code PEER_LEFT}.</li>
 *   <li><b>Suspicion (§3.4):</b> {@code SUSPECT(id)} is answered {@code PEER_ALIVE} when the peer heartbeated
 *       recently; otherwise the heartbeat timeout decides.</li>
 *   <li><b>Catalog and pub/sub:</b> {@code SHARE}, {@code PUBLISH} (sends {@code UPDATE} to subscribers),
 *       {@code SUBSCRIBE}, {@code UNSUBSCRIBE}, {@code LIST_FILES}, {@code WHO_HAS}.</li>
 * </ul>
 *
 * <p>Requests arrive as one-shot lines ({@link #handle}); heartbeats over links ({@link #onHeartbeat}). All
 * state is guarded by this object's monitor. Outgoing lines go through the {@link Outbox}, which never
 * blocks, so it is called while holding the monitor.
 *
 * <p>After an election the new leader creates a new instance from its own member list
 * ({@code knownMembers}); members that do not re-register or heartbeat within {@code timeoutMs} are announced
 * as {@code PEER_LEFT}. The catalog and subscriptions are rebuilt from the re-registrations.
 */
public final class TrackerService {

    /** Sends a control line to a member (to the leader itself too). Must never block. */
    @FunctionalInterface
    public interface Outbox {
        void send(PeerId to, Line line);
    }

    /** Receives a short description of what the tracker does, for the logs. */
    @FunctionalInterface
    public interface Log {
        void log(String text);
    }

    private static final class Entry {
        Manifest manifest;
        final Set<PeerId> holders = new TreeSet<>();

        Entry(Manifest manifest) {
            this.manifest = manifest;
        }
    }

    private final PeerInfo self;
    private final Outbox outbox;
    private final Log log;
    private final long timeoutMs;
    private final long aliveWindowMs;
    private final LongSupplier clock;

    // Guarded by this.
    private final Map<PeerId, PeerInfo> members = new TreeMap<>();
    private final Map<PeerId, Long> lastSeen = new HashMap<>();
    private final Map<String, PeerId> nonces = new HashMap<>();
    private final Map<String, Entry> catalog = new TreeMap<>();
    private final Map<String, Set<PeerId>> subscriptions = new TreeMap<>();
    private int nextId;
    private boolean stopped;

    /**
     * @param self          the leader hosting this tracker
     * @param knownMembers  members known when the role starts (empty on bootstrap)
     * @param maxIdSeen     highest PeerId ever seen, so IDs continue above it and are never reused
     * @param heartbeatMs   heartbeat period of the peers
     * @param timeoutMs     a member silent for longer is dead
     * @param clock         current time in ms ({@code System::currentTimeMillis}; a fake one in tests)
     */
    public TrackerService(PeerInfo self, Collection<PeerInfo> knownMembers, int maxIdSeen, long heartbeatMs,
            long timeoutMs, Outbox outbox, Log log, LongSupplier clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.log = Objects.requireNonNull(log, "log");
        this.timeoutMs = timeoutMs;
        this.aliveWindowMs = Math.min(timeoutMs, 2 * heartbeatMs);
        this.clock = Objects.requireNonNull(clock, "clock");
        long now = clock.getAsLong();
        int max = Math.max(maxIdSeen, self.id().value());
        for (PeerInfo member : knownMembers) {
            members.put(member.id(), member);
            lastSeen.put(member.id(), now);
            max = Math.max(max, member.id().value());
        }
        members.put(self.id(), self);
        lastSeen.put(self.id(), now);
        this.nextId = max + 1;
    }

    // ---------------------------------------------------------------- requests

    /**
     * Handles a one-shot request and returns the answer.
     *
     * @param remoteHost address the request came from (the requester's host)
     * @param localHost  address the request arrived on (the leader's host as seen by the requester)
     */
    public synchronized Line handle(Line request, String remoteHost, String localHost) {
        if (stopped) {
            return error("this peer is no longer the tracker");
        }
        try {
            ControlType type = ControlType.valueOf(request.type());
            if (type == ControlType.REGISTER) {
                return register(request, remoteHost, localHost);
            }
            PeerId from = PeerId.of(request.intValue("from"));
            if (!members.containsKey(from)) {
                return Line.of(ControlType.PEER_LEFT).with("id", from.value()).with("reason", "not a member");
            }
            lastSeen.put(from, clock.getAsLong()); // any request proves the peer is alive
            return switch (type) {
                case LEAVE -> {
                    remove(from, "leave");
                    yield Line.of(ControlType.OK);
                }
                case SUSPECT -> suspect(from, PeerId.of(request.intValue("id")));
                case SHARE -> share(from, Manifest.fromFields(request, ""));
                case PUBLISH -> publish(from, Manifest.fromFields(request, ""));
                case SUBSCRIBE -> {
                    subscriptions.computeIfAbsent(Manifest.requireValidName(request.require("name")),
                            name -> new TreeSet<>()).add(from);
                    yield Line.of(ControlType.OK);
                }
                case UNSUBSCRIBE -> {
                    Set<PeerId> subscribers = subscriptions.get(request.require("name"));
                    if (subscribers != null) {
                        subscribers.remove(from);
                    }
                    yield Line.of(ControlType.OK);
                }
                case LIST_FILES -> files();
                case WHO_HAS -> holders(request.require("name"));
                default -> error("unexpected request " + type);
            };
        } catch (LineFormatException | IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    private Line register(Line request, String remoteHost, String localHost) {
        String name = request.require("name");
        int port = request.intValue("port");
        PeerId id;
        boolean announce;
        if (request.has("id")) { // re-registration after an election: keep the existing PeerId
            id = PeerId.of(request.intValue("id"));
            announce = !members.containsKey(id);
            nextId = Math.max(nextId, id.value() + 1);
        } else {
            String nonce = request.require("nonce");
            PeerId known = nonces.get(nonce);
            if (known != null && members.containsKey(known)) { // the same REGISTER received twice
                id = known;
                announce = false;
            } else {
                id = PeerId.of(nextId++);
                nonces.put(nonce, id);
                announce = true;
            }
        }
        if (request.has("maxSeen")) {
            nextId = Math.max(nextId, request.intValue("maxSeen") + 1);
        }
        PeerInfo info = new PeerInfo(id, name, id.equals(self.id()) ? self.host() : remoteHost, port);
        members.put(id, info);
        lastSeen.put(id, clock.getAsLong());
        if (announce) {
            log.log("tracker: " + info + " joined");
            broadcast(Line.of(ControlType.PEER_JOINED).withAll(info.toFields("")), id);
        }
        int files = request.intValue("files", 0);
        for (int i = 0; i < files; i++) {
            share(id, Manifest.fromFields(request, "file." + i + "."));
        }
        int subs = request.intValue("subs", 0);
        for (int i = 0; i < subs; i++) {
            subscriptions.computeIfAbsent(request.require("sub." + i), n -> new TreeSet<>()).add(id);
        }

        Line answer = Line.of(ControlType.REGISTER_OK).with("id", id.value()).with("leader", self.id().value())
                .with("maxSeen", nextId - 1).with("peers", members.size());
        int i = 0;
        for (PeerInfo member : members.values()) {
            PeerInfo shown = member.id().equals(self.id()) && localHost != null ? member.withHost(localHost) : member;
            answer = answer.withAll(shown.toFields("peer." + i++ + "."));
        }
        return answer;
    }

    private Line suspect(PeerId from, PeerId suspected) {
        if (!members.containsKey(suspected)) {
            return Line.of(ControlType.PEER_LEFT).with("id", suspected.value()).with("reason", "not a member");
        }
        long silentFor = clock.getAsLong() - lastSeen.get(suspected);
        if (suspected.equals(self.id()) || silentFor <= aliveWindowMs) {
            log.log("tracker: " + from + " suspects " + suspected + ", but it heartbeated " + silentFor + " ms ago: alive");
            return Line.of(ControlType.PEER_ALIVE).with("id", suspected.value());
        }
        log.log("tracker: " + from + " suspects " + suspected + " (silent for " + silentFor
                + " ms); waiting for its heartbeat deadline");
        return Line.of(ControlType.OK).with("status", "pending");
    }

    private Line share(PeerId from, Manifest manifest) {
        Entry entry = catalog.get(manifest.name());
        if (entry == null) {
            entry = new Entry(manifest);
            entry.holders.add(from);
            catalog.put(manifest.name(), entry);
            log.log("tracker: " + from + " shares " + manifest);
            return Line.of(ControlType.OK);
        }
        Ordering order = manifest.compareVersion(entry.manifest);
        if (order == Ordering.EQUAL && manifest.hashes().equals(entry.manifest.hashes())) {
            entry.holders.add(from);
            return Line.of(ControlType.OK);
        }
        if (order == Ordering.AFTER) {
            entry.manifest = manifest;
            entry.holders.clear();
            entry.holders.add(from);
            return Line.of(ControlType.OK);
        }
        if (order == Ordering.BEFORE) {
            return Line.of(ControlType.OK).with("status", "stale");
        }
        return error("a different file named " + manifest.name() + " already exists");
    }

    private Line publish(PeerId from, Manifest manifest) {
        Entry entry = catalog.get(manifest.name());
        if (entry == null) {
            entry = new Entry(manifest);
            catalog.put(manifest.name(), entry);
        } else {
            Ordering order = manifest.compareVersion(entry.manifest);
            if (order == Ordering.CONCURRENT) {
                log.log("tracker: WARNING concurrent versions of " + manifest.name() + ": " + manifest
                        + " vs " + entry.manifest + " (should not happen with the lock)");
            } else if (order != Ordering.AFTER) {
                return error(manifest + " is not newer than " + entry.manifest);
            }
            entry.manifest = manifest;
        }
        entry.holders.clear();
        entry.holders.add(from);
        Set<PeerId> subscribers = subscriptions.getOrDefault(manifest.name(), Set.of());
        log.log("tracker: " + from + " published " + manifest + ", notifying " + subscribers);
        Line update = Line.of(ControlType.UPDATE).withAll(manifest.toFields(""))
                .with("holders", LineCodec.formatIds(entry.holders));
        for (PeerId subscriber : subscribers) {
            if (!subscriber.equals(from) && members.containsKey(subscriber)) {
                outbox.send(subscriber, update);
            }
        }
        return Line.of(ControlType.OK);
    }

    private Line files() {
        Line answer = Line.of(ControlType.FILES).with("files", catalog.size());
        int i = 0;
        for (Entry entry : catalog.values()) {
            String prefix = "file." + i++ + ".";
            answer = answer.withAll(entry.manifest.toFields(prefix))
                    .with(prefix + "holders", LineCodec.formatIds(entry.holders))
                    .with(prefix + "subscribers", LineCodec.formatIds(
                            subscriptions.getOrDefault(entry.manifest.name(), Set.of())));
        }
        return answer;
    }

    private Line holders(String name) {
        Entry entry = catalog.get(name);
        if (entry == null) {
            return error("unknown file " + name);
        }
        return Line.of(ControlType.HOLDERS).withAll(entry.manifest.toFields(""))
                .with("holders", LineCodec.formatIds(entry.holders));
    }

    // ---------------------------------------------------------------- heartbeats

    /** A heartbeat from a member: refresh its deadline and answer {@code HEARTBEAT_ACK}. */
    public synchronized void onHeartbeat(PeerId from) {
        if (stopped) {
            return;
        }
        if (members.containsKey(from)) {
            lastSeen.put(from, clock.getAsLong());
            outbox.send(from, Line.of(ControlType.HEARTBEAT_ACK));
        } else {
            // It was declared dead (or never registered here): tell it, it must stop (crash-stop model).
            outbox.send(from, Line.of(ControlType.PEER_LEFT).with("id", from.value()).with("reason", "not a member"));
        }
    }

    /** Announces every member whose heartbeat deadline has passed as {@code PEER_LEFT}. */
    public synchronized void checkTimeouts() {
        if (stopped) {
            return;
        }
        long now = clock.getAsLong();
        List<PeerId> dead = new ArrayList<>();
        lastSeen.forEach((id, seen) -> {
            if (!id.equals(self.id()) && now - seen > timeoutMs) {
                dead.add(id);
            }
        });
        dead.forEach(id -> remove(id, "timeout"));
    }

    private void remove(PeerId id, String reason) {
        PeerInfo info = members.remove(id);
        lastSeen.remove(id);
        if (info == null) {
            return;
        }
        catalog.values().forEach(entry -> entry.holders.remove(id));
        subscriptions.values().forEach(subscribers -> subscribers.remove(id));
        log.log("tracker: " + info + " left (" + reason + ")");
        broadcast(Line.of(ControlType.PEER_LEFT).with("id", id.value()).with("reason", reason), null);
    }

    private void broadcast(Line line, PeerId except) {
        for (PeerId member : members.keySet()) {
            if (!member.equals(except)) {
                outbox.send(member, line);
            }
        }
    }

    private static Line error(String reason) {
        return Line.of(ControlType.ERROR).with("reason", String.valueOf(reason));
    }

    // ---------------------------------------------------------------- state

    /** Stops the role (stepping down or quitting): later requests are refused. */
    public synchronized void stop() {
        stopped = true;
    }

    public synchronized boolean stopped() {
        return stopped;
    }

    public synchronized List<PeerInfo> members() {
        return List.copyOf(members.values());
    }

    /** Next PeerId that would be assigned. */
    public synchronized int nextId() {
        return nextId;
    }

    /** Latest manifest of a file, or {@code null}. */
    public synchronized Manifest manifest(String name) {
        Entry entry = catalog.get(name);
        return entry == null ? null : entry.manifest;
    }

    public synchronized Set<PeerId> holderIds(String name) {
        Entry entry = catalog.get(name);
        return entry == null ? Set.of() : Set.copyOf(entry.holders);
    }

    public synchronized Set<PeerId> subscribers(String name) {
        return Set.copyOf(subscriptions.getOrDefault(name, Set.of()));
    }
}
