package peerdrive.peer;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import peerdrive.common.Manifest;
import peerdrive.common.PeerId;

/**
 * Files of one peer, stored in its own folder ({@code --dir}), with the manifest of the version it holds.
 *
 * <ul>
 *   <li>Published files live in the folder under their name. Only the exact version described by the stored
 *       manifest is served ({@link #readChunk}).</li>
 *   <li>Downloads are written to a temporary file in {@code .peerdrive/} and then moved over the published file
 *       in one step ({@link #install}).</li>
 *   <li>Edits go to a working copy in {@code .peerdrive/} and replace the published file only when the lock is
 *       released ({@link #commitEdits}), so other peers can keep downloading the published version meanwhile.</li>
 * </ul>
 *
 * <p>Thread-safe: methods that touch a file and its manifest are {@code synchronized}, so a chunk is never read
 * while the file is being replaced.
 */
public final class FileStore {

    private final Path dir;
    private final Path work;
    /** Manifests of the files this peer holds. Guarded by this. */
    private final Map<String, Manifest> manifests = new TreeMap<>();

    public FileStore(Path dir) throws IOException {
        this.dir = Objects.requireNonNull(dir, "dir").toAbsolutePath();
        this.work = this.dir.resolve(".peerdrive");
        Files.createDirectories(work);
    }

    public Path dir() {
        return dir;
    }

    public Path path(String name) {
        return dir.resolve(Manifest.requireValidName(name));
    }

    public synchronized Manifest manifest(String name) {
        return manifests.get(name);
    }

    public synchronized Map<String, Manifest> all() {
        return Map.copyOf(manifests);
    }

    /**
     * Starts holding a local file: copies it into the folder if it is elsewhere and builds its first manifest
     * (version {@code {self:1}}).
     */
    public synchronized Manifest addLocal(Path source, int chunkSize, PeerId self) throws IOException {
        Path file = source.isAbsolute() || Files.exists(source) ? source : dir.resolve(source);
        if (!Files.isRegularFile(file)) {
            throw new IOException("no such file: " + source);
        }
        String name = Manifest.requireValidName(file.getFileName().toString());
        Path target = path(name);
        if (!Files.exists(target) || !Files.isSameFile(file, target)) {
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
        }
        Manifest held = manifests.get(name);
        Manifest fresh = Manifest.of(target, name, chunkSize, Map.of(self, 1), self);
        if (held != null) {
            if (held.hashes().equals(fresh.hashes())) {
                return held;
            }
            throw new IOException(name + " is already shared with other content; use lock, edit and release to change it");
        }
        manifests.put(name, fresh);
        return fresh;
    }

    /** Bytes of one chunk of the exact version {@code version}, or {@code null} if this peer does not hold it. */
    public synchronized byte[] readChunk(String name, String version, int index) throws IOException {
        Manifest manifest = manifests.get(name);
        if (manifest == null || !manifest.versionText().equals(version) || index < 0 || index >= manifest.chunkCount()) {
            return null;
        }
        byte[] data = new byte[manifest.chunkLength(index)];
        try (RandomAccessFile file = new RandomAccessFile(path(name).toFile(), "r")) {
            file.seek((long) index * manifest.chunkSize());
            file.readFully(data);
        }
        return data;
    }

    /** Bitfield of a version: one {@code 1} per chunk held, or an empty string if the version is not held. */
    public synchronized String bitfield(String name, String version) {
        Manifest manifest = manifests.get(name);
        if (manifest == null || !manifest.versionText().equals(version)) {
            return "";
        }
        return "1".repeat(manifest.chunkCount());
    }

    /** A new temporary file for a download. */
    public Path newTempFile(String name) throws IOException {
        return Files.createTempFile(work, Manifest.requireValidName(name) + "-", ".part");
    }

    /** Replaces the published file by a fully verified download, in one step, and records its manifest. */
    public synchronized void install(Path temp, Manifest manifest) throws IOException {
        move(temp, path(manifest.name()));
        manifests.put(manifest.name(), manifest);
    }

    // ---------------------------------------------------------------- editing

    private Path workingCopy(String name) {
        return work.resolve(Manifest.requireValidName(name) + ".edit");
    }

    /** Appends a line of text to the working copy (created from the published file on the first edit). */
    public synchronized void appendEdit(String name, String text) throws IOException {
        Path copy = workingCopy(name);
        if (!Files.exists(copy)) {
            Path published = path(name);
            if (Files.exists(published) && manifests.containsKey(name)) {
                Files.copy(published, copy, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.createFile(copy);
            }
        }
        Files.writeString(copy, text + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    public synchronized boolean hasEdits(String name) {
        return Files.exists(workingCopy(name));
    }

    /** The working copy if there are unpublished edits, otherwise the published file (it may not exist). */
    public synchronized Path currentCopy(String name) {
        Path copy = workingCopy(name);
        return Files.exists(copy) ? copy : path(name);
    }

    /** Publishes the working copy as the new version {@code version}. */
    public synchronized Manifest commitEdits(String name, Map<PeerId, Integer> version, PeerId author, int chunkSize)
            throws IOException {
        Path copy = workingCopy(name);
        Manifest manifest = Manifest.of(copy, name, chunkSize, version, author);
        move(copy, path(name));
        manifests.put(name, manifest);
        return manifest;
    }

    public synchronized void discardEdits(String name) throws IOException {
        Files.deleteIfExists(workingCopy(name));
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
