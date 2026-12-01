package peerdrive.mutex;

/** Ricart–Agrawala state of one process for one resource (Ch3 §1.12). */
public enum MutexState {
    NOT_REQUESTING,
    REQUESTING,
    CRITICAL_SECTION
}
