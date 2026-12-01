package peerdrive.mutex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import peerdrive.clock.ProcessClock;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.transport.MessageHandler;
import peerdrive.transport.Transport;

/** Unit tests of the Ricart–Agrawala rules, with messages delivered by hand. */
@Timeout(10)
class RicartAgrawalaTest {

    private static final PeerId P1 = PeerId.of(1);
    private static final PeerId P2 = PeerId.of(2);
    private static final PeerId P3 = PeerId.of(3);
    private static final PeerId P4 = PeerId.of(4);

    /** Records sent messages instead of delivering them. */
    static final class CapturingTransport implements Transport {
        private final PeerId self;
        private final List<Message> sent = new ArrayList<>();

        CapturingTransport(PeerId self) {
            this.self = self;
        }

        @Override
        public PeerId self() {
            return self;
        }

        @Override
        public synchronized void send(PeerId to, Message message) {
            sent.add(message);
        }

        @Override
        public void setHandler(MessageHandler handler) {
        }

        synchronized List<Message> take() {
            List<Message> copy = List.copyOf(sent);
            sent.clear();
            return copy;
        }
    }

    private final Set<PeerId> members = new CopyOnWriteArraySet<>(List.of(P1, P2, P3));
    private final List<EventRecord> log = new ArrayList<>();
    private final CapturingTransport transport = new CapturingTransport(P1);
    private final ProcessClock clock = new ProcessClock(P1, event -> {
        synchronized (log) {
            log.add(event);
        }
    });
    private final RicartAgrawala mutex = new RicartAgrawala("notes.txt", transport, clock, () -> members);

    private static Message request(PeerId from, int date, long seq) {
        return new Message(new MessageId(from, seq), MessageType.REQUEST, P1, "notes.txt", date, Map.of(from, date), null);
    }

    private static Message reply(PeerId from, long seq) {
        return new Message(new MessageId(from, seq), MessageType.REPLY, P1, "notes.txt", 1, Map.of(from, 1), null);
    }

