package peerdrive.events;

/**
 * Kinds of recorded events. More kinds (mutex, election, peer) are added by later milestones.
 */
public enum EventKind {
    /** Internal event: changes only the process's own state. */
    INTERNAL,
    /** Send event: the process sends a message. */
    SEND,
    /** Receive event: the process handles a received message. */
    RECEIVE
}
