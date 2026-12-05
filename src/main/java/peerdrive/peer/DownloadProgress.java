package peerdrive.peer;

import java.util.Map;
import java.util.Objects;
import peerdrive.common.PeerId;

/**
 * Snapshot of one download, for the GUI's per-source progress bars (PROJECT_PLAN.md M2.9).
 *
 * @param file     file name
 * @param version  version being downloaded, e.g. {@code 1:2,3:1}
 * @param total    number of chunks of that version
 * @param reused   chunks copied from the local copy (delta sync)
 * @param bySource chunks received from each source so far, in the order the sources were asked
 * @param state    running, finished or failed
 */
public record DownloadProgress(String file, String version, int total, int reused, Map<PeerId, Integer> bySource,
        State state) {

    /** Where the download is. */
    public enum State {
        RUNNING,
        FINISHED,
        FAILED
    }

    public DownloadProgress {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(state, "state");
        bySource = Map.copyOf(bySource);
    }

    /** Chunks held so far: reused plus received. */
    public int done() {
        return reused + bySource.values().stream().mapToInt(Integer::intValue).sum();
    }
}
