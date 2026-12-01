package peerdrive.clock;

/**
 * Result of comparing two vector clocks {@code V} (event e) and {@code W} (event e') (Ch2 §5).
 */
public enum Ordering {
    /** {@code V < W}: e happened before e' ({@code e → e'}). */
    BEFORE,
    /** {@code W < V}: e' happened before e ({@code e' → e}). */
    AFTER,
    /** {@code V = W}: the same event. */
    EQUAL,
    /** Neither {@code V ≤ W} nor {@code W ≤ V}: e and e' are concurrent ({@code e ‖ e'}). */
    CONCURRENT
}
