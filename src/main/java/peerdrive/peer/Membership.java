package peerdrive.peer;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;

/**
 * This peer's view of the group: members (this peer included), suspected members, the current leader and the
 * highest PeerId ever seen (so a new tracker never reuses an ID, §3.4). Thread-safe ({@code synchronized}).
 *
 * <p>A suspected member stays a member (in Ricart–Agrawala At and FA sets too) until the tracker confirms its
 * death with {@code PEER_LEFT}, or until it is the leader and its loss is detected locally (§3.4).
 */
public final class Membership {

    private final Map<PeerId, PeerInfo> members = new TreeMap<>();
    private final Set<PeerId> suspected = new TreeSet<>();
    /** Members that left or were confirmed dead: never added again (PeerIds are never reused). */
    private final Set<PeerId> removed = new TreeSet<>();
    private PeerId leader;
    private int maxIdSeen;

    /** @return {@code true} if the peer was not a member yet (a removed peer is never added again) */
    public synchronized boolean add(PeerInfo info) {
        maxIdSeen = Math.max(maxIdSeen, info.id().value());
        if (removed.contains(info.id())) {
            return false;
        }
        return members.put(info.id(), info) == null;
    }

    /** @return the removed member, or {@code null} if it was not a member */
    public synchronized PeerInfo remove(PeerId id) {
        suspected.remove(id);
        removed.add(id);
        if (id.equals(leader)) {
            leader = null;
        }
        return members.remove(id);
    }

    public synchronized boolean contains(PeerId id) {
        return members.containsKey(id);
    }

    public synchronized PeerInfo get(PeerId id) {
        return members.get(id);
    }

    public synchronized Set<PeerId> ids() {
        return Set.copyOf(members.keySet());
    }

    public synchronized List<PeerInfo> all() {
        return List.copyOf(members.values());
    }

    /** @return {@code true} if the member was not suspected yet */
    public synchronized boolean suspect(PeerId id) {
        return members.containsKey(id) && suspected.add(id);
    }

    /** @return {@code true} if the member was suspected */
    public synchronized boolean clearSuspicion(PeerId id) {
        return suspected.remove(id);
    }

    public synchronized boolean isSuspected(PeerId id) {
        return suspected.contains(id);
    }

    public synchronized Set<PeerId> suspected() {
        return Set.copyOf(suspected);
    }

    public synchronized PeerId leader() {
        return leader;
    }

    public synchronized void setLeader(PeerId id) {
        leader = id;
    }

    public synchronized int maxIdSeen() {
        return maxIdSeen;
    }

    public synchronized void sawId(int id) {
        maxIdSeen = Math.max(maxIdSeen, id);
    }
}