    /** Starts requestCS() in a thread and waits until the REQUESTs are out. */
    private Thread requestInBackground() throws InterruptedException {
        Thread requester = new Thread(() -> {
            try {
                mutex.requestCS();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        requester.start();
        while (mutex.state() == MutexState.NOT_REQUESTING) {
            Thread.sleep(1);
        }
        return requester;
    }

    private static void awaitState(RicartAgrawala mutex, MutexState state) throws InterruptedException {
        while (mutex.state() != state) {
            Thread.sleep(1);
        }
    }

    @Test
    void notRequestingRepliesAtOnce() {
        mutex.onMessage(request(P2, 5, 1));
        List<Message> sent = transport.take();
        assertEquals(1, sent.size());
        assertEquals(MessageType.REPLY, sent.get(0).type());
        assertEquals(P2, sent.get(0).to());
        assertEquals(7, sent.get(0).lamport(), "receive: max(0,5)+1 = 6, then the REPLY send: 7");
    }

    @Test
    void requestGoesToEveryOtherMemberAndWaitsForEveryReply() throws InterruptedException {
        Thread requester = requestInBackground();
        List<Message> requests = transport.take();
        assertEquals(Set.of(P2, P3), Set.of(requests.get(0).to(), requests.get(1).to()));
        assertTrue(requests.stream().allMatch(m -> m.type() == MessageType.REQUEST && m.lamport() == 1));
        assertEquals(1, mutex.requestTime(), "Hreq = H + 1 = 1");

        mutex.onMessage(reply(P2, 1));
        Thread.sleep(20);
        assertEquals(MutexState.REQUESTING, mutex.state(), "still waiting for P3");
        mutex.onMessage(reply(P3, 1));
        requester.join();
        assertEquals(MutexState.CRITICAL_SECTION, mutex.state());
        assertEquals(2 * (members.size() - 1), requests.size() + 2, "2(N-1) messages per entry");
    }

    @Test
    void earlierRequestWinsAndLaterOneIsDeferredUntilRelease() throws InterruptedException {
        Thread requester = requestInBackground(); // our request is (1,1)
        transport.take();

        mutex.onMessage(request(P2, 3, 1)); // (3,2) > (1,1): defer
        mutex.onMessage(request(P3, 1, 1)); // (1,3) > (1,1): same date, larger id: defer
        assertEquals(List.of(), transport.take());
        assertEquals(Set.of(P2, P3), mutex.deferredRequesters());

        mutex.onMessage(reply(P2, 2));
        mutex.onMessage(reply(P3, 2));
        requester.join();
        mutex.releaseCS();
        List<Message> replies = transport.take();
        assertEquals(List.of(P2, P3), replies.stream().map(Message::to).toList(), "FA answered in arrival order");
        assertTrue(replies.stream().allMatch(m -> m.type() == MessageType.REPLY));
        assertEquals(Set.of(), mutex.deferredRequesters());
        assertEquals(MutexState.NOT_REQUESTING, mutex.state());
    }

    @Test
    void earlierRequestOfAnotherProcessGetsAnImmediateReply() throws InterruptedException {
        clock.internal(EventMark.NONE, null);
        clock.internal(EventMark.NONE, null); // H = 2, so our request will be (3,1)
        Thread requester = requestInBackground();
        transport.take();

        mutex.onMessage(request(P2, 2, 1)); // (2,2) < (3,1): reply now
        List<Message> sent = transport.take();
        assertEquals(1, sent.size());
        assertEquals(MessageType.REPLY, sent.get(0).type());

        requester.interrupt();
        requester.join();
    }

    @Test
    void inCriticalSectionEveryRequestIsDeferred() throws InterruptedException {
        Thread requester = requestInBackground();
        transport.take();
        mutex.onMessage(reply(P2, 1));
        mutex.onMessage(reply(P3, 1));
        requester.join();

        mutex.onMessage(request(P2, 0, 2)); // even an "older" date waits while we are inside
        assertEquals(List.of(), transport.take());
        mutex.releaseCS();
        assertEquals(P2, transport.take().get(0).to());
    }

    @Test
    void newcomerNotInSnapshotWaitsEvenWithASmallerDate() throws InterruptedException {
        // PROJECT_PLAN.md §3.4 example: our request has S = {P2, P3}; P4 joins and requests with a small date.
        clock.internal(EventMark.NONE, null);
        clock.internal(EventMark.NONE, null);
        Thread requester = requestInBackground(); // (3,1)
        transport.take();
        members.add(P4);

        mutex.onMessage(request(P4, 1, 1)); // (2,4) < (3,1) but P4 is not in S: defer (option A)
        assertEquals(List.of(), transport.take(), "the course rule alone would reply here and break safety");

        mutex.onMessage(reply(P2, 1));
        mutex.onMessage(reply(P3, 1));
        requester.join();
        assertEquals(MutexState.CRITICAL_SECTION, mutex.state(), "P4 is not waited for: it was not in S");
        mutex.releaseCS();
        assertEquals(List.of(P4), transport.take().stream().map(Message::to).toList());
    }

    @Test
    void removedMemberIsNoLongerAwaited() throws InterruptedException {
        Thread requester = requestInBackground();
        transport.take();
        mutex.onMessage(reply(P2, 1));
        members.remove(P3);
        mutex.memberRemoved(P3); // P3 left: its REPLY will never come
        requester.join();
        assertEquals(MutexState.CRITICAL_SECTION, mutex.state());
    }

    @Test
    void removedMemberIsDroppedFromTheDeferredQueue() throws InterruptedException {
        Thread requester = requestInBackground();
        transport.take();
        mutex.onMessage(request(P2, 9, 1));
        mutex.memberRemoved(P2);
        mutex.onMessage(reply(P2, 2));
        mutex.onMessage(reply(P3, 1));
        requester.join();
        mutex.releaseCS();
        assertEquals(List.of(), transport.take(), "no REPLY to a peer that left");
    }

    @Test
    void aloneEntersAtOnce() throws InterruptedException {
        members.retainAll(Set.of(P1));
        mutex.requestCS();
        assertEquals(MutexState.CRITICAL_SECTION, mutex.state());
        assertEquals(List.of(), transport.take());
    }

    @Test
    void onlyOneRequestAtATime() throws InterruptedException {
        members.retainAll(Set.of(P1));
        mutex.requestCS();
        assertThrows(IllegalStateException.class, mutex::requestCS);
        mutex.releaseCS();
        assertThrows(IllegalStateException.class, mutex::releaseCS, "release without holding");
    }

    @Test
    void interruptedRequestClosesTheInstanceAndRepliesToDeferred() throws InterruptedException {
        Thread requester = requestInBackground();
        transport.take();
        mutex.onMessage(request(P2, 9, 1)); // deferred
        requester.interrupt();
        requester.join();

        assertEquals(MutexState.NOT_REQUESTING, mutex.state());
        assertEquals(List.of(P2), transport.take().stream().map(Message::to).toList());
        mutex.onMessage(request(P3, 9, 2));
        assertEquals(MessageType.REPLY, transport.take().get(0).type(), "a stopping process never blocks others");
        assertThrows(IllegalStateException.class, mutex::requestCS);
    }

    @Test
    void eventsAreMarkedForTheLogs() throws InterruptedException {
        Thread requester = requestInBackground();
        mutex.onMessage(request(P2, 9, 1));
        mutex.onMessage(reply(P2, 2));
        mutex.onMessage(reply(P3, 1));
        requester.join();
        mutex.releaseCS();
        List<EventMark> marks;
        synchronized (log) {
            marks = log.stream().map(EventRecord::mark).toList();
        }
        assertEquals(List.of(EventMark.CS_REQUEST, EventMark.CS_DEFER, EventMark.NONE, EventMark.NONE,
                EventMark.CS_ENTER, EventMark.CS_EXIT), marks);
        assertFalse(log.get(1).note().isEmpty());
    }
}
