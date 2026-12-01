package peerdrive.peer;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Supplier;
import peerdrive.common.ControlType;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.tracker.TrackerService;
import peerdrive.transport.Line;
import peerdrive.transport.SocketTransport;

/**
 * The only way a peer talks to the tracker (PROJECT_PLAN.md §2.2). It always uses the <b>current</b> leader
 * from the {@link Membership}, which the election updates, so the rest of the peer never cares which peer is
 * the tracker.
 *
 * <p>Requests are one-shot TCP exchanges (classic client/server): connect to the leader, send one line, read
 * the answer. When this peer is the leader itself, the request goes straight to its {@link TrackerService}.
 */
final class TrackerClient {

    private final Membership membership;
    private final Supplier<PeerId> self;
    private final Supplier<TrackerService> localTracker;
    private final int timeoutMs;

    TrackerClient(Membership membership, Supplier<PeerId> self, Supplier<TrackerService> localTracker, int timeoutMs) {
        this.membership = Objects.requireNonNull(membership, "membership");
        this.self = self;
        this.localTracker = localTracker;
        this.timeoutMs = timeoutMs;
    }

    /**
     * Sends a request to the current tracker and returns its answer ({@code from} is added, except to
     * {@code REGISTER}).
     *
     * @throws TrackerUnavailableException during an election, or if the leader cannot be reached
     */
    Line request(Line request) throws TrackerUnavailableException {
        PeerId me = self.get();
        PeerId leader = membership.leader();
        if (leader == null) {
            throw new TrackerUnavailableException("no tracker right now (election in progress)");
        }
        Line line = request.is(ControlType.REGISTER) ? request : request.with("from", me.value());
        if (leader.equals(me)) {
            TrackerService tracker = localTracker.get();
            if (tracker == null) {
                throw new TrackerUnavailableException("this peer is becoming the tracker, try again");
            }
            PeerInfo info = membership.get(me);
            String host = info == null ? "localhost" : info.host();
            return tracker.handle(line, host, host);
        }
        PeerInfo info = membership.get(leader);
        if (info == null) {
            throw new TrackerUnavailableException("tracker " + leader + " has no known address");
        }
        try {
            return SocketTransport.request(info.host(), info.port(), line, timeoutMs);
        } catch (IOException e) {
            throw new TrackerUnavailableException("tracker " + leader + " unreachable: " + e.getMessage());
        }
    }
}
