package peerdrive.transport;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import peerdrive.common.ControlType;
import peerdrive.common.Message;
import peerdrive.common.PeerId;
import peerdrive.common.Threads;

/**
 * TCP transport of Part 2 (PROJECT_PLAN.md §5.2): text lines over sockets, with the chapter 5 tools
 * ({@link ServerSocket}, {@link Socket}, {@link BufferedReader#readLine()}, {@link PrintWriter} with
 * auto-flush, UTF-8 everywhere).
 *
 * <p><b>Links.</b> Each peer sends to another peer over its own outgoing connection (created lazily, kept
 * open, reused) and reads what the other peer sends over the connection that peer opened. A connection
 * therefore carries lines in one direction only, and the first line on it is
 * {@code HELLO|from=<id>|port=<tcp port>|.}. With one connection per direction there is no "both peers
 * connected at the same time" case to resolve, so no connection is ever closed while it may still hold
 * lines in flight.
 *
 * <p><b>Outgoing queue and writer thread (decided).</b> {@link #send} and {@link #sendControl} only put the
 * line in the destination's {@link LinkedBlockingQueue} and return at once; one writer {@link Runnable} per
 * destination takes lines from the queue and writes them. So sending never blocks, even inside a monitor
 * (Ricart–Agrawala sends while holding its own), and a stalled peer cannot freeze the sender. On a connect or
 * write error ({@link PrintWriter#checkError()}) the line is kept, the connection closed, the listener told
 * ({@link Listener#onLinkDown}: the peer becomes SUSPECTED) and the writer retries every {@code retryMs}.
 * After reconnection the same queue is drained, starting with the kept line.
 *
 * <p><b>Deduplication (decided).</b> Every queued line gets a link sequence number {@code ls}, assigned when it
 * enters the queue under the queue's lock, so numbers follow queue order. The counter belongs to the peer
 * pair, not to the socket, and survives reconnections. The reader drops any line whose {@code ls} is not
 * higher than the last one delivered from that peer, so a line resent after a reconnection is handled once.
 *
 * <p><b>One-shot requests.</b> A connection whose first line is not {@code HELLO} is a client request (for
 * example {@code REGISTER} sent to the tracker, or {@code LIST_FILES}): {@link Listener#onRequest} computes
 * the answer, which is written back before the connection is closed. {@link #request} is the client side.
 *
 * <p><b>Threads.</b> One accept thread; one reader per incoming connection and one writer per destination,
 * all run by a cached {@link ExecutorService}; {@link #close()} stops them with {@code shutdownNow()} +
 * {@code awaitTermination()}.
 */
public final class SocketTransport implements Transport, AutoCloseable {

    /** Callbacks from the transport to the peer. Called from transport threads; must not block for long. */
    public interface Listener {
        /** A control line from a linked peer ({@code ls} already checked and removed). */
        void onControl(PeerId from, Line line);

        /** A one-shot request; returns the answer line, or {@code null} for no answer. */
        Line onRequest(Line request, InetAddress remote, InetAddress local);

        /** Connecting or writing to the peer failed, or its incoming connection closed. */
        void onLinkDown(PeerId peer, String reason);

        /** The writer reconnected to the peer after a failure. */
        void onLinkUp(PeerId peer);

        /** A line was dropped (malformed, truncated, duplicate, no route). For the logs. */
        void onDropped(String reason);
    }

    public static final int DEFAULT_REQUEST_TIMEOUT_MS = 3000;

    private final ServerSocket server;
    private final Listener listener;
    private final long retryMs;
    private final int connectTimeoutMs;
    private final ExecutorService pool;
    private final Thread acceptThread;

    private volatile PeerId self;
    private volatile MessageHandler handler;
    private volatile boolean closed;

    // Guarded by this.
    private final Map<PeerId, OutgoingLink> links = new HashMap<>();
    private final Map<PeerId, Long> lastLs = new HashMap<>();
    private final Map<PeerId, Set<Socket>> incoming = new HashMap<>();
    private final Set<Socket> openSockets = new HashSet<>();
    private final Set<PeerId> removed = new HashSet<>();

