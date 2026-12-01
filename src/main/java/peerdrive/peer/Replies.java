package peerdrive.peer;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;

/**
 * Matches answers (BITFIELD, CHUNK) to the download worker waiting for them. A worker calls {@link #expect}
 * before sending its request, then {@link #await}s; the receiving thread {@link #deliver}s the answer into the
 * worker's {@link BlockingQueue} (producer/consumer, Ch4). Answers nobody waits for are dropped.
 */
final class Replies {

    /** What an answer is about. {@code index} is -1 for a bitfield. */
    record Key(MessageType type, String file, String version, int index, PeerId source) {
    }

    /** Delivered to waiting workers when their source leaves. */
    static final Message SOURCE_GONE = Message.of(new MessageId(PeerId.of(1), 1), MessageType.HAVE, PeerId.of(1));

    private final Map<Key, BlockingQueue<Message>> waiting = new HashMap<>();

    synchronized void expect(Key key) {
        waiting.put(key, new LinkedBlockingQueue<>());
    }

    synchronized boolean deliver(Key key, Message message) {
        BlockingQueue<Message> queue = waiting.get(key);
        if (queue == null) {
            return false;
        }
        queue.add(message);
        return true;
    }

    /** Waits for the answer; {@code null} on timeout, {@link #SOURCE_GONE} if the source left. */
    Message await(Key key, long timeoutMs) throws InterruptedException {
        BlockingQueue<Message> queue;
        synchronized (this) {
            queue = waiting.get(key);
        }
        if (queue == null) {
            throw new IllegalStateException("not expecting " + key);
        }
        try {
            return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } finally {
            synchronized (this) {
                waiting.remove(key);
            }
        }
    }

    /** The source left: wake up every worker waiting for it. */
    synchronized void sourceGone(PeerId source) {
        waiting.forEach((key, queue) -> {
            if (key.source().equals(source)) {
                queue.add(SOURCE_GONE);
            }
        });
    }
}
