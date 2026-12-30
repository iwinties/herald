package co.tbrkr.herald;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Stateful TV inbox for Herald Anywhere: replay window, persistence-before-send, waiting card
 * queue, card lifecycle tracking, and control frame queue.
 *
 * Canonical lock order (strictly acyclic across all Herald monitors):
 *   linkGate -> saveLock -> board -> Settings
 *                                 -> Auth
 *   stateLock (leaf: never acquires board, saveLock, linkGate, Settings, Auth, or socket I/O)
 *   AwaySocket.writeLock (leaf: never acquires any other monitor)
 *
 * Binding rules:
 * - Nothing may acquire board, saveLock, linkGate, or stateLock while holding Settings or Auth
 *   (Auth.remove and Settings.put hand off lock-free via queues/flags + Semaphore.release).
 * - Nothing may call sender.* (wakeLink, send) while holding synchronized (board).
 * - All mutable state of AwayInbox is guarded by synchronized (board); disk writes run under
 *   saveLock (outside board), and socket sends and Companion.handle run outside both.
 *
 * Pure Java with no Android imports.
 */
final class AwayInbox implements CardBoard.Away {
    private static final int MAX_PENDING_UNLINKS = 32;

    interface Store {
        /** Reads persisted JSON, or null when no store file exists yet. */
        String load() throws IOException;
        /** Persists JSON atomically; throws IOException on failure. */
        void save(String json) throws IOException;
        /** Optional: puts aside an unreadable/corrupt store file so Herald starts clean. */
        default void putAside() {}
    }

    interface Sender {
        /** Sends one JSON frame on the live socket. Returns true if written, false if offline. */
        boolean send(String frameJson);
        /** Wakes the connection manager after enabled/pass/off/plan state changes. */
        default void wakeLink() {}
    }

    interface CardRunner {
        /**
         * Dispatches a card request through Companion.handle outside synchronized (board).
         * Returns null on success (board admitted or finished the card) or an error reason string
         * when Companion.handle threw Api.Failure.
         */
        String dispatch(Auth.Client client, String method, String path, Map<String, Object> body, long showBefore);
    }

    static final class Req {
        final String method;
        final String path;
        final Map<String, Object> body;

        Req(String method, String path, Map<String, Object> body) {
            this.method = method;
            this.path = path;
            this.body = body;
        }
    }

    static final class Entry {
        final String id;
        final long seq;
        final long exp;
        String cardId;
        String state;
        String reply;
        String reason;
        long at;
        boolean got;
        String sealedOut;
        Req req;
        long createdOrder;
        // Transient per-process bookkeeping (never persisted).
        long sentGen;
        long offerGen;

        Entry(String id, String cardId, long seq, long exp, long createdOrder) {
            this.id = id;
            this.cardId = cardId;
            this.seq = seq;
            this.exp = exp;
            this.createdOrder = createdOrder;
        }
    }

    static final class PhoneLink {
        final String id;
        final String ownerId;
        final String keyB64;
        final byte[] key;
        final String secretHash;
        long top;
        long seq;
        final List<Entry> entries = new ArrayList<>();

        PhoneLink(String id, String ownerId, String keyB64, String secretHash) {
            this.id = id;
            this.ownerId = ownerId;
            this.keyB64 = keyB64;
            this.key = AwaySeal.fromBase64Url(keyB64);
            this.secretHash = secretHash;
        }
    }

    static final class PendingControl {
        final String type; // "link" or "unlink"
        final String link;
        final String secretHash; // only for "link"
        final String replaces;   // optional, only for "link"
        boolean hold;            // only for "unlink": saved for crash recovery, not sent until abort/restart
        long sentGen;

        PendingControl(String type, String link, String secretHash, String replaces) {
            this(type, link, secretHash, replaces, false);
        }

        PendingControl(String type, String link, String secretHash, String replaces, boolean hold) {
            this.type = type;
            this.link = link;
            this.secretHash = secretHash;
            this.replaces = replaces;
            this.hold = hold;
        }
    }

    static final class Ack {
        final String link;
        final String id;
        final boolean bad;
        final String why; // internal test diagnostics only; not sent on the wire

        Ack(String link, String id, boolean bad, String why) {
            this.link = link;
            this.id = id;
            this.bad = bad;
            this.why = why;
        }

        String toFrameJson() {
            Map<String, Object> m = Json.fields("t", "ack", "link", link, "id", id);
            if (bad) m.put("bad", true);
            return Json.stringify(m);
        }
    }

    static final class OutAnswer {
        final String link;
        final long seq;
        final String ref;
        final String state;
        final String reply;
        final String reason;
        final boolean push;
        final String sealed;

        OutAnswer(String link, long seq, String ref, String state, String reply, String reason, boolean push, String sealed) {
            this.link = link;
            this.seq = seq;
            this.ref = ref;
            this.state = state;
            this.reply = reply;
            this.reason = reason;
            this.push = push;
            this.sealed = sealed;
        }
    }

    static final class BoxSnapshot {
        final boolean enabled;
        final boolean pendingOff;
        final boolean planEnded;
        final boolean createStarted;
        final boolean storedPassExpired;
        final String boxId;
        final String boxKey;
        final String box;
        final String boxServer;
        final String pass;
        final String ticket;
        final String offPass;
        final String offTicket;
        final AwaySeal.Plan plan;
        final long paidThrough;
        final long nextDailyCheckSec;
        final List<Map<String, Object>> links;

        BoxSnapshot(boolean enabled, boolean pendingOff, boolean planEnded, boolean createStarted,
                    boolean storedPassExpired, String boxId, String boxKey, String box, String boxServer,
                    String pass, String ticket, String offPass, String offTicket,
                    AwaySeal.Plan plan, long paidThrough, long nextDailyCheckSec, List<Map<String, Object>> links) {
            this.enabled = enabled;
            this.pendingOff = pendingOff;
            this.planEnded = planEnded;
            this.createStarted = createStarted;
            this.storedPassExpired = storedPassExpired;
            this.boxId = boxId;
            this.boxKey = boxKey;
            this.box = box;
            this.boxServer = boxServer;
            this.pass = pass;
            this.ticket = ticket;
            this.offPass = offPass;
            this.offTicket = offTicket;
            this.plan = plan;
            this.paidThrough = paidThrough;
            this.nextDailyCheckSec = nextDailyCheckSec;
            this.links = links;
        }
    }

    private final CardBoard board;
    private final Auth auth;
    private final Store store;
    private final LongSupplier clock;
    private final BooleanSupplier screenOn;
    private final Supplier<String> tvName;
    private final Supplier<String> serverUrl;
    private final java.util.function.Function<String, AwayKeys.Trust> trustLookup;
    private final Consumer<String> log;
    private final boolean useWorkerThread;
    private volatile Sender sender = frame -> false;
    private volatile CardRunner runner = (client, m, p, b, exp) -> null;
    private volatile Runnable settingsHandler = () -> {};

    // Lock-free handoffs for Auth.remove and Settings.put (never acquire board while Auth/Settings is held).
    private final ConcurrentLinkedQueue<String> removedPhones = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean settingsCheckPending = new AtomicBoolean();
    private final Semaphore wake = new Semaphore(0);
    private final AtomicBoolean workerStarted = new AtomicBoolean();
    // Serializes store.save calls (lock order: saveLock -> board; never acquired while holding board).
    private final Object saveLock = new Object();
    private volatile boolean activeOrStored;
    private volatile boolean closed;
    private volatile Thread worker;
    private volatile boolean workerIdle = true;

