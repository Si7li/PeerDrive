package peerdrive.transport;

import peerdrive.common.Message;

/**
 * Receives every incoming message of a {@link Transport}.
 *
 * <p>Called from the transport's receiving thread. Implementations must not block for long: while the
 * handler runs, no other message of this process is processed.
 */
@FunctionalInterface
public interface MessageHandler {
    void onMessage(Message message);
}
