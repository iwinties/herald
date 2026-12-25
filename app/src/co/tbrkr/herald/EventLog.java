package co.tbrkr.herald;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * A fresh cursor namespace per service instance. No lock is held during a socket write.
 * An event with an owner (a paired client) is served only to that client, never to MQTT or Setup.
 */
final class EventLog {
    final String stream;
    private final LongSupplier clock;
    private final Deque<Map<String, Object>> ring = new ArrayDeque<>();
    private final Deque<Object> owners = new ArrayDeque<>();
    private long seq;
    private int waiters;
    private Runnable added = () -> {};

    EventLog(LongSupplier clock, SecureRandom random) {
        this.clock = clock;
        stream = String.format(java.util.Locale.ROOT, "%016x", random.nextLong());
    }

    synchronized long latest() { return seq; }

    /**
     * One listener, told after every new event on the adding thread (often the main one), under this lock and any
     * the caller holds. It may only post to another thread, never publish or wait.
     */
    synchronized void onAdded(Runnable listener) { added = listener; }

    void add(String type, Map<String, Object> fields) { add(type, fields, null); }

    synchronized void add(String type, Map<String, Object> fields, Object owner) {
        Map<String, Object> event = new java.util.LinkedHashMap<>(fields);
        event.put("seq", ++seq);
        event.put("type", type);
        event.put("time", clock.getAsLong());
        if (ring.size() == 256) {
            ring.removeFirst();
            owners.removeFirst();
        }
        ring.addLast(java.util.Collections.unmodifiableMap(event));
        owners.addLast(owner == null ? NONE : owner);
        notifyAll();
        added.run();
    }

    private static final Object NONE = new Object();

    Map<String, Object> await(long after, long waitMs) { return await(after, waitMs, null); }

    synchronized Map<String, Object> await(long after, long waitMs, Object viewer) {
        if (after == seq && waitMs > 0) {
            if (waiters == 4) throw new Api.Failure(429, "too many waiters");
            long remaining = TimeUnit.MILLISECONDS.toNanos(waitMs);
            long deadline = System.nanoTime() + remaining;
            waiters++;
            try {
                while (seq == after && remaining > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    remaining = deadline - System.nanoTime();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                waiters--;
            }
        }
        List<Object> events = new ArrayList<>();
        java.util.Iterator<Object> owner = owners.iterator();
        for (Map<String, Object> event : ring) {
            Object by = owner.next();
            boolean ownPanel = by instanceof String && viewer instanceof Auth.Client
                    && ((Auth.Client)viewer).role.canManage() && by.equals(((Auth.Client)viewer).opaqueId());
            if ((long) event.get("seq") > after && (by == NONE || by == viewer || ownPanel)) events.add(event);
        }
        return Json.fields("ok", true, "stream", stream, "seq", seq, "events", events,
                "gap", after < seq - ring.size(), "reset", after > seq);
    }
}
