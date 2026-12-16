package android.os;

import java.util.ArrayList;
import java.util.List;

/**
 * Every Handler shares one virtual-time queue ordered by uptime and posting order. Nothing runs
 * until a test calls runDue() or advance(), so a test decides exactly when the main thread drains.
 */
public class Handler {
    public interface Callback {
        boolean handleMessage(Message msg);
    }

    private static final class Task {
        final Handler handler;
        final Runnable runnable;
        final Object token;
        final long when, order;

        Task(Handler handler, Runnable runnable, Object token, long when, long order) {
            this.handler = handler;
            this.runnable = runnable;
            this.token = token;
            this.when = when;
            this.order = order;
        }
    }

    private static final List<Task> QUEUE = new ArrayList<>();
    private static long posted;
    private final Callback callback;

    public Handler(Looper looper) { this(looper, null); }

    public Handler(Looper looper, Callback callback) { this.callback = callback; }

    public final boolean post(Runnable r) { return add(r, null, SystemClock.uptimeMillis()); }

    public final boolean postDelayed(Runnable r, long delayMillis) {
        return add(r, null, SystemClock.uptimeMillis() + Math.max(0, delayMillis));
    }

    public final boolean postAtTime(Runnable r, long uptimeMillis) { return add(r, null, uptimeMillis); }

    public final boolean postAtTime(Runnable r, Object token, long uptimeMillis) { return add(r, token, uptimeMillis); }

    public final void removeCallbacks(Runnable r) {
        synchronized (QUEUE) { QUEUE.removeIf(t -> t.handler == this && t.runnable == r); }
    }

    public final void removeCallbacksAndMessages(Object token) {
        synchronized (QUEUE) { QUEUE.removeIf(t -> t.handler == this && (token == null || t.token == token)); }
    }

    private boolean add(Runnable r, Object token, long when) {
        synchronized (QUEUE) { QUEUE.add(new Task(this, r, token, when, ++posted)); }
        return true;
    }

    /** Test hook: hands msg to this Handler's callback now, as its looper would. */
    public final void dispatchForTest(Message msg) {
        if (callback != null) callback.handleMessage(msg);
    }

    private static Task next(long until) {
        synchronized (QUEUE) {
            Task first = null;
            for (Task t : QUEUE) {
                if (t.when > until) continue;
                if (first == null || t.when < first.when || t.when == first.when && t.order < first.order) first = t;
            }
            if (first != null) QUEUE.remove(first);
            return first;
        }
    }

    /** Test hook: runs every task due now, including ones those tasks post for now. */
    public static void runDue() {
        Task t;
        while ((t = next(SystemClock.uptimeMillis())) != null) t.runnable.run();
    }

    /** Test hook: moves the clock forward by ms, running each task at its own time, in order. */
    public static void advance(long ms) {
        long target = SystemClock.uptimeMillis() + ms;
        Task t;
        while ((t = next(target)) != null) {
            if (t.when > SystemClock.uptimeMillis()) SystemClock.setUptimeForTest(t.when);
            t.runnable.run();
        }
        SystemClock.setUptimeForTest(target);
    }

    /** Test hook: drops every queued task. */
    public static void resetForTest() {
        synchronized (QUEUE) { QUEUE.clear(); }
    }

    /** Test hook: how many tasks wait. */
    public static int queuedForTest() {
        synchronized (QUEUE) { return QUEUE.size(); }
    }
}
