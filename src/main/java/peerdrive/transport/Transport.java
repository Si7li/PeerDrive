package peerdrive.transport;

import peerdrive.common.Message;
import peerdrive.common.PeerId;

/**
 * The only thing the clocks and Ricart-Agrawala know about communication (PROJECT_PLAN.md §2.2).
 *
 * <p>Part 1 uses {@link SimulatedTransport} (in-memory queues, random delays); Part 2 uses a socket
 * transport. No FIFO guarantee: messages may be delivered in a different order than they were sent.
 */
public interface Transport {

    /** The process this transport belongs to. */
    PeerId self();

    /**
     * Sends a message. Never blocks: it only hands the message over for later delivery.
     * Safe to call from any thread, including while holding a monitor.
     */
    void send(PeerId to, Message message);

    /** Sets the handler called for every incoming message. Set it before messages can arrive. */
    void setHandler(MessageHandler handler);
}
