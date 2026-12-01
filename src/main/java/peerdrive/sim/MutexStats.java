package peerdrive.sim;

/**
 * Ricart–Agrawala results of one run (PROJECT_PLAN.md M1.4).
 *
 * @param processes       N
 * @param requests        critical-section requests made
 * @param entries         critical-section entries
 * @param maxInCS         highest number of processes seen in the critical section at the same time
 * @param requestMessages REQUEST messages sent
 * @param replyMessages   REPLY messages sent
 */
public record MutexStats(int processes, int requests, int entries, int maxInCS, long requestMessages,
        long replyMessages) {

    /** At most one process was ever in the critical section. */
    public boolean safe() {
        return maxInCS <= 1;
    }

    /** Every request was served. */
    public boolean live() {
        return entries == requests;
    }

    /** The course's message count for Ricart–Agrawala: 2(N−1) per entry. */
    public long expectedMessages() {
        return 2L * (processes - 1) * entries;
    }

    public long messages() {
        return requestMessages + replyMessages;
    }

    /** Average REQUEST + REPLY messages per entry (0 when there was no entry). */
    public double messagesPerEntry() {
        return entries == 0 ? 0 : (double) messages() / entries;
    }
}
