package peerdrive.common;

import java.util.Objects;

/**
 * Globally unique message identifier: the sender plus a per-sender sequence number.
 *
 * <p>The sequence number increases in the order the sender sends, across all destinations. So for two
 * messages on the same channel (same sender and destination), a smaller {@code seq} means "sent earlier".
 * This is how out-of-order delivery is detected.
 */
public record MessageId(PeerId sender, long seq) {

    public MessageId {
        Objects.requireNonNull(sender, "sender");
        if (seq < 1) {
            throw new IllegalArgumentException("seq must be >= 1, got " + seq);
        }
    }

    /** Short form, e.g. {@code m1.3} (third message sent by P1). */
    @Override
    public String toString() {
        return "m" + sender.value() + "." + seq;
    }
}
