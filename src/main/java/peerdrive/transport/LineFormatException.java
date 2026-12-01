package peerdrive.transport;

/**
 * A line that cannot be decoded (truncated, malformed, unknown type, bad escape or Base64), or a line that
 * lacks a field its handler needs. The line is logged and dropped; the connection stays open
 * (PROJECT_PLAN.md §3.7).
 */
public final class LineFormatException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LineFormatException(String message) {
        super(message);
    }

    public LineFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
