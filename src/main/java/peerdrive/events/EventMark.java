package peerdrive.events;

/**
 * What an event means for mutual exclusion, on top of its clock kind (internal, send, receive). Used by the
 * CLI to label lines and, later, by the chronogramme to highlight critical-section periods.
 */
public enum EventMark {
    /** No mutual-exclusion meaning. */
    NONE,
    /** The send event of a Ricart–Agrawala REQUEST (its Lamport date is the request date). */
    CS_REQUEST,
    /** The receive event of a REQUEST that was deferred (put in FA). */
    CS_DEFER,
    /** The process entered the critical section (internal event). */
    CS_ENTER,
    /** The process left the critical section (sends the deferred REPLYs, or internal if there are none). */
    CS_EXIT
}
