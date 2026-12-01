package peerdrive.peer;

/** No tracker can be reached right now (election in progress, or the leader just died). */
public final class TrackerUnavailableException extends Exception {
    private static final long serialVersionUID = 1L;

    public TrackerUnavailableException(String message) {
        super(message);
    }
}
