package co.tbrkr.herald;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure bounded silent warm-player scheduler for compatible single/rotate monitors (release-1.md C).
 *
 * <p>Enforces foreground-first admission, one preparing spare at a time, travel-direction ordering,
 * once-per-round attempts within a bounded decoder budget, muted-only spares, stale-callback
 * invalidation, pressure-first shedding and full release on close or owner replacement.
 */
final class WarmPool<P> {
    static final int DEFAULT_MAX_SPARES = 3;
    static final long WARM_DELAY_MS = 100L;

    interface Factory<P> {
        /** Creates a muted spare player bound to {@code token}, or returns null / throws if unavailable. */
        P create(int index, CardSpec stream, long token);
        /** Starts preparing the created player after it is registered in the pool under {@code token}. */
        default void start(P player, int index, long token) {}
        /** Re-attaches listener callbacks for an already-playing parked player under {@code token}. */
        default void watchParked(P player, int index, long token) {}
        /** Detaches listeners before handoff or release. */
        default void unwatch(P player) {}
        /** Enforces silence on a spare player (volume 0, audio track disabled). */
        void mute(P player);
        /** Stops and releases a player completely. */
        void release(P player);
        /** Whether this runtime can warm {@code stream} beyond {@link MonitorSpec#wantsWarm}. */
        default boolean eligible(int index, CardSpec stream) { return true; }
    }

    interface Scheduler {
        Object postDelayed(Runnable task, long delayMs);
        void cancel(Object handle);
    }

    static final class Take<P> {
        final P player;
        final boolean wasReady;

        Take(P player, boolean wasReady) {
            this.player = player;
            this.wasReady = wasReady;
        }
    }

    static final class Stats {
        final int activeSpares, preparingSpares, budget;
        final long createdCount, readyCount, hitCount, readyHitCount, missCount;
        final long dropCount, shedCount, staleCallbackCount, pressureEvents;
        final boolean stopped;

        Stats(int activeSpares, int preparingSpares, int budget, long createdCount, long readyCount,
                long hitCount, long readyHitCount, long missCount, long dropCount, long shedCount,
                long staleCallbackCount, long pressureEvents, boolean stopped) {
            this.activeSpares = activeSpares;
            this.preparingSpares = preparingSpares;
            this.budget = budget;
            this.createdCount = createdCount;
            this.readyCount = readyCount;
            this.hitCount = hitCount;
            this.readyHitCount = readyHitCount;
            this.missCount = missCount;
            this.dropCount = dropCount;
            this.shedCount = shedCount;
            this.staleCallbackCount = staleCallbackCount;
            this.pressureEvents = pressureEvents;
            this.stopped = stopped;
        }
    }

    private final class Spare {
        final int index;
        final long token;
        final P player;
        boolean preparing;
        Object timeoutHandle;

        Spare(int index, long token, P player, boolean preparing) {
            this.index = index;
            this.token = token;
            this.player = player;
            this.preparing = preparing;
        }
    }

    final MonitorSpec monitor;
    private final Factory<P> factory;
    private final Scheduler scheduler;
    private final int maxSpares;
    private final Map<Integer, Spare> spares = new HashMap<>();
    private final Set<Integer> attempted = new HashSet<>();
    private int selected, direction = 1, pressureCap;
    private boolean foregroundReady, stopped;
    private long nextToken;
    private Object fillHandle;

    private long createdCount, readyCount, hitCount, readyHitCount, missCount;
    private long dropCount, shedCount, staleCallbackCount, pressureEvents;

    WarmPool(MonitorSpec monitor, Factory<P> factory, Scheduler scheduler) {
        this(monitor, factory, scheduler, DEFAULT_MAX_SPARES);
    }

    WarmPool(MonitorSpec monitor, Factory<P> factory, Scheduler scheduler, int maxSpares) {
        this.monitor = monitor;
        this.factory = factory;
        this.scheduler = scheduler;
        this.maxSpares = Math.max(0, maxSpares);
        this.pressureCap = this.maxSpares;
    }

    int effectiveBudget() {
        if (stopped || monitor.wall() || "on_demand".equals(monitor.preload)) return 0;
        if ("next".equals(monitor.preload)) return Math.min(1, pressureCap);
        if ("all".equals(monitor.preload)) return Math.min(maxSpares, pressureCap);
        return 0;
    }

    void select(int index, int step) {
        selected = index;
        direction = step < 0 ? -1 : 1;
        foregroundReady = false;
        cancelFill();
        attempted.clear();
        for (int i : new HashSet<>(spares.keySet())) {
            if (i != selected && !wantsIndex(i)) drop(i);
        }
    }

    /** Hands off a warm spare for {@code index} to the visible player, or returns null on miss. */
    Take<P> take(int index) {
        Spare spare = spares.remove(index);
        if (spare == null) {
            missCount++;
            return null;
        }
        cancelTimeout(spare);
        factory.unwatch(spare.player);
        hitCount++;
        if (!spare.preparing) readyHitCount++;
        return new Take<>(spare.player, !spare.preparing);
    }

