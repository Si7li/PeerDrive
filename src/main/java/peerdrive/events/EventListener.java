package peerdrive.events;

/**
 * Observer of recorded events. The CLI (and later the GUI) implement this to show what happens; core
 * classes never print themselves (PROJECT_PLAN.md §0, §2.3).
 *
 * <p>Called synchronously from the thread that produced the event, while the {@link EventBus} lock is held,
 * so implementations must be quick and must not call back into the core.
 */
@FunctionalInterface
public interface EventListener {
    void onEvent(EventRecord event);
}
