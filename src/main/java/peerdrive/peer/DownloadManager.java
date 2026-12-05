package peerdrive.peer;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import peerdrive.common.Manifest;
import peerdrive.common.Message;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.transport.LineCodec;

/**
 * Chunked, parallel, verified download of one file version from several peers (PROJECT_PLAN.md §5.4).
 *
 * <ol>
 *   <li>Ask every holder for its BITFIELD.</li>
 *   <li>Put every missing chunk index in a shared work queue. Chunks whose hash did not change since the
 *       version held locally are copied from the local file instead (delta sync).</li>
 *   <li>One worker per source, submitted to an {@link ExecutorService}. A {@link Semaphore} with
 *       {@code maxSources} permits (4) limits how many sources download at once. Each worker takes the next
 *       chunk its source has, requests it, checks its SHA-256 and writes it with {@link RandomAccessFile} at
 *       {@code index * chunkSize}.</li>
 *   <li>Hash mismatch: the index goes back to the queue. Source fails (timeout, error or it left): its chunk
 *       goes back to the queue and its worker stops.</li>
 *   <li>When every chunk is verified, the temporary file replaces the local file in one step.</li>
 * </ol>
 */
final class DownloadManager {

    /** How the manager sends peer messages (through the peer's clock and transport). */
    @FunctionalInterface
    interface Sender {
        void send(PeerId to, MessageType type, String file, Map<String, String> payload);
    }

    private final PeerId self;
    private final FileStore store;
    private final Sender sender;
    private final Replies replies;
    private final ExecutorService pool;
    private final int maxSources;
    private final long chunkTimeoutMs;
    private final long chunkDelayMs;
    private final Consumer<PeerEvent> events;

    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger maxActive = new AtomicInteger();
    /** Progress of the running downloads and the last finished one of each file (for the GUI). */
    private final Map<String, Tracked> progress = new ConcurrentHashMap<>();

    /** Mutable progress of one download; {@code bySource} is guarded by itself, the other fields are volatile. */
    private static final class Tracked {
        final Manifest target;
        final Map<PeerId, Integer> bySource;
        volatile int reused;
        volatile DownloadProgress.State state = DownloadProgress.State.RUNNING;

        Tracked(Manifest target, Map<PeerId, Integer> bySource) {
            this.target = target;
            this.bySource = bySource;
        }

        DownloadProgress snapshot() {
            synchronized (bySource) {
                return new DownloadProgress(target.name(), target.versionText(), target.chunkCount(), reused,
                        bySource, state);
            }
        }
    }

    DownloadManager(PeerId self, FileStore store, Sender sender, Replies replies, ExecutorService pool,
            int maxSources, long chunkTimeoutMs, long chunkDelayMs, Consumer<PeerEvent> events) {
        this.self = self;
        this.store = store;
        this.sender = sender;
        this.replies = replies;
        this.pool = pool;
        this.maxSources = maxSources;
        this.chunkTimeoutMs = chunkTimeoutMs;
        this.chunkDelayMs = chunkDelayMs;
        this.events = events;
    }

    /** Highest number of sources seen downloading at the same time (for the semaphore test). */
    int maxActiveSources() {
        return maxActive.get();
    }

    /** Running downloads, then the last finished or failed download of each file, sorted by file name. */
    List<DownloadProgress> progress() {
        return progress.values().stream().map(Tracked::snapshot)
                .sorted((a, b) -> a.file().compareTo(b.file())).toList();
    }

    /** Result of a download. */
    record Result(Manifest manifest, Map<PeerId, Integer> chunksBySource, int reused) {
    }

