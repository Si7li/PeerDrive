package peerdrive.peer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import peerdrive.common.Manifest;
import peerdrive.common.PeerId;

/** M2.4, M2.5 and M2.6. */
@Timeout(120)
class FilesTest {

    @TempDir
    Path dir;

    private Path randomFile(String name, int size) throws Exception {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        Path file = dir.resolve("source-" + name);
        Files.createDirectories(file.getParent());
        Files.write(file, data);
        Path named = dir.resolve("src").resolve(name);
        Files.createDirectories(named.getParent());
        return Files.move(file, named);
    }

    private static boolean sameContent(Peer a, Peer b, String name) {
        try {
            return Files.exists(b.fileOf(name)) && Files.mismatch(a.fileOf(name), b.fileOf(name)) == -1;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void sharedFileIsDownloadedByteIdentical() throws Exception {
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(16 * 1024, 0))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Path source = randomFile("photo.jpg", 100_000);
            Manifest shared = a.share(source);
            assertEquals(7, shared.chunkCount(), "100 000 bytes in 16 KB chunks");

            List<Peer.FileEntry> catalog = b.files();
            assertEquals("photo.jpg", catalog.get(0).manifest().name());
            assertEquals(List.of(PeerId.of(1)), catalog.get(0).holders());

            b.get("photo.jpg");
            assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(b.fileOf("photo.jpg")));
            assertEquals(shared, b.localManifest("photo.jpg"), "same hashes and version");
            assertEquals(List.of(PeerId.of(1), PeerId.of(2)), b.files().get(0).holders(), "B is now a holder too");

            Path empty = randomFile("empty.txt", 0);
            a.share(empty);
            b.get("empty.txt");
            assertEquals(0, Files.size(b.fileOf("empty.txt")));
        }
    }

    @Test
    void parallelDownloadFromTwoSourcesSurvivesTheLossOfOne() throws Exception {
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(64 * 1024, 15))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Peer d = cluster.join("D", a);
            Path source = randomFile("video.bin", 3 * 1024 * 1024); // 48 chunks
            a.share(source);
            b.get("video.bin");

            c.get("video.bin");
            assertTrue(cluster.saw("C", "from P1") && cluster.saw("C", "from P2"), "chunks from both A and B");
            assertTrue(sameContent(a, c, "video.bin"));
            // The progress shown by the GUI: finished, every chunk counted once, both sources used.
            DownloadProgress progress = c.downloads().get(0);
            assertEquals("video.bin", progress.file());
            assertEquals(DownloadProgress.State.FINISHED, progress.state());
            assertEquals(48, progress.total());
            assertEquals(48, progress.done());
            assertEquals(java.util.Set.of(PeerId.of(1), PeerId.of(2)), progress.bySource().keySet());
            assertTrue(progress.bySource().values().stream().allMatch(n -> n > 0));

            // D downloads from A, B and C; B crashes in the middle.
            Thread killer = new Thread(() -> {
                try {
                    Cluster.await(() -> cluster.saw("D", "chunk") && countChunks(cluster, "D") >= 8, 10_000, "progress");
                    cluster.crash(b);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            killer.start();
            d.get("video.bin");
            killer.join();
            assertTrue(sameContent(a, d, "video.bin"), "complete and byte-identical without B");
            assertTrue(b.isClosed());
        }
    }

    private static long countChunks(Cluster cluster, String name) {
        return cluster.events.getOrDefault(name, List.of()).stream().filter(e -> e.text().contains(": chunk ")).count();
    }

    @Test
    void neverMoreThanFourSourcesAtOnce() throws Exception {
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(4 * 1024, 2))) {
            Peer a = cluster.bootstrap("A");
            List<Peer> holders = new ArrayList<>(List.of(a));
            Path source = randomFile("big.bin", 200 * 1024); // 50 chunks
            a.share(source);
            for (String name : List.of("B", "C", "D", "E", "F")) {
                Peer p = cluster.join(name, a);
                p.get("big.bin");
                holders.add(p);
            }
            assertEquals(6, a.files().get(0).holders().size());
            Peer g = cluster.join("G", a);
            g.get("big.bin");
            assertTrue(sameContent(a, g, "big.bin"));
            assertTrue(g.maxActiveSources() <= PeerConfig.MAX_PARALLEL_SOURCES,
                    "max active sources " + g.maxActiveSources());
            assertTrue(g.maxActiveSources() >= 2, "it did download in parallel");
        }
    }

    @Test
    void editPublishNotifyAndSyncBeforeEditing() throws Exception {
        try (Cluster cluster = new Cluster(dir, c -> c.withChunks(1024, 0))) {
            Peer a = cluster.bootstrap("A");
            Peer b = cluster.join("B", a);
            Peer c = cluster.join("C", a);
            Peer d = cluster.join("D", a);
            Peer e = cluster.join("E", a);
            Path notes = dir.resolve("src").resolve("notes.txt");
            Files.createDirectories(notes.getParent());
            Files.writeString(notes, "first line\n");
            Manifest v1 = a.share(notes);
            b.subscribe("notes.txt");
            c.subscribe("notes.txt");
            d.get("notes.txt"); // D holds v1 but does not subscribe

            a.lock("notes.txt");
            a.edit("notes.txt", "edited by A | with a pipe");
            Manifest v2 = a.release("notes.txt");
            assertEquals(Map.of(PeerId.of(1), 2), v2.version(), "A incremented its own entry");

            for (Peer p : List.of(b, c)) {
                Cluster.await(() -> v2.equals(p.localManifest("notes.txt")), 5000, p.self().name() + " auto-download");
                assertTrue(sameContent(a, p, "notes.txt"));
            }
            assertTrue(cluster.saw("B", "UPDATE"));
            assertEquals(v1, d.localManifest("notes.txt"), "D is not subscribed: no update");
            assertNull(e.localManifest("notes.txt"));
            assertTrue(!cluster.saw("D", "UPDATE") && !cluster.saw("E", "UPDATE"), "non-subscribers receive nothing");

            d.lock("notes.txt"); // D's copy is old: it must sync first
            assertEquals(v2, d.localManifest("notes.txt"), "synced A's version before editing");
            d.edit("notes.txt", "edited by D");
            Manifest v3 = d.release("notes.txt");
            assertEquals(Map.of(PeerId.of(1), 2, PeerId.of(4), 1), v3.version());
            for (Peer p : List.of(b, c)) {
                Cluster.await(() -> v3.equals(p.localManifest("notes.txt")), 5000, "second update at " + p.self().name());
            }
            assertEquals("first line\nedited by A | with a pipe\nedited by D\n",
                    Files.readString(c.fileOf("notes.txt"), StandardCharsets.UTF_8));
            assertTrue(sameContent(d, b, "notes.txt") && sameContent(d, c, "notes.txt"));
        }
    }
}