    // All fields below are guarded strictly by synchronized (board).
    private boolean hasState;
    private boolean enabled;
    private String activeServer;
    private String boxId;
    private String boxKey;
    private String box;
    private String boxServer;
    private boolean createStarted;
    private AwaySeal.Plan plan;
    private long paidThrough;
    private String pass;
    private String ticket;
    private String offPass;
    private String offTicket;
    private boolean planEnded;
    private long nextDailyCheckSec;
    private boolean pendingPass;
    private long passSentGen;
    private boolean pendingOff;
    private long offSentGen;
    private String unavailableReason;
    private final List<PendingControl> controls = new ArrayList<>();
    private final List<PhoneLink> links = new ArrayList<>();
    private final List<Ack> pendingAcks = new ArrayList<>();
    private long nextOrder;
    private long stateVersion;
    private long savedVersion;
    private long socketGen;
    private boolean connected;
    private long offerEpoch = 1;
    private String pendingReplacementUnlink;

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, boolean useWorkerThread) {
        this(board, auth, store, clock, screenOn, tvName, () -> "http://127.0.0.1", AwayKeys::forServer, null, useWorkerThread);
    }

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, Supplier<String> serverUrl,
              java.util.function.Function<String, AwayKeys.Trust> trustLookup, boolean useWorkerThread) {
        this(board, auth, store, clock, screenOn, tvName, serverUrl, trustLookup, null, useWorkerThread);
    }

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, Supplier<String> serverUrl,
              java.util.function.Function<String, AwayKeys.Trust> trustLookup,
              Consumer<String> log, boolean useWorkerThread) {
        this.board = board;
        this.auth = auth;
        this.store = store;
        this.clock = clock;
        this.screenOn = screenOn;
        this.tvName = tvName;
        this.serverUrl = serverUrl == null ? () -> AwayLink.DEFAULT_SERVER : serverUrl;
        this.trustLookup = trustLookup == null ? AwayKeys::forServer : trustLookup;
        this.log = log == null ? msg -> {} : log;
        this.useWorkerThread = useWorkerThread;
    }

    private AwaySeal.PassClaims verifyPassForServer(String rawPass, String url) {
        return AwayKeys.verifyPass(rawPass, trustLookup.apply(url));
    }

    private void updateActiveOrStoredLocked() {
        activeOrStored = hasState || enabled || plan != null || pass != null
                || box != null || boxId != null || pendingOff || !controls.isEmpty() || !links.isEmpty();
    }

    boolean hasActiveOrStoredStateFast() { return activeOrStored; }

    void setSender(Sender sender) { this.sender = sender == null ? frame -> false : sender; }
    void setRunner(CardRunner runner) { this.runner = runner == null ? (c, m, p, b, e) -> null : runner; }
    void setSettingsHandler(Runnable handler) { this.settingsHandler = handler == null ? () -> {} : handler; }

    /** Lock-free notification from Settings.put callback; never acquires any monitor. */
    void notifySettingsChanged() {
        if (!activeOrStored && !workerStarted.get()) return;
        settingsCheckPending.set(true);
        wakeWorker();
    }

    /** Wakes the inbox worker to transmit already-saved pending control frames. */
    void flushControls() { wakeWorker(); }

    /**
     * Loads persisted state if any. When no store exists yet, stays completely dormant:
     * zero threads started, zero files written. Never throws on broken or unreadable files.
     */
    void start() {
        String raw = null;
        try {
            raw = store.load();
        } catch (IOException | RuntimeException unreadable) {
            log.accept("away: unreadable store " + unreadable.getClass().getSimpleName());
            try { store.putAside(); } catch (RuntimeException ignored) {}
            return;
        }
        if (raw == null || raw.trim().isEmpty()) return;

        String currentUrl = serverUrl.get();
        boolean needWorker;
        boolean needSave;
        boolean putAside = false;
        synchronized (board) {
            LoadResult lr = loadFromJson(raw, true);
            if (!lr.ok) {
                resetAllLocked();
                hasState = false;
                updateActiveOrStoredLocked();
                putAside = true;
                needSave = false;
                needWorker = false;
            } else {
                hasState = true;
                long before = stateVersion;
                if (lr.droppedInvalid) stateVersion++;
                reconcileStartupLocked(clock.getAsLong(), currentUrl);
                if (stateVersion == before) savedVersion = stateVersion;
                updateActiveOrStoredLocked();
                needSave = savedVersion < stateVersion;
                needWorker = enabled || pendingOff || plan != null || hasPendingControlLocked() || hasUnsentAnswersLocked();
            }
        }
        if (putAside) {
            log.accept("away: corrupt store put aside");
            try { store.putAside(); } catch (RuntimeException ignored) {}
            return;
        }
        if (needSave) saveBestEffort();
        if (needWorker) ensureWorker();
    }

    /** Stops the inbox worker thread cleanly if it was started. */
    void close() {
        closed = true;
        wake.release();
        Thread t = worker;
        if (t != null) {
            t.interrupt();
            try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    boolean workerRunning() { return workerStarted.get() && !closed; }

    private void ensureWorker() {
        if (!useWorkerThread || closed) return;
        if (workerStarted.compareAndSet(false, true)) {
            Thread t = new Thread(this::workerLoop, "herald-away-inbox");
            t.setDaemon(true);
            worker = t;
            t.start();
        }
    }

    private void wakeWorker() {
        if (closed) return;
        if (useWorkerThread) {
            ensureWorker();
            wake.release();
        }
    }

    private void workerLoop() {
        while (!closed) {
            try {
                workerIdle = true;
                wake.acquire();
                wake.drainPermits();
                if (closed) return;
                workerIdle = false;
                drain();
            } catch (InterruptedException stop) {
                if (closed) return;
            } catch (RuntimeException unexpected) {
                log.accept("away: inbox error " + unexpected.getClass().getSimpleName());
            }
        }
        workerIdle = true;
    }

    /** Runs all pending settings checks, removals, saves, sends, and card offers until settled (or save fails). */
    void drain() {
        while (!closed) {
            // 0. Apply any Settings.put handoffs off the caller's thread (A1 / C2).
            boolean didSettings = false;
            if (settingsCheckPending.getAndSet(false)) {
                didSettings = true;
                try {
                    settingsHandler.run();
                } catch (RuntimeException unexpected) {
                    log.accept("away: settings error " + unexpected.getClass().getSimpleName());
                }
            }

            // 1. Apply any Auth.remove handoffs first.
            boolean didRemoval = false;
            String removedOwner;
            while ((removedOwner = removedPhones.poll()) != null) {
                synchronized (board) {
                    if (endPhoneLinkLocked(removedOwner, true)) didRemoval = true;
                }
            }

            // 2. Persist state if dirty. Nothing may be sent or shown while unsaved.
            if (!persistIfDirty()) return;

            // 3. Send pending frames now that state is saved (verified under board lock).
            boolean sentAny = sendPendingFrames();

            // 4. Offer waiting cards when screen is on.
            boolean offeredAny = offerOneWaitingCard();

            if (!didSettings && !didRemoval && !sentAny && !offeredAny
                    && removedPhones.isEmpty() && !settingsCheckPending.get()) {
                synchronized (board) {
                    if (savedVersion == stateVersion) return;
                }
            }
        }
    }

    /** Waits until the async worker has processed all queued work (for tests). */
    void waitIdle(long timeoutMs) throws InterruptedException {
        if (!useWorkerThread) {
            drain();
            return;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (removedPhones.isEmpty() && !settingsCheckPending.get() && workerIdle && wake.availablePermits() == 0) {
                boolean settled;
                synchronized (board) {
                    settled = savedVersion == stateVersion && pendingAcks.isEmpty();
                }
                if (settled) {
                    Thread.sleep(10);
                    if (workerIdle && removedPhones.isEmpty() && !settingsCheckPending.get() && wake.availablePermits() == 0) return;
                }
            }
            Thread.sleep(10);
        }
    }

    private boolean persistIfDirty() {
        synchronized (saveLock) {
            String snapshot;
            long version;
            synchronized (board) {
                if (savedVersion >= stateVersion) return true;
                if (!hasState) return true;
                snapshot = toJsonLocked();
                version = stateVersion;
            }
            try {
                store.save(snapshot);
            } catch (IOException failed) {
                return false;
            }
            synchronized (board) {
                if (version > savedVersion) savedVersion = version;
            }
            return true;
        }
    }

    private void saveBestEffort() { persistIfDirty(); }

    private void saveOrThrow() {
        if (!persistIfDirty()) throw new Api.Failure(500, "away store failed");
    }

    private static final class FrameToSend {
        final String json;
        final Runnable markSent;
        FrameToSend(String json, Runnable markSent) {
            this.json = json;
            this.markSent = markSent;
        }
    }

    private boolean sendPendingFrames() {
        List<FrameToSend> batch = new ArrayList<>();
        synchronized (board) {
            if (savedVersion < stateVersion || !connected) return false;
            long gen = socketGen;
            if (pendingOff) {
                if (offSentGen < gen) {
                    batch.add(new FrameToSend(Json.stringify(Json.fields("t", "off")), () -> offSentGen = gen));
                }
            } else {
                // Pending acks (FIFO).
                while (!pendingAcks.isEmpty()) {
                    Ack ack = pendingAcks.remove(0);
                    batch.add(new FrameToSend(ack.toFrameJson(), null));
                }
                // Pending pass frame.
                if (pendingPass && pass != null && ticket != null && passSentGen < gen) {
                    String json = Json.stringify(Json.fields("t", "pass", "pass", pass, "ticket", ticket));
                    batch.add(new FrameToSend(json, () -> passSentGen = gen));
                }
                // Pending link/unlink control frames in creation order (skip held crash-recovery unlinks).
                for (PendingControl ctrl : controls) {
                    if (ctrl.hold || ctrl.sentGen >= gen) continue;
                    Map<String, Object> frame = Json.fields("t", ctrl.type, "link", ctrl.link);
                    if ("link".equals(ctrl.type)) {
                        frame.put("secret_hash", ctrl.secretHash);
                        if (ctrl.replaces != null) frame.put("replaces", ctrl.replaces);
                    }
                    batch.add(new FrameToSend(Json.stringify(frame), () -> ctrl.sentGen = gen));
                }
                // Unconfirmed out frames across all links, oldest first per link.
                for (PhoneLink link : links) {
                    List<Entry> unsent = new ArrayList<>();
                    for (Entry e : link.entries) {
                        if (!e.got && e.sealedOut != null && e.sentGen < gen) unsent.add(e);
                    }
                    unsent.sort(Comparator.comparingLong(e -> e.at));
                    for (Entry e : unsent) {
                        String json = Json.stringify(Json.fields(
                                "t", "out",
                                "link", link.id,
                                "seq", e.at,
                                "ref", e.id,
                                "push", AwaySeal.pushes(e.state),
                                "sealed", e.sealedOut));
                        batch.add(new FrameToSend(json, () -> e.sentGen = gen));
                    }
                }
            }
        }
        if (batch.isEmpty()) return false;
        boolean sentAny = false;
        for (FrameToSend item : batch) {
            if (!sender.send(item.json)) break;
            sentAny = true;
            if (item.markSent != null) {
                synchronized (board) { item.markSent.run(); }
            }
        }
        return sentAny;
    }

    private boolean offerOneWaitingCard() {
        if (!screenOn.getAsBoolean()) return false;
        String linkId;
        String msgId;
        String cardId;
        Auth.Client client;
        Req req;
        long exp;
        boolean endedByClock = false;
        synchronized (board) {
            long now = clock.getAsLong();
            long before = stateVersion;
            tvTimeAllLocked(now);
            endedByClock = checkClockPlanEndLocked(now);
            if (stateVersion != before) {
                // save first before offering
                linkId = null;
                msgId = null;
                cardId = null;
                client = null;
                req = null;
                exp = 0;
            } else if (!enabled || planEnded || pendingOff || savedVersion < stateVersion) {
                return false;
            } else {
                PhoneLink bestLink = null;
                Entry best = null;
                for (PhoneLink link : new ArrayList<>(links)) {
                    for (Entry e : link.entries) {
                        if (!"waiting".equals(e.state) || e.req == null) continue;
                        if (e.offerGen >= offerEpoch) continue;
                        if (board.hasActiveCard(e.cardId)) continue;
                        if (best == null || e.createdOrder < best.createdOrder) {
                            best = e;
                            bestLink = link;
                        }
                    }
                }
                if (best == null) return false;
                // Verify the phone is still paired right before dispatching.
                client = findPairedClient(bestLink.ownerId);
                if (auth != null && client == null) {
                    endPhoneLinkLocked(bestLink.ownerId, true);
                    return true;
                }
                best.offerGen = offerEpoch;
                linkId = bestLink.id;
                msgId = best.id;
                cardId = best.cardId;
                req = best.req;
                exp = best.exp;
            }
        }
        if (endedByClock) sender.wakeLink();
        if (linkId == null) return true;

        // Dispatch through Companion.handle OUTSIDE synchronized (board).
        Map<String, Object> bodyWithId = new LinkedHashMap<>(req.body);
        bodyWithId.put("id", msgId);
        String error = runner.dispatch(client, req.method, req.path, bodyWithId, exp);
        synchronized (board) {
            if (error != null) {
                PhoneLink link = findLinkLocked(linkId);
                if (link != null) {
                    Entry e = findEntryLocked(link, msgId);
                    if (e != null) tvEndsLocked(link, e, error, null);
                }
            } else if (!active(cardId)) {
                // Link ended, plan ended, or cancel arrived while Companion.handle was dispatching.
                board.dropAway(cardId, false);
            }
        }
        return true;
    }

    // ---- CardBoard.Away callbacks (always invoked under synchronized (board))

    @Override public boolean active(String cardId) {
        if (!enabled || planEnded || pendingOff) return false;
        if (plan != null && clock.getAsLong() >= plan.end) return false;
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if (cardId.equals(e.cardId)) {
                    return "waiting".equals(e.state) || "shown".equals(e.state);
                }
            }
        }
        return false;
    }

    @Override public void shown(String cardId) {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if (!cardId.equals(e.cardId)) continue;
                if ("waiting".equals(e.state)) {
                    sayLocked(link, e, "shown", null, null);
                    wakeWorker();
                }
                return;
            }
        }
    }

    @Override public void ended(String cardId, String reason, String button) {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if (!cardId.equals(e.cardId)) continue;
                if ("owner_removed".equals(reason)) {
                    if (auth != null && findPairedClient(link.ownerId) == null) {
                        return;
                    }
                    // B12: CardBoard saw away.active() == false because the plan ended on the clock.
                    if (planEnded || (plan != null && clock.getAsLong() >= plan.end)) {
                        reason = "plan_ended";
                    }
                }
                tvEndsLocked(link, e, reason, button);
                if (savedVersion < stateVersion) wakeWorker();
                return;
            }
        }
    }

    // ---- External lifecycle hooks

    /** Called by Auth.remove while Auth lock is held. Must NEVER acquire board monitor synchronously. */
    void onClientRemoved(String opaqueId) {
        if (opaqueId == null) return;
        if (!activeOrStored && !workerStarted.get()) return; // Dormant: nothing to clean up.
        removedPhones.add(opaqueId);
        wakeWorker();
    }

    void onScreenOn() {
        synchronized (board) {
            if (!hasState) return;
            offerEpoch++;
        }
        wakeWorker();
    }

    /** Called once a minute from HeraldService's existing tick (no separate timer). */
    void tick() {
        boolean shouldWake;
        boolean wakeLinkNow;
        synchronized (board) {
            if (!hasState) return;
            long now = clock.getAsLong();
            long before = stateVersion;
            tvTimeAllLocked(now);
            boolean endedByClock = checkClockPlanEndLocked(now);
            offerEpoch++;
            boolean wakeDaily = enabled && planEnded && !pendingOff && box != null
                    && nextDailyCheckSec > 0 && now >= nextDailyCheckSec;
            wakeLinkNow = endedByClock || wakeDaily;
            shouldWake = stateVersion != before || (enabled && !planEnded && !pendingOff && screenOn.getAsBoolean() && hasWaitingLocked())
                    || (connected && (savedVersion < stateVersion || hasUnsentAnswersLocked()));
        }
        if (shouldWake) wakeWorker();
        if (wakeLinkNow) sender.wakeLink();
    }

    boolean dailyCheckDue(long now) {
        synchronized (board) {
            return enabled && planEnded && !pendingOff && box != null
                    && nextDailyCheckSec > 0 && now >= nextDailyCheckSec;
        }
    }

    void onConnected() {
        synchronized (board) {
            connected = true;
            socketGen++;
            unavailableReason = null;
        }
        wakeWorker();
    }

    void onDisconnected() {
        synchronized (board) {
            connected = false;
            pendingAcks.clear();
        }
    }

    void setUnavailable(String reason) {
        synchronized (board) {
            unavailableReason = reason;
        }
    }

    /** Persists createStarted and boxServer before sending the first POST /v1/box/create for this boxId. */
    boolean markCreateStarted(String server) {
        synchronized (board) {
            if (!enabled && !pendingOff) return false;
            if (box != null) return false;
            if (!createStarted || boxServer == null) {
                createStarted = true;
                if (boxServer == null) boxServer = server;
                hasState = true;
                stateVersion++;
                updateActiveOrStoredLocked();
            }
        }
        return persistIfDirty();
    }

    void setBox(String box, Long paidThroughFromServer) {
        boolean changed = false;
        synchronized (board) {
            if (!AwaySeal.validBox(this.boxId, box)) return;
            this.box = box;
            if (!pendingOff && paidThroughFromServer != null && paidThroughFromServer > 0) {
                paidThrough = paidThroughFromServer;
            }
            hasState = true;
            stateVersion++;
            updateActiveOrStoredLocked();
            changed = true;
        }
        if (changed) saveBestEffort();
    }

    void clearBoxForRecreate() {
        synchronized (board) {
            this.box = null;
            long now = clock.getAsLong();
            if (enabled && !pendingOff && passExpiredLocked(now)) {
                if (!planEnded) {
                    planEnded = true;
                    tvPlanEndsAllLocked();
                }
                unavailableReason = null;
                nextDailyCheckSec = now + AwaySeal.DAY;
            }
            stateVersion++;
        }
        saveBestEffort();
        wakeWorker();
    }

    void markPassExpiredBeforeCreate() {
        boolean changed = false;
        synchronized (board) {
            long now = clock.getAsLong();
            if (!pendingOff && box == null && passExpiredLocked(now)) {
                if (!planEnded) {
                    planEnded = true;
                    tvPlanEndsAllLocked();
                    changed = true;
                }
                if (unavailableReason != null) {
                    unavailableReason = null;
                    changed = true;
                }
                if (nextDailyCheckSec <= 0) {
                    nextDailyCheckSec = now + AwaySeal.DAY;
                    changed = true;
                }
                if (changed) stateVersion++;
            }
        }
        if (changed) {
            saveBestEffort();
            wakeWorker();
        }
    }

    // ---- Incoming server WebSocket frames

    Ack onMsg(String linkId, String outerId, String sealed) {
        Ack ack;
        boolean endedByClock;
        synchronized (board) {
            long now = clock.getAsLong();
            tvTimeAllLocked(now);
            endedByClock = checkClockPlanEndLocked(now);
            PhoneLink link = findLinkLocked(linkId);
            if (link == null) {
                ack = new Ack(linkId, outerId, true, "unknown_link");
            } else {
                String json = null;
                try {
                    json = AwaySeal.open(link.key, boxId, link.id, "up", sealed);
                } catch (IllegalArgumentException bad) {
                    json = null;
                }
                if (json == null) {
                    ack = new Ack(linkId, outerId, true, "seal");
                } else {
                    AwaySeal.UpMessage msg = AwaySeal.parseUp(json);
                    if (msg == null) {
                        ack = new Ack(linkId, outerId, true, "form");
                    } else if (!msg.id.equals(outerId)) {
                        ack = new Ack(linkId, outerId, true, "id_mismatch");
                    } else if (msg.isCancel()) {
                        ack = tvCancelLocked(link, msg.id, msg.exp, msg.cancelId, msg.cancelSeq, now);
                    } else {
                        String refused = null;
                        if (planEnded || (plan != null && now >= plan.end)) refused = "plan_ended";
                        else if (!AwaySeal.allowed(msg.method, msg.path, msg.body)) refused = "not_allowed_from_away";
                        Req req = refused == null ? new Req(msg.method, msg.path, msg.body) : null;
                        ack = tvMessageLocked(link, msg.id, msg.seq, msg.exp, refused, req, now);
                    }
                }
            }
            pendingAcks.add(ack);
            offerEpoch++;
        }
        wakeWorker();
        if (endedByClock) sender.wakeLink();
        return ack;
    }

    void onLeft(String linkId) {
        if (!AwaySeal.validLinkId(linkId)) return;
        boolean changed;
        synchronized (board) {
            long before = stateVersion;
            PhoneLink link = findLinkLocked(linkId);
            if (link != null) {
                removeLinkLocked(link, true);
            } else {
                queueUnlinkLocked(linkId);
            }
            changed = stateVersion != before;
        }
        if (changed) wakeWorker();
    }

    void onGot(String linkId, long seq) {
        if (linkId == null) return;
        boolean changed = false;
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            if (link == null) return;
            for (Entry e : link.entries) {
                if (e.at == seq && !e.got) {
                    e.got = true;
                    e.sealedOut = null;
                    changed = true;
                }
            }
            if (changed) stateVersion++;
        }
        if (changed) wakeWorker();
    }

    void onLinked(String linkId) {
        if (linkId == null) return;
        boolean changed;
        synchronized (board) {
            changed = controls.removeIf(c -> "link".equals(c.type) && linkId.equals(c.link));
            if (changed) stateVersion++;
        }
        if (changed) wakeWorker();
    }

    void onUnlinked(String linkId) {
        if (linkId == null) return;
        boolean changed;
        synchronized (board) {
            boolean removed = controls.removeIf(c -> "unlink".equals(c.type) && !c.hold && linkId.equals(c.link));
            if (linkId.equals(pendingReplacementUnlink)) {
                pendingReplacementUnlink = null;
            }
            changed = removed;
            if (removed) stateVersion++;
        }
        if (changed) wakeWorker();
    }

    void onOffDone() {
        boolean wakeLink;
        synchronized (board) {
            pendingOff = false;
            createStarted = false;
            box = null;
            boxServer = null;
            offPass = null;
            offTicket = null;
            if (enabled) {
                String previous = boxId;
                do {
                    boxId = AwaySeal.randomBase64Url(16);
                } while (boxId.equals(previous));
                boxKey = AwaySeal.randomBase64Url(32);
            } else {
                boxId = null;
                boxKey = null;
            }
            wakeLink = enabled;
            stateVersion++;
            updateActiveOrStoredLocked();
        }
        saveBestEffort();
        wakeWorker();
        if (wakeLink) sender.wakeLink();
    }

    /** Handles server `plan {sub, iat, through[, paid]}` frame per section 5, C4, and no-op deduplication. */
    void onServerPlan(String sub, long iat, long through) {
        onServerPlan(sub, iat, through, 0L);
    }

    void onServerPlan(String sub, long iat, long through, long paid) {
        if (sub == null || iat <= 0 || through <= 0) return;
        boolean wakeLinkNow = false;
        boolean changed = false;
        synchronized (board) {
            long now = clock.getAsLong();
            AwaySeal.Plan incoming = new AwaySeal.Plan(sub, iat, through);
            if (plan == null) {
                plan = incoming;
                if (paid > 0) paidThrough = paid;
                planEnded = through <= now;
                pendingPass = false;
                if (planEnded) {
                    nextDailyCheckSec = now + AwaySeal.DAY;
                    tvPlanEndsAllLocked();
                } else {
                    nextDailyCheckSec = 0;
                }
                stateVersion++;
                changed = true;
            } else if (plan.sub.equals(sub) && plan.iat == iat) {
                long nextPaid = paid > 0 ? paid : paidThrough;
                boolean nextEnded = through <= now;
                long nextDaily = nextEnded ? (planEnded && nextDailyCheckSec > 0 ? nextDailyCheckSec : now + AwaySeal.DAY) : 0;
                boolean same = plan.end == through && paidThrough == nextPaid
                        && planEnded == nextEnded && !pendingPass && nextDailyCheckSec == nextDaily;
                if (!same) {
                    boolean wasEnded = planEnded;
                    plan = incoming;
                    paidThrough = nextPaid;
                    pendingPass = false;
                    planEnded = nextEnded;
                    nextDailyCheckSec = nextDaily;
                    if (planEnded && !wasEnded) tvPlanEndsAllLocked();
                    stateVersion++;
                    changed = true;
                }
            } else {
                AwaySeal.Plan stored = planEnded ? new AwaySeal.Plan(plan.sub, plan.iat, Math.min(plan.end, now)) : plan;
                if (AwaySeal.passCounts(stored, incoming, now)) {
                    plan = incoming;
                    if (paid > 0) paidThrough = paid;
                    planEnded = false;
                    nextDailyCheckSec = 0;
                    pendingPass = false;
                    stateVersion++;
                    changed = true;
                } else if (pass != null && ticket != null && !planEnded && plan.end > now) {
                    // Older/weaker server word: change nothing and send our own pass.
                    if (!pendingPass || passSentGen != 0) {
                        pendingPass = true;
                        passSentGen = 0;
                        stateVersion++;
                        changed = true;
                    }
                }
            }
            updateActiveOrStoredLocked();
            wakeLinkNow = planEnded;
        }
        if (changed) wakeWorker();
        if (wakeLinkNow) sender.wakeLink();
    }

    /** Handles server `ended {sub, iat}` frame per section 5 and C3. */
    void onServerEnded(String sub, long iat) {
        if (sub == null || iat <= 0) return;
        boolean endedNow = false;
        synchronized (board) {
            long now = clock.getAsLong();
            if (plan != null && plan.sub.equals(sub) && iat >= plan.iat) {
                pendingPass = false;
                nextDailyCheckSec = now + AwaySeal.DAY;
                if (!planEnded) {
                    planEnded = true;
                    tvPlanEndsAllLocked();
                    endedNow = true;
                }
                stateVersion++;
            } else if (planEnded && (plan == null || plan.sub.equals(sub))) {
                nextDailyCheckSec = now + AwaySeal.DAY;
                stateVersion++;
            } else if (pass != null && ticket != null && plan != null && !planEnded && plan.end > now) {
                // Server ended an older/other pass: change nothing and re-send our pass.
                pendingPass = true;
                passSentGen = 0;
                stateVersion++;
            }
        }
        wakeWorker();
        if (endedNow) sender.wakeLink();
    }

    // ---- Local phone / TV API operations

    boolean visible() {
        synchronized (board) {
            return enabled || plan != null;
        }
    }

    Map<String, Object> companionSummary() {
        Map<String, Object> summary;
        boolean endedByClock = false;
        synchronized (board) {
            long now = clock.getAsLong();
            if (plan != null && !planEnded && now >= plan.end) {
                planEnded = true;
                nextDailyCheckSec = now + AwaySeal.DAY;
                tvPlanEndsAllLocked();
                stateVersion++;
                endedByClock = true;
            }
            String st = stateLocked(now);
            String rsn = "unavailable".equals(st) ? unavailableReason : null;
            Long through = (plan == null || paidThrough <= 0) ? null : paidThrough;
            summary = Json.fields("state", st, "reason", rsn, "paid_through", through);
        }
        if (endedByClock) {
            wakeWorker();
            sender.wakeLink();
        }
        return summary;
    }

    String state() {
        synchronized (board) {
            return stateLocked(clock.getAsLong());
        }
    }

    private boolean passExpiredLocked(long now) {
        if (pass == null) return true;
        AwaySeal.PassClaims c = AwaySeal.parsePass(pass);
        return c == null || c.exp <= now;
    }

    private String stateLocked(long now) {
        if (!enabled) return "off";
        if (planEnded || (plan != null && now >= plan.end)) return "ended";
        if (!pendingOff && box == null && passExpiredLocked(now)) return "ended";
        if (unavailableReason != null) return "unavailable";
        return "on";
    }

    BoxSnapshot boxSnapshot() {
        synchronized (board) {
            long now = clock.getAsLong();
            List<Map<String, Object>> list = new ArrayList<>();
            for (PhoneLink l : links) {
                list.add(Json.fields("link", l.id, "secret_hash", l.secretHash));
            }
            return new BoxSnapshot(enabled, pendingOff, planEnded, createStarted, passExpiredLocked(now),
                    boxId, boxKey, box, boxServer, pass, ticket, offPass, offTicket,
                    plan, paidThrough, nextDailyCheckSec, list);
        }
    }

    private boolean hasPendingControlLocked() {
        for (PendingControl c : controls) if (!c.hold) return true;
        return false;
    }

    boolean hasPendingWork() {
        synchronized (board) {
            return pendingOff || pendingPass || hasPendingControlLocked() || hasUnsentAnswersLocked();
        }
    }

    /**
     * Persists a mutation performed under saveLock -> board; on IOException rolls memory back to
     * priorJson so phone and TV never diverge after a failed save.
     */
    private void commitOrRollbackLocked(String priorJson, boolean priorHasState, long priorVersion,
                                        String nextJson, long nextVersion) {
        try {
            store.save(nextJson);
        } catch (IOException failed) {
            synchronized (board) {
                if (priorHasState && priorJson != null) {
                    loadFromJson(priorJson, false);
                    hasState = true;
                } else {
                    resetAllLocked();
                    hasState = false;
                }
                stateVersion = priorVersion;
                if (savedVersion > priorVersion) savedVersion = priorVersion;
                updateActiveOrStoredLocked();
            }
            throw new Api.Failure(500, "away store failed");
        }
        synchronized (board) {
            if (nextVersion > savedVersion) savedVersion = nextVersion;
        }
    }

    long acceptPass(String rawPass, String rawTicket) {
        String currentUrl = serverUrl.get();
        AwaySeal.PassClaims claims = verifyPassForServer(rawPass, currentUrl);
        if (claims == null || !AwaySeal.validTicket(rawTicket)) throw new Api.Failure(400, "bad pass");
        long resultThrough;
        synchronized (saveLock) {
            String priorJson;
            boolean priorHasState;
            long priorVersion;
            String nextJson;
            long nextVersion;
            synchronized (board) {
                long now = clock.getAsLong();
                AwaySeal.Plan next = claims.toPlan();
                AwaySeal.Plan stored = plan == null ? null
                        : (planEnded ? new AwaySeal.Plan(plan.sub, plan.iat, Math.min(plan.end, now)) : plan);
                if (!AwaySeal.passCounts(stored, next, now)) {
                    throw new Api.Failure(409, "not_taken");
                }
                priorHasState = hasState;
                priorVersion = stateVersion;
                priorJson = hasState ? toJsonLocked() : null;

                plan = next;
                paidThrough = claims.paid;
                pass = rawPass;
                ticket = rawTicket;
                activeServer = currentUrl;
                planEnded = false;
                nextDailyCheckSec = 0;
                unavailableReason = null;
                pendingPass = true;
                passSentGen = 0;
                hasState = true;
                stateVersion++;
                updateActiveOrStoredLocked();
                resultThrough = paidThrough;
                nextVersion = stateVersion;
                nextJson = toJsonLocked();
            }
            commitOrRollbackLocked(priorJson, priorHasState, priorVersion, nextJson, nextVersion);
        }
        ensureWorker();
        wakeWorker();
        sender.wakeLink();
        return resultThrough;
    }

    Map<String, Object> setEnabled(boolean on) {
        Map<String, Object> reply;
        boolean needWake;
        List<String> cardsToDrop = new ArrayList<>();
        synchronized (saveLock) {
            String priorJson = null;
            boolean priorHasState = false;
            long priorVersion = 0;
            String nextJson = null;
            long nextVersion = 0;
            boolean mustSave = false;
            synchronized (board) {
                long now = clock.getAsLong();
                priorHasState = hasState;
                priorVersion = stateVersion;
                if (on) {
                    if (plan == null || planEnded || plan.end <= now) {
                        throw new Api.Failure(409, "no_pass");
                    }
                    priorJson = hasState ? toJsonLocked() : null;
                    if (!pendingOff && boxId == null) {
                        boxId = AwaySeal.randomBase64Url(16);
                        boxKey = AwaySeal.randomBase64Url(32);
                        box = null;
                        createStarted = false;
                        boxServer = null;
                    }
                    enabled = true;
                    unavailableReason = null;
                    hasState = true;
                    stateVersion++;
                    updateActiveOrStoredLocked();
                    mustSave = true;
                } else {
                    if (hasState) {
                        priorJson = toJsonLocked();
                        for (PhoneLink l : links) {
                            for (Entry e : l.entries) {
                                if ("waiting".equals(e.state)) cardsToDrop.add(e.cardId);
                            }
                        }
                    }
                    links.clear();
                    controls.clear();
                    pendingReplacementUnlink = null;
                    pendingPass = false;
                    enabled = false;
                    unavailableReason = null;
                    if (box != null || createStarted) {
                        pendingOff = true;
                        offSentGen = 0;
                    } else {
                        boxId = null;
                        boxKey = null;
                        box = null;
                        createStarted = false;
                        boxServer = null;
                        offPass = null;
                        offTicket = null;
                        pendingOff = false;
                    }
                    if (hasState) {
                        stateVersion++;
                        mustSave = true;
                    }
                    updateActiveOrStoredLocked();
                }
                needWake = on || hasState;
                if (mustSave) {
                    nextVersion = stateVersion;
                    nextJson = toJsonLocked();
                }
                reply = Json.fields("ok", true, "state", stateLocked(now),
                        "paid_through", (plan == null || paidThrough <= 0) ? null : paidThrough);
            }
            if (mustSave) {
                commitOrRollbackLocked(priorJson, priorHasState, priorVersion, nextJson, nextVersion);
            }
        }
        if (!cardsToDrop.isEmpty()) {
            synchronized (board) {
                for (String cid : cardsToDrop) board.dropAway(cid, false);
            }
        }
        if (needWake) {
            ensureWorker();
            wakeWorker();
            sender.wakeLink();
        }
        return reply;
    }

    /**
     * Ends active/stored Anywhere state when away.server changed from what this inbox holds.
     * Runs on the inbox worker thread (never inside Settings). Returns true if state was ended.
     */
    boolean onServerChangedIfDifferent(String desiredServer) {
        boolean changed;
        synchronized (board) {
            boolean hadSomething = hasState || enabled || plan != null || pass != null || box != null || boxId != null;
            if (!hadSomething) return false;
            String known = activeServer != null ? activeServer : boxServer;
            if (known != null && known.equals(desiredServer)) return false;
            if (known == null) {
                activeServer = desiredServer;
                return false;
            }
            for (PhoneLink l : new ArrayList<>(links)) {
                removeLinkLocked(l, false);
            }
            controls.clear();
            pendingReplacementUnlink = null;
            pendingPass = false;
            enabled = false;
            planEnded = false;
            nextDailyCheckSec = 0;
            unavailableReason = null;
            if (box != null || createStarted) {
                if (offPass == null) {
                    offPass = pass;
                    offTicket = ticket;
                }
                if (boxServer == null) boxServer = known;
                pendingOff = true;
                offSentGen = 0;
            } else {
                boxId = null;
                boxKey = null;
                box = null;
                createStarted = false;
                boxServer = null;
                offPass = null;
                offTicket = null;
                pendingOff = false;
            }
            pass = null;
            ticket = null;
            plan = null;
            paidThrough = 0;
            activeServer = null;
            hasState = true;
            stateVersion++;
            updateActiveOrStoredLocked();
            changed = true;
        }
        if (changed) {
            saveBestEffort();
            wakeWorker();
        }
        return changed;
    }

    void deleteLinkForOwner(String ownerId) {
        boolean changed;
        synchronized (board) {
            changed = endPhoneLinkLocked(ownerId, true);
        }
        if (changed) {
            saveBestEffort();
            wakeWorker();
        }
    }

    // ---- Link creation & replacement helpers (called by AwayLink under its link-op gate)

    static final class PreparedLink {
        final String box;
        final String linkId;
        final String secret;
        final String secretHash;
        final String keyB64;
        final String replaces;

        PreparedLink(String box, String linkId, String secret, String secretHash, String keyB64, String replaces) {
            this.box = box;
            this.linkId = linkId;
            this.secret = secret;
            this.secretHash = secretHash;
            this.keyB64 = keyB64;
            this.replaces = replaces;
        }
    }

    boolean isReplacementUnlinkPending() {
        synchronized (board) { return pendingReplacementUnlink != null; }
    }

    /**
     * B10/B11: creates the new link credentials, saves both a held-back crash-recovery `unlink` and
     * the `link` control frame to disk (rolling back on save failure). Caller arms `waitingLinkId`
     * and then calls `flushControls()` so the inbox thread sends `link` strictly in order.
     */
    PreparedLink prepareAndQueueLink(String ownerId) {
        synchronized (saveLock) {
            String priorJson;
            boolean priorHasState;
            long priorVersion;
            String nextJson;
            long nextVersion;
            PreparedLink prep;
            synchronized (board) {
                long now = clock.getAsLong();
                if (!"on".equals(stateLocked(now))) throw new Api.Failure(409, "off");
                PhoneLink existing = findLinkByOwnerLocked(ownerId);
                if (existing == null && links.size() >= 8) throw new Api.Failure(429, "too_many_phones");
                if (pendingOff || box == null || !connected) throw new Api.Failure(503, "no_connection");
                priorHasState = hasState;
                priorVersion = stateVersion;
                priorJson = hasState ? toJsonLocked() : null;

                String newId = AwaySeal.randomBase64Url(8);
                String newSecret = AwaySeal.randomBase64Url(32);
                String newSecretHash = AwaySeal.hashOf(newSecret);
                String newKey = AwaySeal.randomBase64Url(32);
                String replaces = existing == null ? null : existing.id;
                controls.add(new PendingControl("link", newId, newSecretHash, replaces, false));
                controls.add(new PendingControl("unlink", newId, null, null, true));
                hasState = true;
                stateVersion++;
                updateActiveOrStoredLocked();
                nextVersion = stateVersion;
                nextJson = toJsonLocked();
                prep = new PreparedLink(box, newId, newSecret, newSecretHash, newKey, replaces);
            }
            commitOrRollbackLocked(priorJson, priorHasState, priorVersion, nextJson, nextVersion);
            return prep;
        }
    }

    /** Backwards-compatible helper for direct tests. */
    PreparedLink prepareNewLink(String ownerId) {
        return prepareAndQueueLink(ownerId);
    }

    void commitNewLink(String ownerId, PreparedLink prep) {
        List<String> cardsToDrop = new ArrayList<>();
        synchronized (saveLock) {
            String priorJson;
            boolean priorHasState;
            long priorVersion;
            String nextJson;
            long nextVersion;
            synchronized (board) {
                long now = clock.getAsLong();
                if (!"on".equals(stateLocked(now)) || (auth != null && findPairedClient(ownerId) == null)) {
                    controls.removeIf(c -> "link".equals(c.type) && prep.linkId.equals(c.link));
                    activateHeldUnlinkLocked(prep.linkId);
                    pendingReplacementUnlink = prep.linkId;
                    stateVersion++;
                    updateActiveOrStoredLocked();
                    // Save best-effort before throwing 409.
                    nextJson = toJsonLocked();
                    nextVersion = stateVersion;
                    priorJson = null;
                    priorHasState = false;
                    priorVersion = 0;
                } else {
                    priorHasState = hasState;
                    priorVersion = stateVersion;
                    priorJson = hasState ? toJsonLocked() : null;

                    controls.removeIf(c -> prep.linkId.equals(c.link)
                            && ("link".equals(c.type) || ("unlink".equals(c.type) && c.hold)));
                    PhoneLink old = findLinkByOwnerLocked(ownerId);
                    if (old != null) {
                        links.remove(old);
                        for (Entry e : old.entries) {
                            if ("waiting".equals(e.state)) cardsToDrop.add(e.cardId);
                        }
                        controls.removeIf(c -> "link".equals(c.type) && old.id.equals(c.link));
                        queueUnlinkLocked(old.id);
                        pendingReplacementUnlink = old.id;
                    }
                    links.add(new PhoneLink(prep.linkId, ownerId, prep.keyB64, prep.secretHash));
                    hasState = true;
                    stateVersion++;
                    updateActiveOrStoredLocked();
                    nextVersion = stateVersion;
                    nextJson = toJsonLocked();
                }
            }
            if (priorJson == null && !priorHasState && priorVersion == 0) {
                try { store.save(nextJson); } catch (IOException ignored) {}
                wakeWorker();
                throw new Api.Failure(409, "off");
            }
            commitOrRollbackLocked(priorJson, priorHasState, priorVersion, nextJson, nextVersion);
        }
        if (!cardsToDrop.isEmpty()) {
            synchronized (board) {
                for (String cid : cardsToDrop) board.dropAway(cid, false);
            }
        }
        wakeWorker();
    }

    void abortNewLink(String newLinkId) {
        synchronized (board) {
            controls.removeIf(c -> "link".equals(c.type) && newLinkId.equals(c.link));
            activateHeldUnlinkLocked(newLinkId);
            pendingReplacementUnlink = newLinkId;
            stateVersion++;
            updateActiveOrStoredLocked();
        }
        saveBestEffort();
        wakeWorker();
    }

    // ---- Low-level TV state machine (exact match to away_reference.mjs, guarded by synchronized (board))

    private boolean usableLocked(PhoneLink link, long seq) {
        if (seq <= link.top - AwaySeal.WINDOW) return false;
        for (Entry e : link.entries) if (e.seq == seq) return false;
        return true;
    }

    private void forgetLocked(PhoneLink link, long now) {
        link.entries.removeIf(e -> AwaySeal.isFinal(e.state) && e.got
                && e.seq <= link.top - AwaySeal.WINDOW && e.exp + AwaySeal.DAY < now);
    }

    private int countWaitingAllLocked() {
        int count = 0;
        for (PhoneLink l : links) {
            for (Entry e : l.entries) if ("waiting".equals(e.state)) count++;
        }
        return count;
    }

    private boolean hasWaitingLocked() {
        for (PhoneLink l : links) {
            for (Entry e : l.entries) if ("waiting".equals(e.state) && e.req != null) return true;
        }
        return false;
    }

    private boolean hasUnsentAnswersLocked() {
        for (PhoneLink l : links) {
            for (Entry e : l.entries) if (!e.got) return true;
        }
        return false;
    }

    private Entry rememberLocked(PhoneLink link, String id, long seq, long exp) {
        Auth.Client client = findPairedClient(link.ownerId);
        String cardId = client == null ? id : client.scopedId("card", id);
        Entry e = new Entry(id, cardId, seq, exp, ++nextOrder);
        if (seq > link.top) link.top = seq;
        link.entries.add(e);
        return e;
    }

    private void sayLocked(PhoneLink link, Entry e, String state, String reason, String reply) {
        link.seq += 1;
        e.state = state;
        e.reason = reason;
        e.reply = reply;
        e.at = link.seq;
        e.got = false;
        e.sentGen = 0;
        if (!"waiting".equals(state)) e.req = null;
        if (boxId != null) {
            String downJson = AwaySeal.stringifyDown(e.at, e.id, e.state, e.reply, e.reason, tvName.get());
            e.sealedOut = AwaySeal.seal(link.key, boxId, link.id, "down", downJson);
        }
        hasState = true;
        stateVersion++;
    }

    private Ack tvMessageLocked(PhoneLink link, String id, long seq, long exp, String refused, Req req, long now) {
        tvTimeAllLocked(now);
        if (findEntryLocked(link, id) != null) return new Ack(link.id, id, false, null);
        if (!usableLocked(link, seq)) return new Ack(link.id, id, true, "replayed");
        if (link.entries.size() >= AwaySeal.MOST) return new Ack(link.id, id, true, "full");
        int waiting = countWaitingAllLocked();
        Entry e = rememberLocked(link, id, seq, exp);
        if (exp <= now) sayLocked(link, e, "expired", null, null);
        else if (refused != null) sayLocked(link, e, "refused", refused, null);
        else if (waiting >= AwaySeal.WAITING) sayLocked(link, e, "refused", "too_many_waiting", null);
        else {
            e.req = req;
            sayLocked(link, e, "waiting", null, null);
        }
        return new Ack(link.id, id, false, null);
    }

    private Ack tvCancelLocked(PhoneLink link, String cancelMsgId, long cancelExp, String targetId, long targetSeq, long now) {
        tvTimeAllLocked(now);
        Entry e = findEntryLocked(link, targetId);
        if (e == null) {
            if (!usableLocked(link, targetSeq)) return new Ack(link.id, cancelMsgId, true, "target_forgotten");
            if (link.entries.size() >= AwaySeal.MOST) return new Ack(link.id, cancelMsgId, true, "full");
            e = rememberLocked(link, targetId, targetSeq, cancelExp);
        }
        if (AwaySeal.isFinal(e.state)) {
            sayLocked(link, e, e.state, e.reason, e.reply);
        } else {
            sayLocked(link, e, "taken_back", null, null);
            board.dropAway(e.cardId, true);
        }
        return new Ack(link.id, cancelMsgId, false, null);
    }

    private void tvEndsLocked(PhoneLink link, Entry e, String reason, String button) {
        if (AwaySeal.isFinal(e.state)) return;
        AwaySeal.Ending end = AwaySeal.ending(reason, "shown".equals(e.state));
        if (!end.state.equals(e.state)) {
            sayLocked(link, e, end.state, end.reason, "answered".equals(end.state) ? button : null);
        }
    }

    private void tvTimeAllLocked(long now) {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if ("waiting".equals(e.state) && e.exp <= now) {
                    sayLocked(link, e, "expired", null, null);
                    board.dropAway(e.cardId, false);
                }
            }
            int before = link.entries.size();
            forgetLocked(link, now);
            if (link.entries.size() != before) stateVersion++;
        }
    }

    private void tvPlanEndsAllLocked() {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if ("waiting".equals(e.state)) {
                    sayLocked(link, e, "refused", "plan_ended", null);
                    board.dropAway(e.cardId, false);
                }
            }
        }
    }

    private boolean checkClockPlanEndLocked(long now) {
        if (plan != null && !planEnded && now >= plan.end) {
            planEnded = true;
            nextDailyCheckSec = now + AwaySeal.DAY;
            tvPlanEndsAllLocked();
            stateVersion++;
            return true;
        }
        return false;
    }

    private void reconcileStartupLocked(long now, String currentUrl) {
        // 0. Re-verify any stored pass against the current settings server (C2).
        if (pass != null && verifyPassForServer(pass, currentUrl) == null) {
            pass = null;
            ticket = null;
            pendingPass = false;
            if (box == null && !pendingOff) {
                plan = null;
                paidThrough = 0;
                enabled = false;
                planEnded = false;
                nextDailyCheckSec = 0;
            }
            stateVersion++;
        }
        // 1. End any links whose phone was removed while Herald was stopped.
        if (auth != null) {
            for (PhoneLink link : new ArrayList<>(links)) {
                Auth.Client client = findPairedClient(link.ownerId);
                if (client == null) {
                    removeLinkLocked(link, true);
                } else {
                    for (Entry e : link.entries) {
                        e.cardId = client.scopedId("card", e.id);
                    }
                }
            }
        }
        // 2. Restart: cards that were shown are gone (timed_out / restart); waiting cards stay waiting.
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if ("shown".equals(e.state)) {
                    tvEndsLocked(link, e, "restart", null);
                }
            }
        }
        // 3. Apply clock expiry and plan end (C3 & C5).
        tvTimeAllLocked(now);
        checkClockPlanEndLocked(now);
        if (enabled && !pendingOff && box == null && passExpiredLocked(now)) {
            if (!planEnded) {
                planEnded = true;
                tvPlanEndsAllLocked();
            }
            unavailableReason = null;
            if (nextDailyCheckSec <= 0) nextDailyCheckSec = now + AwaySeal.DAY;
            stateVersion++;
        } else if (planEnded && nextDailyCheckSec <= 0) {
            nextDailyCheckSec = now + AwaySeal.DAY;
            stateVersion++;
        }
    }

    private boolean endPhoneLinkLocked(String ownerId, boolean queueUnlink) {
        PhoneLink link = findLinkByOwnerLocked(ownerId);
        if (link == null) return false;
        removeLinkLocked(link, queueUnlink);
        return true;
    }

    private void removeLinkLocked(PhoneLink link, boolean queueUnlink) {
        links.remove(link);
        for (Entry e : link.entries) {
            if ("waiting".equals(e.state)) board.dropAway(e.cardId, false);
        }
        controls.removeIf(c -> "link".equals(c.type) && link.id.equals(c.link));
        if (queueUnlink) queueUnlinkLocked(link.id);
        stateVersion++;
    }

    private void activateHeldUnlinkLocked(String linkId) {
        if (!AwaySeal.validLinkId(linkId)) return;
        for (PendingControl c : controls) {
            if ("unlink".equals(c.type) && linkId.equals(c.link)) {
                c.hold = false;
                c.sentGen = 0;
                return;
            }
        }
        queueUnlinkLocked(linkId);
    }

    private void queueUnlinkLocked(String linkId) {
        if (!AwaySeal.validLinkId(linkId)) return;
        int activeUnlinks = 0;
        for (PendingControl c : controls) {
            if ("unlink".equals(c.type)) {
                if (linkId.equals(c.link)) {
                    if (c.hold) {
                        c.hold = false;
                        c.sentGen = 0;
                        hasState = true;
                        stateVersion++;
                    }
                    return;
                }
                if (!c.hold) activeUnlinks++;
            }
        }
        if (activeUnlinks >= MAX_PENDING_UNLINKS) return;
        controls.add(new PendingControl("unlink", linkId, null, null, false));
        hasState = true;
        stateVersion++;
        updateActiveOrStoredLocked();
    }

    private PhoneLink findLinkLocked(String linkId) {
        if (linkId == null) return null;
        for (PhoneLink l : links) if (l.id.equals(linkId)) return l;
        return null;
    }

    private PhoneLink findLinkByOwnerLocked(String ownerId) {
        if (ownerId == null) return null;
        for (PhoneLink l : links) if (ownerId.equals(l.ownerId)) return l;
        return null;
    }

    private static Entry findEntryLocked(PhoneLink link, String id) {
        for (Entry e : link.entries) if (e.id.equals(id)) return e;
        return null;
    }

    private Auth.Client findPairedClient(String ownerId) {
        if (auth == null || ownerId == null) return null;
        for (Auth.Client c : auth.localClients()) {
            if (ownerId.equals(c.opaqueId())) return c;
        }
        return null;
    }

    private void resetAllLocked() {
        enabled = false;
        activeServer = null;
        boxId = null;
        boxKey = null;
        box = null;
        boxServer = null;
        createStarted = false;
        plan = null;
        paidThrough = 0;
        pass = null;
        ticket = null;
        offPass = null;
        offTicket = null;
        planEnded = false;
        nextDailyCheckSec = 0;
        pendingPass = false;
        pendingOff = false;
        unavailableReason = null;
        controls.clear();
        links.clear();
        pendingAcks.clear();
        pendingReplacementUnlink = null;
        nextOrder = 0;
    }

    // ---- Package-private helpers for direct fixture & unit tests

    void addTestLink(String linkId, String ownerId, String keyB64, String secretHash, String testBoxId) {
        synchronized (board) {
            if (boxId == null) {
                boxId = testBoxId;
                boxKey = AwaySeal.randomBase64Url(32);
                box = testBoxId + "." + AwaySeal.toBase64Url(new byte[16]);
            }
            enabled = true;
            hasState = true;
            links.add(new PhoneLink(linkId, ownerId, keyB64, secretHash));
            stateVersion++;
            updateActiveOrStoredLocked();
        }
    }

    Ack testMessage(String linkId, String id, long seq, long exp, String refused, Req req) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            return tvMessageLocked(link, id, seq, exp, refused, req, clock.getAsLong());
        }
    }

    Ack testCancel(String linkId, String cancelId, long cancelExp, String targetId, long targetSeq) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            return tvCancelLocked(link, cancelId, cancelExp, targetId, targetSeq, clock.getAsLong());
        }
    }

    boolean testPuts(String linkId, String id, Supplier<Object> put) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            Entry e = findEntryLocked(link, id);
            long now = clock.getAsLong();
            if ("waiting".equals(e.state) && e.exp <= now) sayLocked(link, e, "expired", null, null);
            if (AwaySeal.isFinal(e.state)) return false;
            Object went = put.get();
            if (Boolean.TRUE.equals(went) && "waiting".equals(e.state)) sayLocked(link, e, "shown", null, null);
            if (went instanceof String) tvEndsLocked(link, e, (String) went, null);
            return "shown".equals(e.state);
        }
    }

    void testEnds(String linkId, String id, String reason, String button) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            Entry e = findEntryLocked(link, id);
            if (e != null) tvEndsLocked(link, e, reason, button);
        }
    }

    void testTime() {
        synchronized (board) {
            tvTimeAllLocked(clock.getAsLong());
        }
    }

    void testPlanEnds() {
        synchronized (board) {
            planEnded = true;
            tvPlanEndsAllLocked();
            stateVersion++;
        }
    }

    List<OutAnswer> pendingAnswers(String linkId) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            if (link == null) return List.of();
            List<Entry> list = new ArrayList<>();
            for (Entry e : link.entries) if (!e.got) list.add(e);
            list.sort(Comparator.comparingLong(e -> e.at));
            List<OutAnswer> out = new ArrayList<>(list.size());
            for (Entry e : list) {
                out.add(new OutAnswer(link.id, e.at, e.id, e.state, e.reply, e.reason,
                        AwaySeal.pushes(e.state), e.sealedOut));
            }
            return out;
        }
    }

    Entry entrySnapshot(String linkId, String id) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            return link == null ? null : findEntryLocked(link, id);
        }
    }

    long linkSeq(String linkId) {
        synchronized (board) {
            PhoneLink link = findLinkLocked(linkId);
            return link == null ? 0 : link.seq;
        }
    }

    int linkCount() {
        synchronized (board) { return links.size(); }
    }

    boolean hasLinkForOwner(String ownerId) {
        synchronized (board) { return findLinkByOwnerLocked(ownerId) != null; }
    }

    List<String> pendingUnlinks() {
        synchronized (board) {
            List<String> out = new ArrayList<>();
            for (PendingControl c : controls) if ("unlink".equals(c.type) && !c.hold) out.add(c.link);
            return out;
        }
    }

    boolean isPendingPass() {
        synchronized (board) { return pendingPass; }
    }

    AwaySeal.Plan currentPlan() {
        synchronized (board) { return plan; }
    }

    String saveJsonForTest() {
        synchronized (board) { return toJsonLocked(); }
    }

    // ---- Persistence JSON codec

    private static final class LoadResult {
        final boolean ok;
        final boolean droppedInvalid;
        LoadResult(boolean ok, boolean droppedInvalid) {
            this.ok = ok;
            this.droppedInvalid = droppedInvalid;
        }
    }

    private String toJsonLocked() {
        List<Map<String, Object>> ctrlList = new ArrayList<>(controls.size());
        for (PendingControl c : controls) {
            Map<String, Object> row = Json.fields("t", c.type, "link", c.link);
            if (c.secretHash != null) row.put("secret_hash", c.secretHash);
            if (c.replaces != null) row.put("replaces", c.replaces);
            if (c.hold) row.put("hold", true);
            ctrlList.add(row);
        }
        List<Map<String, Object>> linkList = new ArrayList<>(links.size());
        for (PhoneLink l : links) {
            List<Map<String, Object>> entryList = new ArrayList<>(l.entries.size());
            for (Entry e : l.entries) {
                Map<String, Object> row = Json.fields(
                        "id", e.id,
                        "card_id", e.cardId,
                        "seq", e.seq,
                        "exp", e.exp,
                        "state", e.state,
                        "reply", e.reply,
                        "reason", e.reason,
                        "at", e.at,
                        "got", e.got,
                        "sealed_out", e.sealedOut,
                        "order", e.createdOrder);
                if (e.req != null) {
                    row.put("req", Json.fields("method", e.req.method, "path", e.req.path, "body", e.req.body));
                }
                entryList.add(row);
            }
            linkList.add(Json.fields(
                    "id", l.id,
                    "owner", l.ownerId,
                    "key", l.keyB64,
                    "secret_hash", l.secretHash,
                    "top", l.top,
                    "seq", l.seq,
                    "entries", entryList));
        }
        Map<String, Object> doc = Json.fields(
                "v", 1,
                "enabled", enabled,
                "active_server", activeServer,
                "box_id", boxId,
                "box_key", boxKey,
                "box", box,
                "box_server", boxServer,
                "create_started", createStarted,
                "paid_through", paidThrough,
                "pass", pass,
                "ticket", ticket,
                "off_pass", offPass,
                "off_ticket", offTicket,
                "plan_ended", planEnded,
                "next_daily_check", nextDailyCheckSec,
                "pending_pass", pendingPass,
                "pending_off", pendingOff,
                "next_order", nextOrder,
                "controls", ctrlList,
                "links", linkList);
        if (plan != null) {
            doc.put("plan", Json.fields("sub", plan.sub, "iat", plan.iat, "end", plan.end));
        }
        return Json.stringify(doc);
    }

    @SuppressWarnings("unchecked")
    private LoadResult loadFromJson(String raw, boolean startup) {
        final Map<String, Object> doc;
        try {
            doc = Json.parse(raw);
            if (!(doc.get("v") instanceof Number) || ((Number) doc.get("v")).intValue() != 1) {
                return new LoadResult(false, false);
            }
        } catch (RuntimeException bad) {
            return new LoadResult(false, false);
        }
        boolean dropped = false;
        resetAllLocked();
        enabled = Boolean.TRUE.equals(doc.get("enabled"));
        activeServer = safeOptString(doc.get("active_server"));
        boxId = safeOptString(doc.get("box_id"));
        boxKey = safeOptString(doc.get("box_key"));
        String loadedBox = safeOptString(doc.get("box"));
        if (loadedBox != null) {
            if (AwaySeal.validBox(boxId, loadedBox)) {
                box = loadedBox;
            } else {
                box = null;
                dropped = true;
            }
        }
        boxServer = safeOptString(doc.get("box_server"));
        createStarted = Boolean.TRUE.equals(doc.get("create_started"));
        paidThrough = safeOptLong(doc.get("paid_through"));
        pass = safeOptString(doc.get("pass"));
        ticket = safeOptString(doc.get("ticket"));
        offPass = safeOptString(doc.get("off_pass"));
        offTicket = safeOptString(doc.get("off_ticket"));
        planEnded = Boolean.TRUE.equals(doc.get("plan_ended"));
        nextDailyCheckSec = safeOptLong(doc.get("next_daily_check"));
        pendingPass = Boolean.TRUE.equals(doc.get("pending_pass"));
        pendingOff = Boolean.TRUE.equals(doc.get("pending_off"));
        nextOrder = safeOptLong(doc.get("next_order"));
        if (doc.get("plan") instanceof Map) {
            try {
                Map<String, Object> p = (Map<String, Object>) doc.get("plan");
                String sub = reqString(p.get("sub"));
                long iat = reqLong(p.get("iat"));
                long end = reqLong(p.get("end"));
                if (AwaySeal.isId(sub) && iat > 0 && end > 0) {
                    plan = new AwaySeal.Plan(sub, iat, end);
                } else {
                    dropped = true;
                }
            } catch (RuntimeException badPlan) {
                dropped = true;
            }
        } else if (doc.get("plan") != null) {
            dropped = true;
        }
        if (doc.get("controls") instanceof List) {
            int activeUnlinks = 0;
            for (Object item : (List<?>) doc.get("controls")) {
                if (!(item instanceof Map)) { dropped = true; continue; }
                try {
                    Map<String, Object> c = (Map<String, Object>) item;
                    String type = reqString(c.get("t"));
                    String link = reqString(c.get("link"));
                    boolean hold = Boolean.TRUE.equals(c.get("hold"));
                    if ("link".equals(type)) {
                        if (startup) {
                            // B10: any in-flight link on restart never answered the phone; drop link control.
                            dropped = true;
                            continue;
                        }
                        controls.add(new PendingControl(type, link, optString(c.get("secret_hash")), optString(c.get("replaces")), false));
                    } else if ("unlink".equals(type)) {
                        if (!AwaySeal.validLinkId(link)) { dropped = true; continue; }
                        boolean effectiveHold = startup ? false : hold;
                        if (startup && hold) dropped = true; // activate crash-recovery unlink on restart
                        boolean dup = false;
                        for (PendingControl existing : controls) {
                            if ("unlink".equals(existing.type) && link.equals(existing.link)) {
                                if (!effectiveHold) existing.hold = false;
                                dup = true;
                                break;
                            }
                        }
                        if (dup) { dropped = true; continue; }
                        if (!effectiveHold && activeUnlinks >= MAX_PENDING_UNLINKS) { dropped = true; continue; }
                        if (!effectiveHold) activeUnlinks++;
                        controls.add(new PendingControl(type, link, null, null, effectiveHold));
                    } else {
                        dropped = true;
                    }
                } catch (RuntimeException badCtrl) {
                    dropped = true;
                }
            }
        } else if (doc.get("controls") != null) {
            dropped = true;
        }
        if (doc.get("links") instanceof List) {
            for (Object item : (List<?>) doc.get("links")) {
                if (!(item instanceof Map)) { dropped = true; continue; }
                try {
                    Map<String, Object> l = (Map<String, Object>) item;
                    String lid = reqString(l.get("id"));
                    String keyB64 = reqString(l.get("key"));
                    String sh = reqString(l.get("secret_hash"));
                    if (startup && !AwaySeal.validLinkId(lid)) { dropped = true; continue; }
                    PhoneLink pl = new PhoneLink(lid, optString(l.get("owner")), keyB64, sh);
                    if (pl.key.length != 32) { dropped = true; continue; }
                    pl.top = reqLong(l.get("top"));
                    pl.seq = reqLong(l.get("seq"));
                    if (l.get("entries") instanceof List) {
                        for (Object eObj : (List<?>) l.get("entries")) {
                            if (!(eObj instanceof Map)) { dropped = true; continue; }
                            try {
                                Map<String, Object> em = (Map<String, Object>) eObj;
                                String id = reqString(em.get("id"));
                                String cardId = optString(em.get("card_id"));
                                String st = reqString(em.get("state"));
                                if (!AwaySeal.STATES.contains(st)) { dropped = true; continue; }
                                Entry e = new Entry(id, cardId == null ? id : cardId,
                                        reqLong(em.get("seq")), reqLong(em.get("exp")), safeOptLong(em.get("order")));
                                e.state = st;
                                e.reply = safeOptString(em.get("reply"));
                                e.reason = safeOptString(em.get("reason"));
                                e.at = reqLong(em.get("at"));
                                e.got = Boolean.TRUE.equals(em.get("got"));
                                e.sealedOut = e.got ? null : safeOptString(em.get("sealed_out"));
                                if (em.get("req") instanceof Map) {
                                    Map<String, Object> rm = (Map<String, Object>) em.get("req");
                                    if (rm.get("body") instanceof Map) {
                                        e.req = new Req(reqString(rm.get("method")), reqString(rm.get("path")),
                                                (Map<String, Object>) rm.get("body"));
                                    }
                                }
                                pl.entries.add(e);
                            } catch (RuntimeException badEntry) {
                                dropped = true;
                            }
                        }
                    }
                    links.add(pl);
                } catch (RuntimeException badLink) {
                    dropped = true;
                }
            }
        } else if (doc.get("links") != null) {
            dropped = true;
        }
        return new LoadResult(true, dropped);
    }

    private static String safeOptString(Object v) {
        return v instanceof String ? (String) v : null;
    }

    private static long safeOptLong(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private static String optString(Object v) {
        if (v == null) return null;
        if (v instanceof String) return (String) v;
        throw new IllegalArgumentException("string");
    }

    private static String reqString(Object v) {
        if (v instanceof String) return (String) v;
        throw new IllegalArgumentException("string");
    }

    private static long optLong(Object v) {
        if (v == null) return 0;
        return reqLong(v);
    }

    private static long reqLong(Object v) {
        if (!(v instanceof Number)) throw new IllegalArgumentException("number");
        return ((Number) v).longValue();
    }
}
