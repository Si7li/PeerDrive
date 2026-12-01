package peerdrive.sim;

import peerdrive.common.MessageId;
import peerdrive.common.PeerId;

/**
 * Two messages on the same channel ({@code sender -> receiver}) delivered in the opposite order to the one
 * they were sent in: {@code receivedFirst} was sent after {@code receivedSecond}, but arrived before it.
 */
public record OutOfOrderDelivery(PeerId sender, PeerId receiver, MessageId receivedFirst, MessageId receivedSecond) {
}
