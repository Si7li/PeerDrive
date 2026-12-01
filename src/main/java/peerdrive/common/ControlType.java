package peerdrive.common;

/**
 * Types of control lines (PROJECT_PLAN.md §5.2.1, §5.3): plain text lines without message id, destination or
 * clocks. Peer messages are listed in {@link MessageType} instead.
 */
public enum ControlType {
    /** First line on a peer link: identifies the connecting peer (its PeerId and TCP port). */
    HELLO,
    /** UDP multicast: who is the tracker? */
    WHO_IS_TRACKER,
    /** UDP unicast answer of the leader. */
    TRACKER_IS,
    /** Answer of a peer that is not the leader: the current leader's address. */
    JOIN_REDIRECT,
    REGISTER,
    REGISTER_OK,
    HEARTBEAT,
    HEARTBEAT_ACK,
    LEAVE,
    PEER_JOINED,
    PEER_LEFT,
    SUSPECT,
    PEER_ALIVE,
    SHARE,
    PUBLISH,
    SUBSCRIBE,
    UNSUBSCRIBE,
    UPDATE,
    LIST_FILES,
    FILES,
    WHO_HAS,
    HOLDERS,
    ELECTION,
    ALIVE,
    COORDINATOR,
    /** Generic positive answer to a tracker request. */
    OK,
    /** Generic negative answer, with a {@code reason} field. */
    ERROR;

    /** Whether {@code type} names a control type. */
    public static boolean isControl(String type) {
        for (ControlType t : values()) {
            if (t.name().equals(type)) {
                return true;
            }
        }
        return false;
    }
}
