package peerdrive.peer;

/** Observer of {@link PeerEvent}s. Called from peer threads: implementations must be quick. */
@FunctionalInterface
public interface PeerListener {
    void onPeerEvent(PeerEvent event);
}