    /** Parks a previously visible live player as a muted warm spare if wanted and within budget. */
    void keep(int index, P player) {
        if (player == null) return;
        if (stopped || index == selected || !wantsIndex(index)) {
            factory.release(player);
            dropCount++;
            return;
        }
        if (spares.containsKey(index)) {
            // Keep the freshly parked live player; drop the older spare cleanly to prevent leaks.
            drop(index);
        }
        if (spares.size() >= effectiveBudget()) {
            factory.release(player);
            dropCount++;
            return;
        }
        long token = ++nextToken;
        factory.mute(player);
        Spare spare = new Spare(index, token, player, false);
        spares.put(index, spare);
        factory.watchParked(player, index, token);
    }

    /** Signals that the visible foreground feed has rendered its first frame. */
    void ready() {
        if (stopped) return;
        // If a spare for the already-selected stream was never taken, release it before warming others.
        if (spares.containsKey(selected)) drop(selected);
        foregroundReady = true;
        scheduleFill();
    }

    /** Called by the player adapter when the spare for {@code token} reaches ready state. */
    void onReady(long token) {
        Spare spare = findByToken(token);
        if (spare == null || stopped) {
            staleCallbackCount++;
            return;
        }
        if (!spare.preparing) return;
        spare.preparing = false;
        cancelTimeout(spare);
        readyCount++;
        scheduleFill();
    }

    /** Called by the player adapter when the spare for {@code token} errors or ends. */
    void onError(long token, boolean decoderPressure) {
        Spare spare = findByToken(token);
        if (spare == null || stopped) {
            staleCallbackCount++;
            return;
        }
        drop(spare.index);
        if (decoderPressure) {
            pressureEvents++;
            pressureCap = Math.min(pressureCap, spares.size());
            foregroundReady = false;
            cancelFill();
            return;
        }
        scheduleFill();
    }

    /** Called when a preparing spare exceeds its stream timeout. */
    void onTimeout(long token) {
        Spare spare = findByToken(token);
        if (spare == null || stopped) {
            staleCallbackCount++;
            return;
        }
        drop(spare.index);
        scheduleFill();
    }

    /** Releases all spares immediately on decoder or memory pressure. */
    boolean shed() {
        boolean had = !spares.isEmpty();
        foregroundReady = false;
        cancelFill();
        for (int i : new HashSet<>(spares.keySet())) drop(i);
        if (had) shedCount++;
        return had;
    }

    /** Permanently stops the pool, cancelling timers and releasing every spare. */
    void close() {
        stopped = true;
        shed();
    }

    Stats stats() {
        int preparing = 0;
        for (Spare s : spares.values()) if (s.preparing) preparing++;
        return new Stats(spares.size(), preparing, effectiveBudget(), createdCount, readyCount,
                hitCount, readyHitCount, missCount, dropCount, shedCount, staleCallbackCount,
                pressureEvents, stopped);
    }

    Set<Integer> activeIndices() {
        return new HashSet<>(spares.keySet());
    }

    private boolean wantsIndex(int index) {
        if (index < 0 || index >= monitor.streams.size()) return false;
        return monitor.wantsWarm(selected, direction, index)
                && factory.eligible(index, monitor.streams.get(index));
    }

    private Spare findByToken(long token) {
        for (Spare s : spares.values()) if (s.token == token) return s;
        return null;
    }

    private void drop(int index) {
        Spare spare = spares.remove(index);
        if (spare == null) return;
        cancelTimeout(spare);
        factory.unwatch(spare.player);
        factory.release(spare.player);
        dropCount++;
    }

    private void cancelTimeout(Spare spare) {
        if (spare.timeoutHandle != null) {
            scheduler.cancel(spare.timeoutHandle);
            spare.timeoutHandle = null;
        }
    }

    private void cancelFill() {
        if (fillHandle != null) {
            scheduler.cancel(fillHandle);
            fillHandle = null;
        }
    }

    private void scheduleFill() {
        cancelFill();
        if (!foregroundReady || stopped || effectiveBudget() <= 0) return;
        if (spares.size() >= effectiveBudget()) return;
        fillHandle = scheduler.postDelayed(() -> {
            fillHandle = null;
            warmOne();
        }, WARM_DELAY_MS);
    }

    private void warmOne() {
        if (stopped || !foregroundReady || monitor.wall()) return;
        int budget = effectiveBudget();
        if (budget <= 0 || spares.size() >= budget) return;
        for (Spare spare : spares.values()) if (spare.preparing) return;
        int count = monitor.streams.size();
        for (int offset = 1; offset < count; offset++) {
            int index = Math.floorMod(selected + offset * direction, count);
            if (!wantsIndex(index) || spares.containsKey(index) || !attempted.add(index)) continue;
            long token = ++nextToken;
            CardSpec stream = monitor.streams.get(index);
            P player = null;
            try {
                player = factory.create(index, stream, token);
                if (player == null) continue;
                factory.mute(player);
                Spare spare = new Spare(index, token, player, true);
                spares.put(index, spare);
                createdCount++;
                long timeoutMs = 1000L * (int) stream.video.get("timeout");
                spare.timeoutHandle = scheduler.postDelayed(() -> onTimeout(token), timeoutMs);
                factory.start(player, index, token);
            } catch (RuntimeException unavailable) {
                if (spares.containsKey(index)) {
                    drop(index);
                } else if (player != null) {
                    factory.unwatch(player);
                    factory.release(player);
                    dropCount++;
                }
                scheduleFill();
            }
            return;
        }
    }
}