    /**
     * Binds the server socket and starts accepting connections.
     *
     * @param port    TCP port, or 0 for any free port (see {@link #port()})
     * @param retryMs pause between two reconnection attempts
     */
    public SocketTransport(int port, Listener listener, long retryMs) throws IOException {
        this.listener = Objects.requireNonNull(listener, "listener");
        this.retryMs = retryMs;
        this.connectTimeoutMs = (int) Math.max(200, Math.min(2000, retryMs * 4));
        this.server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        this.pool = Executors.newCachedThreadPool(Threads.named("peer-io-" + server.getLocalPort() + "-"));
        this.acceptThread = new Thread(this::acceptLoop, "accept-" + server.getLocalPort());
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** The bound TCP port. */
    public int port() {
        return server.getLocalPort();
    }

    /** Sets this peer's identity (known after registration). Links can be used from then on. */
    public void start(PeerId id) {
        this.self = Objects.requireNonNull(id, "id");
    }

    @Override
    public PeerId self() {
        PeerId id = self;
        if (id == null) {
            throw new IllegalStateException("transport not started: no PeerId yet");
        }
        return id;
    }

    @Override
    public void setHandler(MessageHandler handler) {
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    // ---------------------------------------------------------------- peers

    /** Declares (or updates) the address of a peer, so lines can be sent to it. */
    public void addPeer(PeerId id, String host, int port) {
        synchronized (this) {
            if (closed || removed.contains(id) || id.equals(self)) {
                return;
            }
            OutgoingLink link = links.get(id);
            if (link != null) {
                link.host = host;
                link.port = port;
                return;
            }
            link = new OutgoingLink(id, host, port);
            links.put(id, link);
            try {
                link.task = pool.submit(link);
            } catch (RejectedExecutionException e) {
                links.remove(id);
            }
        }
    }

    /**
     * Forgets a peer that left or was confirmed dead: drops its queue, stops its writer, closes its
     * connections and discards both deduplication counters (PROJECT_PLAN.md §5.2). PeerIds are never
     * reused, so the peer is never added again.
     */
    public void removePeer(PeerId id) {
        OutgoingLink link;
        Set<Socket> sockets;
        synchronized (this) {
            removed.add(id);
            link = links.remove(id);
            lastLs.remove(id);
            sockets = incoming.remove(id);
        }
        if (link != null) {
            link.stop();
        }
        if (sockets != null) {
            sockets.forEach(SocketTransport::closeQuietly);
        }
    }

    /** {@code host:port} of a known peer, or {@code null}. */
    public synchronized String addressOf(PeerId id) {
        OutgoingLink link = links.get(id);
        return link == null ? null : link.host + ":" + link.port;
    }

    /** Lines waiting in the queue to a peer (for tests and {@code status}). */
    public synchronized int queued(PeerId id) {
        OutgoingLink link = links.get(id);
        return link == null ? 0 : link.queue.size();
    }

    // ---------------------------------------------------------------- sending

    @Override
    public void send(PeerId to, Message message) {
        Objects.requireNonNull(to, "to");
        if (!message.from().equals(self())) {
            throw new IllegalArgumentException(self + " cannot send a message from " + message.from());
        }
        if (!message.to().equals(to)) {
            throw new IllegalArgumentException("message is addressed to " + message.to() + ", not " + to);
        }
        enqueue(to, LineCodec.toLine(message));
    }

    /** Sends a control line to a linked peer. Adds {@code from=<self>}. Never blocks. */
    public void sendControl(PeerId to, Line line) {
        enqueue(to, line.with("from", self().value()));
    }

    private void enqueue(PeerId to, Line line) {
        OutgoingLink link;
        synchronized (this) {
            link = links.get(to);
        }
        if (link == null) {
            listener.onDropped("no link to " + to + ", dropped " + line.type());
            return;
        }
        link.enqueue(line);
    }

    /**
     * Client side of a one-shot request: connects, sends one line, reads one answer line, closes.
     *
     * @throws IOException if the peer cannot be reached, closes without answering or answers garbage
     */
    public static Line request(String host, int port, Line request, int timeoutMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            PrintWriter out = writer(socket);
            out.println(LineCodec.encode(request));
            if (out.checkError()) {
                throw new IOException("could not send " + request.type() + " to " + host + ":" + port);
            }
            String answer = reader(socket).readLine();
            if (answer == null) {
                throw new IOException(host + ":" + port + " closed the connection without answering");
            }
            try {
                return LineCodec.decode(answer);
            } catch (LineFormatException e) {
                throw new IOException("invalid answer from " + host + ":" + port + ": " + e.getMessage(), e);
            }
        }
    }

    // ---------------------------------------------------------------- receiving

    private void acceptLoop() {
        while (!closed) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (!closed) {
                    listener.onDropped("accept failed: " + e.getMessage());
                }
                continue;
            }
            synchronized (this) {
                if (closed) {
                    closeQuietly(socket);
                    return;
                }
                openSockets.add(socket);
            }
            try {
                pool.execute(() -> serve(socket));
            } catch (RejectedExecutionException e) {
                closeQuietly(socket);
            }
        }
    }

    /** Body of the thread that serves one incoming connection. */
    private void serve(Socket socket) {
        PeerId from = null;
        try (socket) {
            socket.setTcpNoDelay(true);
            BufferedReader in = reader(socket);
            String first = in.readLine();
            if (first == null) {
                return;
            }
            Line opening;
            try {
                opening = LineCodec.decode(first);
            } catch (LineFormatException e) {
                listener.onDropped("from " + socket.getInetAddress().getHostAddress() + ": " + e.getMessage());
                return;
            }
            if (!opening.is(ControlType.HELLO)) {
                Line answer;
                try {
                    answer = listener.onRequest(opening, socket.getInetAddress(), socket.getLocalAddress());
                } catch (RuntimeException e) {
                    answer = Line.of(ControlType.ERROR).with("reason", String.valueOf(e.getMessage()));
                }
                if (answer != null) {
                    writer(socket).println(LineCodec.encode(answer));
                }
                return;
            }
            from = PeerId.of(opening.intValue("from"));
            int port = opening.intValue("port");
            synchronized (this) {
                if (self == null || removed.contains(from) || closed) {
                    return;
                }
                incoming.computeIfAbsent(from, id -> new HashSet<>()).add(socket);
            }
            addPeer(from, socket.getInetAddress().getHostAddress(), port); // lets us answer a newcomer at once
            String text;
            while ((text = in.readLine()) != null) {
                handleLine(from, text);
            }
            linkClosed(from, "connection closed by " + from);
        } catch (IOException e) {
            if (from != null) {
                linkClosed(from, "connection to " + from + " lost: " + e.getMessage());
            }
        } catch (RuntimeException e) { // malformed HELLO
            listener.onDropped("bad connection opening: " + e.getMessage());
        } finally {
            synchronized (this) {
                openSockets.remove(socket);
                if (from != null && incoming.containsKey(from)) {
                    incoming.get(from).remove(socket);
                }
            }
        }
    }

    private void linkClosed(PeerId from, String reason) {
        boolean report;
        synchronized (this) {
            report = !closed && !removed.contains(from);
        }
        if (report) {
            listener.onLinkDown(from, reason);
        }
    }

    /** Decodes, deduplicates and dispatches one line of an incoming link. Never throws. */
    void handleLine(PeerId from, String text) {
        Line line;
        try {
            line = LineCodec.decode(text);
        } catch (LineFormatException e) {
            listener.onDropped("from " + from + ": " + e.getMessage());
            return;
        }
        try {
            synchronized (this) {
                if (removed.contains(from)) {
                    return;
                }
                if (line.has(LineCodec.LS)) {
                    long ls = line.longValue(LineCodec.LS);
                    long last = lastLs.getOrDefault(from, 0L);
                    if (ls <= last) {
                        listener.onDropped("duplicate line ls=" + ls + " from " + from + " (" + line.type() + ")");
                        return;
                    }
                    lastLs.put(from, ls);
                }
            }
            line = line.without(LineCodec.LS);
            if (LineCodec.isPeerMessage(line.type())) {
                Message message = LineCodec.toMessage(line);
                if (!message.from().equals(from) || !message.to().equals(self)) {
                    listener.onDropped("message " + message.id() + " to " + message.to() + " on the link from " + from);
                    return;
                }
                MessageHandler h = handler;
                if (h != null) {
                    h.onMessage(message);
                }
            } else {
                listener.onControl(from, line);
            }
        } catch (LineFormatException e) {
            listener.onDropped("from " + from + ": " + e.getMessage());
        } catch (RuntimeException e) {
            listener.onDropped("handler failed on " + line.type() + " from " + from + ": " + e);
        }
    }

    // ---------------------------------------------------------------- shutdown

    /** Closes every socket and stops every thread of this transport. */
    @Override
    public void close() {
        List<OutgoingLink> toStop;
        List<Socket> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            toStop = new ArrayList<>(links.values());
            links.clear();
            toClose = new ArrayList<>(openSockets);
        }
        closeQuietly(server);
        toStop.forEach(OutgoingLink::stop);
        toClose.forEach(SocketTransport::closeQuietly);
        pool.shutdownNow();
        try {
            pool.awaitTermination(2, TimeUnit.SECONDS);
            acceptThread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean isClosed() {
        return closed;
    }

    // ---------------------------------------------------------------- outgoing link

    /** Outgoing queue + writer thread to one peer. */
    private final class OutgoingLink implements Runnable {
        final PeerId peer;
        volatile String host;
        volatile int port;
        final LinkedBlockingQueue<Line> queue = new LinkedBlockingQueue<>();
        /** Last link sequence number given out. Guarded by this link. */
        private long nextLs;
        volatile Future<?> task;
        private volatile Socket socket;
        private volatile boolean stopped;

        OutgoingLink(PeerId peer, String host, int port) {
            this.peer = peer;
            this.host = host;
            this.port = port;
        }

        /** Numbers the line and queues it, as one step, so {@code ls} follows queue order. */
        synchronized void enqueue(Line line) {
            queue.add(line.with(LineCodec.LS, ++nextLs));
        }

        @Override
        public void run() {
            Line pending = null;
            PrintWriter out = null;
            boolean down = false;
            try {
                while (!stopped) {
                    if (pending == null) {
                        pending = queue.take();
                    }
                    if (out == null) {
                        try {
                            out = connect();
                        } catch (IOException e) {
                            if (!down) {
                                down = true;
                                listener.onLinkDown(peer, "cannot connect to " + peer + " at " + host + ":" + port
                                        + " (" + e.getMessage() + ")");
                            }
                            Thread.sleep(retryMs);
                            continue;
                        }
                        if (down) {
                            down = false;
                            listener.onLinkUp(peer);
                        }
                    }
                    out.println(LineCodec.encode(pending));
                    if (out.checkError()) { // PrintWriter never throws: check after every println
                        closeSocket();
                        out = null;
                        if (!down) {
                            down = true;
                            listener.onLinkDown(peer, "write to " + peer + " failed");
                        }
                        Thread.sleep(retryMs);
                        continue; // the failed line stays pending and is sent first after reconnection
                    }
                    pending = null;
                }
            } catch (InterruptedException e) {
                // stopped: the peer left or the transport is closing
            } finally {
                closeSocket();
            }
        }

        private PrintWriter connect() throws IOException {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                s.setTcpNoDelay(true);
                socket = s;
                if (stopped) {
                    throw new IOException("link stopped");
                }
                PrintWriter out = writer(s);
                out.println(LineCodec.encode(Line.of(ControlType.HELLO)
                        .with("from", self().value()).with("port", server.getLocalPort())));
                if (out.checkError()) {
                    throw new IOException("HELLO failed");
                }
                return out;
            } catch (IOException e) {
                closeQuietly(s);
                throw e;
            }
        }

        void stop() {
            stopped = true;
            Future<?> t = task;
            if (t != null) {
                t.cancel(true);
            }
            closeSocket();
        }

        private void closeSocket() {
            Socket s = socket;
            if (s != null) {
                closeQuietly(s);
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Wraps the input stream once, with an explicit charset. */
    static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    /** Wraps the output stream once, with an explicit charset and auto-flush. */
    static PrintWriter writer(Socket socket) throws IOException {
        return new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            // nothing useful to do
        }
    }
}