    /**
     * Downloads {@code target} from {@code holders} and installs it.
     *
     * @throws IOException if some chunks could not be obtained from any source
     */
    Result download(Manifest target, Collection<PeerId> holders) throws IOException, InterruptedException {
        List<PeerId> sources = holders.stream().filter(id -> !id.equals(self)).distinct().toList();
        String name = target.name();
        String version = target.versionText();
        Path temp = store.newTempFile(name);
        try {
            Map<PeerId, Integer> bySource = new LinkedHashMap<>();
            Tracked tracked = new Tracked(target, bySource);
            progress.put(name, tracked);
            int reused;
            try (RandomAccessFile out = new RandomAccessFile(temp.toFile(), "rw")) {
                out.setLength(target.size());
                WorkQueue work = new WorkQueue(target.chunkCount());
                reused = reuseLocalChunks(target, out, work);
                tracked.reused = reused;

                Map<PeerId, BitSet> bitfields = askBitfields(target, sources, work);
                Semaphore permits = new Semaphore(maxSources);
                List<Future<?>> workers = new ArrayList<>();
                bitfields.forEach((source, has) -> {
                    synchronized (bySource) {
                        bySource.put(source, 0);
                    }
                    workers.add(pool.submit(() -> worker(target, source, has, work, out, permits, bySource)));
                });
                for (Future<?> worker : workers) {
                    try {
                        worker.get();
                    } catch (ExecutionException e) {
                        events.accept(new PeerEvent(PeerEvent.Kind.WARNING, "download worker failed: " + e.getCause()));
                    }
                }
                if (!work.complete()) {
                    tracked.state = DownloadProgress.State.FAILED;
                    throw new IOException("download of " + name + " incomplete: chunks " + work.missing()
                            + " not available from " + (sources.isEmpty() ? "any holder" : sources));
                }
                out.getFD().sync();
            }
            store.install(temp, target); // every chunk verified: replace the local file in one step
            tracked.state = DownloadProgress.State.FINISHED;
            synchronized (bySource) {
                return new Result(target, Map.copyOf(bySource), reused);
            }
        } catch (IOException | InterruptedException | RuntimeException e) {
            Tracked tracked = progress.get(name);
            if (tracked != null && tracked.target == target && tracked.state == DownloadProgress.State.RUNNING) {
                tracked.state = DownloadProgress.State.FAILED;
            }
            throw e;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private int reuseLocalChunks(Manifest target, RandomAccessFile out, WorkQueue work) throws IOException {
        Manifest local = store.manifest(target.name());
        if (local == null || local.chunkSize() != target.chunkSize()) {
            return 0;
        }
        int reused = 0;
        for (int i = 0; i < Math.min(local.chunkCount(), target.chunkCount()); i++) {
            if (!local.hashes().get(i).equals(target.hashes().get(i))) {
                continue;
            }
            byte[] data = store.readChunk(target.name(), local.versionText(), i);
            if (data != null && Manifest.sha256(data, data.length).equals(target.hashes().get(i))) {
                out.seek((long) i * target.chunkSize());
                out.write(data);
                work.markDone(i);
                reused++;
            }
        }
        if (reused > 0) {
            events.accept(new PeerEvent(PeerEvent.Kind.DOWNLOAD, target.name() + ": " + reused + " of "
                    + target.chunkCount() + " chunks unchanged, reused from the local copy (delta sync)"));
        }
        return reused;
    }

    private Map<PeerId, BitSet> askBitfields(Manifest target, List<PeerId> sources, WorkQueue work)
            throws InterruptedException {
        Map<PeerId, BitSet> result = new LinkedHashMap<>();
        if (work.complete()) {
            return result;
        }
        for (PeerId source : sources) {
            replies.expect(new Replies.Key(MessageType.BITFIELD, target.name(), target.versionText(), -1, source));
            sender.send(source, MessageType.GET_BITFIELD, target.name(), Map.of("ver", target.versionText()));
        }
        for (PeerId source : sources) {
            Message answer = replies.await(
                    new Replies.Key(MessageType.BITFIELD, target.name(), target.versionText(), -1, source), chunkTimeoutMs);
            if (answer == null || answer == Replies.SOURCE_GONE) {
                events.accept(new PeerEvent(PeerEvent.Kind.DOWNLOAD, source + " did not send its bitfield"));
                continue;
            }
            String bits = answer.payload().getOrDefault("bits", "");
            BitSet has = new BitSet();
            for (int i = 0; i < bits.length() && i < target.chunkCount(); i++) {
                if (bits.charAt(i) == '1') {
                    has.set(i);
                }
            }
            if (!has.isEmpty()) {
                result.put(source, has);
            }
        }
        events.accept(new PeerEvent(PeerEvent.Kind.DOWNLOAD, "downloading " + target + " (" + target.chunkCount()
                + " chunks) from " + (result.isEmpty() ? "nobody" : result.keySet())));
        return result;
    }

    private void worker(Manifest target, PeerId source, BitSet has, WorkQueue work, RandomAccessFile out,
            Semaphore permits, Map<PeerId, Integer> bySource) {
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        int now = active.incrementAndGet();
        maxActive.accumulateAndGet(now, Math::max);
        int badHashes = 0;
        try {
            while (true) {
                int index = work.next(has);
                if (index < 0) {
                    return;
                }
                if (chunkDelayMs > 0) {
                    Thread.sleep(chunkDelayMs); // demo throttle (--chunk-delay-ms)
                }
                Replies.Key key = new Replies.Key(MessageType.CHUNK, target.name(), target.versionText(), index, source);
                replies.expect(key);
                sender.send(source, MessageType.GET_CHUNK, target.name(),
                        Map.of("ver", target.versionText(), "index", String.valueOf(index)));
                Message answer = replies.await(key, chunkTimeoutMs);
                String problem = answer == null ? "timeout"
                        : answer == Replies.SOURCE_GONE ? "it left"
                        : answer.payload().containsKey("error") ? answer.payload().get("error") : null;
                if (problem != null) {
                    work.giveBack(index);
                    events.accept(new PeerEvent(PeerEvent.Kind.DOWNLOAD, "source " + source + " failed on chunk "
                            + index + " (" + problem + "): its chunks go to the other sources"));
                    return;
                }
                byte[] data = LineCodec.decodeBytes(answer.payload().getOrDefault("data", ""));
                if (data.length != target.chunkLength(index)
                        || !Manifest.sha256(data, data.length).equals(target.hashes().get(index))) {
                    work.giveBack(index);
                    events.accept(new PeerEvent(PeerEvent.Kind.WARNING, "chunk " + index + " from " + source
                            + " failed the SHA-256 check, retrying"));
                    if (++badHashes >= 3) {
                        return;
                    }
                    continue;
                }
                synchronized (out) {
                    out.seek((long) index * target.chunkSize());
                    out.write(data);
                }
                int done = work.done(index);
                synchronized (bySource) {
                    bySource.merge(source, 1, Integer::sum);
                }
                events.accept(new PeerEvent(PeerEvent.Kind.DOWNLOAD, target.name() + ": chunk " + index + " from "
                        + source + " (" + done + "/" + target.chunkCount() + ")"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            events.accept(new PeerEvent(PeerEvent.Kind.WARNING, "download from " + source + " failed: " + e));
        } finally {
            active.decrementAndGet();
            permits.release();
        }
    }

    /**
     * Shared queue of chunk indices to download (monitor with {@code wait}/{@code notifyAll}). A worker that
     * finds nothing its source has, while other chunks are still in flight, waits: an in-flight chunk may be
     * given back.
     */
    static final class WorkQueue {
        private final TreeSet<Integer> pending = new TreeSet<>();
        private final BitSet done = new BitSet();
        private final int total;
        private int inFlight;

        WorkQueue(int total) {
            this.total = total;
            for (int i = 0; i < total; i++) {
                pending.add(i);
            }
        }

        synchronized void markDone(int index) {
            pending.remove(index);
            done.set(index);
        }

        /** Next chunk this source has, or -1 when there is nothing left it can do. */
        synchronized int next(BitSet has) throws InterruptedException {
            while (true) {
                for (int index : pending) {
                    if (has.get(index)) {
                        pending.remove(index);
                        inFlight++;
                        return index;
                    }
                }
                if (inFlight == 0) {
                    return -1;
                }
                wait();
            }
        }

        synchronized int done(int index) {
            inFlight--;
            done.set(index);
            notifyAll();
            return done.cardinality();
        }

        synchronized void giveBack(int index) {
            inFlight--;
            pending.add(index);
            notifyAll();
        }

        synchronized boolean complete() {
            return done.cardinality() == total;
        }

        synchronized List<Integer> missing() {
            List<Integer> result = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                if (!done.get(i)) {
                    result.add(i);
                }
            }
            return result;
        }
    }

}
