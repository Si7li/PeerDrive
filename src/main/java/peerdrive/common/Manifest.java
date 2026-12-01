package peerdrive.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.transport.Line;
import peerdrive.transport.LineCodec;
import peerdrive.transport.LineFormatException;

/**
 * Description of one version of a shared file (PROJECT_PLAN.md §5.4): name, size, chunk size, the SHA-256 hash
 * of every chunk, the version vector and the author.
 *
 * <p>The version vector follows the vector-clock rules (§3.2): a peer increments its own entry when it
 * publishes a new version. Two manifests compare as newer, older, equal or concurrent.
 *
 * @param name      file name (a plain name, no directory)
 * @param size      size in bytes
 * @param chunkSize chunk size in bytes (the last chunk may be shorter)
 * @param hashes    SHA-256 of each chunk, lowercase hex
 * @param version   version vector
 * @param author    peer that produced this version
 */
public record Manifest(String name, long size, int chunkSize, List<String> hashes, Map<PeerId, Integer> version,
        PeerId author) {

    public static final int MAX_CHUNK_SIZE = 1024 * 1024;

    public Manifest {
        requireValidName(name);
        Objects.requireNonNull(author, "author");
        if (size < 0 || chunkSize < 1 || chunkSize > MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("invalid size " + size + " or chunk size " + chunkSize);
        }
        hashes = List.copyOf(hashes);
        version = java.util.Collections.unmodifiableSortedMap(new TreeMap<>(version));
        long expected = size == 0 ? 0 : (size + chunkSize - 1) / chunkSize;
        if (hashes.size() != expected) {
            throw new IllegalArgumentException(name + ": " + hashes.size() + " hashes for " + expected + " chunks");
        }
    }

    /** File names travel over the network: only plain names are accepted (no path, no hidden files). */
    public static String requireValidName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank() || name.startsWith(".") || name.contains("/") || name.contains("\\")
                || name.length() > 200 || name.chars().anyMatch(c -> c < 32)) {
            throw new IllegalArgumentException("invalid file name '" + name + "'");
        }
        return name;
    }

    public int chunkCount() {
        return hashes.size();
    }

    /** Length of chunk {@code index} (the last one may be shorter). */
    public int chunkLength(int index) {
        long start = (long) index * chunkSize;
        return (int) Math.min(chunkSize, size - start);
    }

    /** The version vector as text, {@code 1:2,3:1}; also used to name a version in chunk requests. */
    public String versionText() {
        return LineCodec.formatVector(version);
    }

    /** How this version compares with another version of the same file. */
    public Ordering compareVersion(Manifest other) {
        return VectorClock.compare(version, other.version);
    }

    /** Whether this manifest describes a strictly newer version than {@code other}. */
    public boolean isNewerThan(Manifest other) {
        return compareVersion(other) == Ordering.AFTER;
    }

    /** The next version published by {@code publisher}: own entry incremented. */
    public static Map<PeerId, Integer> nextVersion(Map<PeerId, Integer> version, PeerId publisher) {
        Map<PeerId, Integer> next = new TreeMap<>(version);
        next.merge(publisher, 1, Integer::sum);
        return next;
    }

    /** Builds the manifest of a local file by hashing it chunk by chunk ({@link MessageDigest}, SHA-256). */
    public static Manifest of(Path file, String name, int chunkSize, Map<PeerId, Integer> version, PeerId author)
            throws IOException {
        long size = Files.size(file);
        List<String> hashes = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[chunkSize];
            while (true) {
                int filled = in.readNBytes(buffer, 0, chunkSize);
                if (filled == 0) {
                    break;
                }
                hashes.add(sha256(buffer, filled));
                if (filled < chunkSize) {
                    break;
                }
            }
        }
        return new Manifest(name, size, chunkSize, hashes, version, author);
    }

    public static String sha256(byte[] data, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(data, 0, length);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }

    // ---------------------------------------------------------------- wire

    /** Payload fields {@code <prefix>name}, {@code size}, {@code chunk}, {@code hashes}, {@code ver}, {@code author}. */
    public Map<String, String> toFields(String prefix) {
        Map<String, String> fields = new TreeMap<>();
        fields.put(prefix + "name", name);
        fields.put(prefix + "size", String.valueOf(size));
        fields.put(prefix + "chunk", String.valueOf(chunkSize));
        fields.put(prefix + "hashes", String.join(",", hashes));
        fields.put(prefix + "ver", versionText());
        fields.put(prefix + "author", String.valueOf(author.value()));
        return fields;
    }

    public static Manifest fromFields(Line line, String prefix) {
        try {
            String hashes = line.require(prefix + "hashes");
            return new Manifest(line.require(prefix + "name"), line.longValue(prefix + "size"),
                    line.intValue(prefix + "chunk"), hashes.isEmpty() ? List.of() : List.of(hashes.split(",", -1)),
                    LineCodec.parseVector(line.require(prefix + "ver")), PeerId.of(line.intValue(prefix + "author")));
        } catch (IllegalArgumentException e) {
            throw new LineFormatException(line.type() + ": invalid manifest: " + e.getMessage(), e);
        }
    }

    /** {@code notes.txt v{1:2} 1234 B}. */
    @Override
    public String toString() {
        return name + " v" + VectorClock.format(version) + " " + size + " B";
    }
}
