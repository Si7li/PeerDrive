package peerdrive.transport;

import java.util.Objects;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import peerdrive.common.Message;
import peerdrive.common.PeerId;

/**
 * Transport of one simulated process (Part 1). Created by {@link SimulatedNetwork#register}.
 *
 * <p>{@link #send} never blocks: it draws a delay and schedules the delivery. Delivered messages go into
 * this process's inbox (a {@link BlockingQueue}); the process's receiver thread runs {@link #receiveLoop()},
 * which takes them one by one and passes them to the handler.
 */
public final class SimulatedTransport implements Transport {

    private final PeerId self;
    private final SimulatedNetwork network;
    private final Random delayRandom;
    private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
    private volatile MessageHandler handler;

    SimulatedTransport(PeerId self, SimulatedNetwork network, Random delayRandom) {
        this.self = self;
        this.network = network;
        this.delayRandom = delayRandom;
    }

    @Override
    public PeerId self() {
        return self;
    }

    @Override
    public void send(PeerId to, Message message) {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(message, "message");
        if (!message.from().equals(self)) {
            throw new IllegalArgumentException(self + " cannot send a message from " + message.from());
        }
        if (!message.to().equals(to)) {
            throw new IllegalArgumentException("message is addressed to " + message.to() + ", not " + to);
        }
        network.route(to, message, network.nextDelay(delayRandom));
    }

    @Override
    public void setHandler(MessageHandler handler) {
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    /** Called by the network's delay executor when the message's delay has elapsed. */
    void enqueue(Message message) {
        inbox.add(message);
    }

    /**
     * Body of the process's receiver thread: takes messages from the inbox and handles them, until the
     * thread is interrupted (then {@link InterruptedException} is thrown out of {@code take()}).
     */
    public void receiveLoop() throws InterruptedException {
        MessageHandler h = handler;
        if (h == null) {
            throw new IllegalStateException("no handler set for " + self);
        }
        while (true) {
            Message message = inbox.take();
            try {
                h.onMessage(message);
            } finally {
                network.messageHandled();
            }
        }
    }
}
