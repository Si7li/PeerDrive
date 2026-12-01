package peerdrive.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.common.ControlType;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;

@Timeout(30)
class SocketTransportTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);

    /** Records everything the transport reports. */
    static final class Recorder implements SocketTransport.Listener {
        final List<Line> control = new CopyOnWriteArrayList<>();
        final List<String> dropped = new CopyOnWriteArrayList<>();
        final List<PeerId> down = new CopyOnWriteArrayList<>();
        final List<PeerId> up = new CopyOnWriteArrayList<>();

        @Override
        public void onControl(PeerId from, Line line) {
            control.add(line);
        }

        @Override
        public Line onRequest(Line request, InetAddress remote, InetAddress local) {
            return Line.of(ControlType.OK).with("echo", request.type());
        }

        @Override
        public void onLinkDown(PeerId peer, String reason) {
            down.add(peer);
        }

        @Override
        public void onLinkUp(PeerId peer) {
            up.add(peer);
        }

        @Override
        public void onDropped(String reason) {
            dropped.add(reason);
        }
    }

    private final List<AutoCloseable> toClose = new ArrayList<>();

    @AfterEach
    void closeAll() throws Exception {
        for (AutoCloseable c : toClose) {
            c.close();
        }
    }

    private SocketTransport transport(PeerId id, Recorder recorder, List<Message> inbox) throws IOException {
        SocketTransport t = new SocketTransport(0, recorder, 50);
        toClose.add(t);
        t.start(id);
        t.setHandler(inbox::add);
        return t;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(10);
        }
    }

    private static Message ping(long seq) {
        return new Message(new MessageId(P1, seq), MessageType.PING, P2, null, (int) seq, Map.of(P1, (int) seq),
                Map.of("text", "hello | world " + seq));
    }

    @Test
    void messagesAndControlLinesArriveDecoded() throws Exception {
        List<Message> inbox2 = new CopyOnWriteArrayList<>();
        Recorder r1 = new Recorder();
        Recorder r2 = new Recorder();
        SocketTransport t1 = transport(P1, r1, new CopyOnWriteArrayList<>());
        SocketTransport t2 = transport(P2, r2, inbox2);
        t1.addPeer(P2, "localhost", t2.port());

        t1.send(P2, ping(1));
        t1.sendControl(P2, Line.of(ControlType.ELECTION));
        await(() -> inbox2.size() == 1 && r2.control.size() == 1, "delivery");
        assertEquals(ping(1), inbox2.get(0), "lc, vc and payload decoded correctly");
        assertEquals(Line.of(ControlType.ELECTION).with("from", 1), r2.control.get(0));
    }

    @Test
    void oneShotRequest() throws Exception {
        SocketTransport t = transport(P1, new Recorder(), new ArrayList<>());
        Line answer = SocketTransport.request("localhost", t.port(), Line.of(ControlType.LIST_FILES), 2000);
        assertEquals(Line.of(ControlType.OK).with("echo", "LIST_FILES"), answer);
    }

    @Test
    void malformedLineIsDroppedWithoutBreakingTheConnection() throws Exception {
        List<Message> inbox = new CopyOnWriteArrayList<>();
        Recorder recorder = new Recorder();
        SocketTransport t2 = transport(P2, recorder, inbox);
        try (Socket socket = new Socket("localhost", t2.port())) {
            PrintWriter out = SocketTransport.writer(socket);
            out.println("HELLO|from=1|port=1|.");
            out.println("GARBAGE without marker");
            out.println("REQUEST|ls=1|id=1.1|to=2|lc=oops|vc=|.");
            out.println(LineCodec.encode(LineCodec.toLine(ping(2)).with(LineCodec.LS, 2)));
            await(() -> inbox.size() == 1, "the valid line after two bad ones");
            assertEquals(ping(2), inbox.get(0));
            assertEquals(2, recorder.dropped.size(), recorder.dropped.toString());
        }
    }

    @Test
    void duplicateLinesAreDroppedByLinkSequenceNumber() throws Exception {
        List<Message> inbox = new CopyOnWriteArrayList<>();
        Recorder recorder = new Recorder();
        SocketTransport t2 = transport(P2, recorder, inbox);
        String l1 = LineCodec.encode(LineCodec.toLine(ping(1)).with(LineCodec.LS, 1));
        String l2 = LineCodec.encode(LineCodec.toLine(ping(2)).with(LineCodec.LS, 2));
        try (Socket first = new Socket("localhost", t2.port())) {
            PrintWriter out = SocketTransport.writer(first);
            out.println("HELLO|from=1|port=1|.");
            out.println(l1);
            out.println(l2);
            await(() -> inbox.size() == 2, "first two lines");
        }
        // Reconnection: the writer resends the line it was not sure about (ls=2), then continues.
        try (Socket second = new Socket("localhost", t2.port())) {
            PrintWriter out = SocketTransport.writer(second);
            out.println("HELLO|from=1|port=1|.");
            out.println(l2);
            out.println(LineCodec.encode(LineCodec.toLine(ping(3)).with(LineCodec.LS, 3)));
            await(() -> inbox.size() == 3, "third line");
        }
        assertEquals(List.of(ping(1), ping(2), ping(3)), inbox, "the resent REPLY-like line is delivered once");
        assertTrue(recorder.dropped.stream().anyMatch(d -> d.contains("duplicate")));
    }

    @Test
    void sendReturnsImmediatelyWhenThePeerStopsReading() throws Exception {
        try (ServerSocket stalled = new ServerSocket(0)) { // accepts (backlog) but never reads
            SocketTransport t1 = transport(P1, new Recorder(), new ArrayList<>());
            t1.addPeer(P2, "localhost", stalled.getLocalPort());
            String big = "x".repeat(100_000);
            long start = System.nanoTime();
            for (int i = 1; i <= 200; i++) { // ~20 MB: far more than the socket buffers
                t1.send(P2, new Message(new MessageId(P1, i), MessageType.PING, P2, null, i, null, Map.of("text", big)));
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 2000, "200 sends took " + elapsedMs + " ms");
            assertTrue(t1.queued(P2) > 0, "lines wait in the queue, not in send()");
        }
    }

    @Test
    void concurrentSendersNeverLoseAMessageToDeduplication() throws Exception {
        List<Message> inbox = Collections.synchronizedList(new ArrayList<>());
        SocketTransport t1 = transport(P1, new Recorder(), new ArrayList<>());
        SocketTransport t2 = transport(P2, new Recorder(), inbox);
        t1.addPeer(P2, "localhost", t2.port());
        int threads = 8;
        int perThread = 250;
        List<Thread> senders = new ArrayList<>();
        java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();
        for (int t = 0; t < threads; t++) {
            senders.add(new Thread(() -> {
                for (int i = 0; i < perThread; i++) {
                    // Message ids are created in one order and enqueued in another, on purpose.
                    t1.send(P2, ping(seq.incrementAndGet()));
                }
            }));
        }
        senders.forEach(Thread::start);
        for (Thread s : senders) {
            s.join();
        }
        await(() -> inbox.size() == threads * perThread, "all messages");
        Set<MessageId> ids = new HashSet<>();
        synchronized (inbox) {
            inbox.forEach(m -> ids.add(m.id()));
        }
        assertEquals(threads * perThread, ids.size());
    }

    @Test
    void brokenLinkMarksPeerDownThenQueuedLinesAreDeliveredAfterReconnection() throws Exception {
        Recorder r1 = new Recorder();
        SocketTransport t1 = transport(P1, r1, new ArrayList<>());
        // P2 is not listening yet: reserve a port, then free it.
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        t1.addPeer(P2, "localhost", port);
        t1.send(P2, ping(1));
        t1.send(P2, ping(2));
        await(() -> r1.down.contains(P2), "link down (peer SUSPECTED)");

        List<Message> inbox = new CopyOnWriteArrayList<>();
        Recorder r2 = new Recorder();
        SocketTransport t2 = new SocketTransport(port, r2, 50);
        toClose.add(t2);
        t2.start(P2);
        t2.setHandler(inbox::add);
        await(() -> inbox.size() == 2, "queued messages after reconnection");
        assertEquals(List.of(ping(1), ping(2)), inbox);
        assertTrue(r1.up.contains(P2));
    }

    @Test
    void removedPeerIsForgotten() throws Exception {
        List<Message> inbox = new CopyOnWriteArrayList<>();
        Recorder r2 = new Recorder();
        SocketTransport t1 = transport(P1, new Recorder(), new ArrayList<>());
        SocketTransport t2 = transport(P2, r2, inbox);
        t1.addPeer(P2, "localhost", t2.port());
        t1.send(P2, ping(1));
        await(() -> inbox.size() == 1, "first message");
        t2.removePeer(P1);
        t1.send(P2, ping(2));
        Thread.sleep(300);
        assertEquals(1, inbox.size(), "lines from a removed peer are ignored");
    }

}
