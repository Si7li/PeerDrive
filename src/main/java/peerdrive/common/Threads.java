package peerdrive.common;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/** Thread factory with readable names ({@code prefix1}, {@code prefix2}, ...), for logs and thread dumps. */
public final class Threads {

    private Threads() {
    }

    /** Daemon threads named {@code prefix<n>}: they never keep the JVM alive on their own. */
    public static ThreadFactory named(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
