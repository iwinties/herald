package co.tbrkr.herald;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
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
    private static final long MAX_CARD_MONO_SPAN = 25L * 3600L;
    private static final long MAX_PLAN_MONO_SPAN = 400L * AwaySeal.DAY;
    static final long MIN_SANE_EPOCH = 1577836800L; // 2020-01-01T00:00:00Z
    static final long SOFT_STORE_BYTES = 6L * 1024L * 1024L;
    static final long RESUME_STORE_BYTES = SOFT_STORE_BYTES - 1024L * 1024L;
    static final long MAX_STORE_BYTES = 8L * 1024L * 1024L;

    private static final class StoreLimitExceededException extends IOException {
        StoreLimitExceededException() { super("away store exceeds size limit"); }
    }

    interface Store {
        /**
         * Reads persisted JSON, or null when there is certainly no store file. Throws when the file cannot be
         * read now: the disk can come up late, so this says nothing about what the file holds.
         */
        String load() throws IOException;
        /** Persists JSON atomically; throws IOException on failure. */
        void save(String json) throws IOException;
        /** Optional: puts aside an unreadable/corrupt store file so Herald starts clean. */
        default void putAside() {}
        /** Optional: deletes what is left of older stores (one put aside, writes that were cut off). */
        default void sweep() {}
    }

    /**
     * File-backed Store for `away.json` in [dir] with atomic rename and an 8 MB pre-read length
     * guard (E6). Pure Java so JVM tests exercise the exact path HeraldService uses at startup.
     */
    static Store fileStore(File dir, Consumer<String> log) {
        Consumer<String> logger = log == null ? msg -> {} : log;
        File awayFile = new File(dir, "away.json");
        return new Store() {
            @Override public String load() throws IOException {
                // File.exists() also says no when the look at the file fails.
                if (Files.notExists(awayFile.toPath())) return null;
                BasicFileAttributes found = Files.readAttributes(awayFile.toPath(), BasicFileAttributes.class);
                if (!found.isRegularFile() || found.size() > MAX_STORE_BYTES) {
                    logger.accept("away: oversized or irregular store put aside");
                    putAside();
                    return null;
                }
                byte[] bytes = Files.readAllBytes(awayFile.toPath());
                if (bytes.length > MAX_STORE_BYTES) {
                    logger.accept("away: oversized store put aside");
                    putAside();
                    return null;
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
            @Override public synchronized void sweep() {
                deleteFileOrDir(new File(dir, "away.json.corrupt"));
                File[] cutOff = dir.listFiles((where, name) -> name.startsWith("away-") && name.endsWith(".tmp"));
                if (cutOff != null) for (File file : cutOff) file.delete();
            }
            @Override public void putAside() {
                if (!awayFile.exists()) return;
                File aside = new File(dir, "away.json.corrupt");
                deleteFileOrDir(aside);
                if (!awayFile.renameTo(aside)) deleteFileOrDir(awayFile);
            }
            @Override public synchronized void save(String json) throws IOException {
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_STORE_BYTES) {
                    throw new IOException("away store exceeds size limit");
                }
                File tmp = File.createTempFile("away-", ".tmp", dir);
                try {
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(bytes);
                        fos.getFD().sync();
                    }
                    if (!tmp.renameTo(awayFile)) {
                        throw new IOException("away store rename failed");
                    }
                } finally {
                    if (tmp.exists()) tmp.delete();
                }
            }
        };
    }

    private static void deleteFileOrDir(File target) {
        if (!target.exists()) return;
        File[] children = target.isDirectory() ? target.listFiles() : null;
        if (children != null) {
            for (File child : children) deleteFileOrDir(child);
        }
        target.delete();
    }

    interface Sender {
        /** Sends one JSON frame on the live socket. Returns true if written, false if offline. */
        boolean send(String frameJson);
        /** F1: closes the active line once so the normal reconnect brings messages held back at the store limit. */
        default void askAgain() {}
        /** K7: breaks a 401 hourly wait immediately when a newer pass is accepted. */
        default void onPassAccepted() {}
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
        long monoExpireAt = Long.MIN_VALUE;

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
        boolean persisted;       // true once written to disk (allows emergency abort unlink even if later save fails)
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
        final boolean offPassExpired;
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
                    boolean storedPassExpired, boolean offPassExpired, String boxId, String boxKey, String box, String boxServer,
                    String pass, String ticket, String offPass, String offTicket,
                    AwaySeal.Plan plan, long paidThrough, long nextDailyCheckSec, List<Map<String, Object>> links) {
            this.enabled = enabled;
            this.pendingOff = pendingOff;
            this.planEnded = planEnded;
            this.createStarted = createStarted;
            this.storedPassExpired = storedPassExpired;
            this.offPassExpired = offPassExpired;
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
    private final LongSupplier monoClock;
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
    private boolean serverEndedPlan;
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
    private long lastStoreBytes;
    private long unsavedAddedBytes;
    private boolean heldBack;
    private boolean storeMaybeDirty;
    private boolean clockStartupPending;
    /** away.json could not be read yet: nothing is known, nothing is written, and it is read again each minute. */
    private boolean storeUnknown;
    private long planMonoEnd = Long.MIN_VALUE;

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, boolean useWorkerThread) {
        this(board, auth, store, clock, clock, screenOn, tvName, () -> "http://127.0.0.1", AwayKeys::forServer, null, useWorkerThread);
    }

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, Supplier<String> serverUrl,
              java.util.function.Function<String, AwayKeys.Trust> trustLookup, boolean useWorkerThread) {
        this(board, auth, store, clock, clock, screenOn, tvName, serverUrl, trustLookup, null, useWorkerThread);
    }

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, BooleanSupplier screenOn,
              Supplier<String> tvName, Supplier<String> serverUrl,
              java.util.function.Function<String, AwayKeys.Trust> trustLookup,
              Consumer<String> log, boolean useWorkerThread) {
        this(board, auth, store, clock, clock, screenOn, tvName, serverUrl, trustLookup, log, useWorkerThread);
    }

    AwayInbox(CardBoard board, Auth auth, Store store, LongSupplier clock, LongSupplier monoClock,
              BooleanSupplier screenOn, Supplier<String> tvName, Supplier<String> serverUrl,
              java.util.function.Function<String, AwayKeys.Trust> trustLookup,
              Consumer<String> log, boolean useWorkerThread) {
        this.board = board;
        this.auth = auth;
        this.store = store;
        this.clock = clock;
        this.monoClock = monoClock == null ? clock : monoClock;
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
        // A late load runs while phones already ask, so it keeps every other write out.
        synchronized (saveLock) { load(); }
    }

    private void load() {
        String raw = null;
        try {
            raw = store.load();
        } catch (IOException | RuntimeException unreadable) {
            log.accept("away: unreadable store " + unreadable.getClass().getSimpleName());
            synchronized (board) { storeUnknown = true; }
            return;
        }
        long rawBytes = raw == null ? 0 : utf8ByteLength(raw);
        if (rawBytes > MAX_STORE_BYTES) {
            log.accept("away: oversized store put aside");
            try { store.putAside(); } catch (RuntimeException ignored) {}
            raw = null;
        }
        if (raw == null || raw.trim().isEmpty()) {
            synchronized (board) { storeUnknown = false; }
            return;
        }

        String currentUrl = serverUrl.get();
        boolean needWorker;
        boolean needSave;
        boolean putAside = false;
        boolean off;
        synchronized (board) {
            LoadResult lr = loadFromJson(raw, true);
            storeUnknown = false;
            if (!lr.ok) {
                resetAllLocked();
                hasState = false;
                updateActiveOrStoredLocked();
                putAside = true;
                needSave = false;
                needWorker = false;
            } else {
                hasState = true;
                lastStoreBytes = rawBytes;
                unsavedAddedBytes = 0;
                long before = stateVersion;
                if (lr.droppedInvalid) stateVersion++;
                reconcileStartupLocked(clock.getAsLong(), currentUrl);
                if (stateVersion == before) savedVersion = stateVersion;
                updateActiveOrStoredLocked();
                needSave = savedVersion < stateVersion;
                needWorker = enabled || pendingOff || plan != null || hasPendingControlLocked() || hasUnsentAnswersLocked();
            }
            off = !enabled;
        }
        if (putAside) {
            log.accept("away: corrupt store put aside");
            try { store.putAside(); } catch (RuntimeException ignored) {}
            return;
        }
        if (off) sweepStore();
        if (needSave) saveBestEffort();
        if (needWorker) ensureWorker();
    }

    private void sweepStore() {
        try { store.sweep(); } catch (RuntimeException ignored) {}
    }

    private boolean storeUnknown() {
        synchronized (board) { return storeUnknown; }
    }

    private void requireStoreLocked() {
        if (storeUnknown) throw new Api.Failure(500, "away store failed");
    }

    /** Stops the inbox worker thread cleanly if it was started, flushing any final unsaved state. */
    void close() {
        closed = true;
        wake.release();
        Thread t = worker;
        if (t != null) {
            try { t.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (t.isAlive()) {
                t.interrupt();
                try { t.join(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
        // No. 6: flush any remaining unsaved state (e.g. a button press just before close) if worker
        // did not run or exited before the final mutation arrived. Dormant inboxes do no I/O.
        if ((t == null || !t.isAlive()) && (activeOrStored || storeMaybeDirty)) {
            try {
                applyRemovedPhonesOnly();
                persistIfDirty();
            } catch (RuntimeException unexpected) {
                log.accept("away: close save error " + unexpected.getClass().getSimpleName());
            }
        }
    }

    private void applyRemovedPhonesOnly() {
        String removedOwner;
        while ((removedOwner = removedPhones.poll()) != null) {
            synchronized (board) {
                endPhoneLinkLocked(removedOwner, true);
            }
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
                if (closed) break;
                workerIdle = false;
                drain();
            } catch (InterruptedException stop) {
                if (closed) break;
            } catch (RuntimeException unexpected) {
                log.accept("away: inbox error " + unexpected.getClass().getSimpleName());
            }
        }
        // No. 6: one last save off the main thread before exiting so a recent button press is never lost.
        try {
            applyRemovedPhonesOnly();
            persistIfDirty();
        } catch (RuntimeException unexpected) {
            log.accept("away: inbox close save error " + unexpected.getClass().getSimpleName());
        }
        workerIdle = true;
    }

    /** Runs all pending settings checks, removals, saves, sends, and card offers until settled (or save fails). */
    void drain() {
        while (!closed) {
            if (storeUnknown()) {
                start();
                if (storeUnknown()) return;
                sender.wakeLink();
            }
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

            // 2. Persist state if dirty. Nothing unsaved may be sent or shown; only an already-persisted
            // abort/crash-recovery unlink (D4) may still go out if storage remains full.
            if (!persistIfDirty()) {
                sendPendingFrames();
                return;
            }

            // 3. Send pending frames now that state is saved (verified under board lock).
            boolean sentAny = sendPendingFrames();

            // 4. Offer waiting cards when screen is on.
            boolean offeredAny = offerOneWaitingCard();

            if (!didSettings && !didRemoval && !sentAny && !offeredAny
                    && removedPhones.isEmpty() && !settingsCheckPending.get()) {
                boolean settled;
                boolean askAgain = false;
                boolean wakeEnded;
                synchronized (board) {
                    settled = savedVersion == stateVersion && !storeMaybeDirty;
                    // After the plan's end the line is closed and sleeps until the daily look. A saved answer wakes it.
                    wakeEnded = settled && !connected && enabled && planEnded && box != null
                            && (pendingPass || hasPendingControlLocked() || hasUnsentAnswersLocked());
                    if (settled && heldBack && lastStoreBytes + unsavedAddedBytes < RESUME_STORE_BYTES) {
                        heldBack = false;
                        askAgain = connected;
                    }
                }
                if (askAgain) sender.askAgain();
                if (wakeEnded) sender.wakeLink();
                if (settled) return;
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
                    settled = savedVersion == stateVersion && !storeMaybeDirty && pendingAcks.isEmpty();
                }
                if (settled) {
                    Thread.sleep(10);
                    if (workerIdle && removedPhones.isEmpty() && !settingsCheckPending.get() && wake.availablePermits() == 0) return;
                }
            }
            Thread.sleep(10);
        }
    }

    /** E6: exact UTF-8 byte length of the already-built save text (single pass, zero allocation). */
    private static long utf8ByteLength(String s) {
        int n = s.length();
        long bytes = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c < 0x80) bytes++;
            else if (c < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private boolean storeAtSoftLimitLocked() {
        return lastStoreBytes + unsavedAddedBytes >= SOFT_STORE_BYTES;
    }

    /** E6: refuses to write any snapshot above MAX_STORE_BYTES (8 MB) so the store never outgrows its reader. */
    private long saveMeasured(String json) throws IOException {
        long bytes = utf8ByteLength(json);
        if (bytes > MAX_STORE_BYTES) {
            log.accept("away: store write refused (over 8 MB)");
            throw new StoreLimitExceededException();
        }
        store.save(json);
        return bytes;
    }

    private boolean persistIfDirty() {
        synchronized (saveLock) {
            String snapshot;
            long version;
            long addedBeforeSave;
            List<PendingControl> written;
            synchronized (board) {
                if (savedVersion >= stateVersion && !storeMaybeDirty) return true;
                if (!hasState && !storeMaybeDirty) return true;
                snapshot = toJsonLocked();
                version = stateVersion;
                addedBeforeSave = unsavedAddedBytes;
                written = new ArrayList<>(controls);
            }
            long bytes = utf8ByteLength(snapshot);
            if (bytes > MAX_STORE_BYTES) {
                log.accept("away: store write refused (over 8 MB)");
                synchronized (board) {
                    if (bytes > lastStoreBytes) lastStoreBytes = bytes;
                }
                return false;
            }
            try {
                store.save(snapshot);
            } catch (IOException failed) {
                return false;
            }
            synchronized (board) {
                lastStoreBytes = bytes;
                unsavedAddedBytes = Math.max(0L, unsavedAddedBytes - addedBeforeSave);
                if (version > savedVersion) savedVersion = version;
                if (version == stateVersion) storeMaybeDirty = false;
                for (PendingControl c : written) c.persisted = true;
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
            if (!connected) return false;
            long gen = socketGen;
            boolean dirty = savedVersion < stateVersion || storeMaybeDirty;
            if (dirty) {
                // D4: never send unsaved state, EXCEPT an abort/crash-recovery unlink whose held
                // copy is already durable on disk (frees server slot in the same run if storage stays full).
                if (!pendingOff) {
                    for (PendingControl ctrl : controls) {
                        if ("unlink".equals(ctrl.type) && !ctrl.hold && ctrl.persisted && ctrl.sentGen < gen) {
                            Map<String, Object> frame = Json.fields("t", "unlink", "link", ctrl.link);
                            batch.add(new FrameToSend(Json.stringify(frame), () -> ctrl.sentGen = gen));
                        }
                    }
                }
            } else if (pendingOff) {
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
            if (!clockSane(now)) return false;
            long before = stateVersion;
            boolean startupChanged = finishClockStartupIfSaneLocked(now);
            tvTimeAllLocked(now);
            endedByClock = checkClockPlanEndLocked(now) || (startupChanged && planEnded);
            if (stateVersion != before) {
                // save first before offering
                linkId = null;
                msgId = null;
                cardId = null;
                client = null;
                req = null;
                exp = 0;
            } else if (!enabled || planEnded || pendingOff || savedVersion < stateVersion || storeMaybeDirty) {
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
        if (planClockExpiredLocked(clock.getAsLong())) return false;
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if (cardId.equals(e.cardId)) {
                    return "waiting".equals(e.state) || "shown".equals(e.state);
                }
            }
        }
        return false;
    }

    @Override public long elapsedMs() { return monoClock.getAsLong() * 1000L; }

    @Override public boolean expired(String cardId, long showBefore, long wallNowSec) {
        if (!clockSane(wallNowSec)) return false;
        if (cardId != null) {
            for (PhoneLink link : links) {
                for (Entry e : link.entries) {
                    if (cardId.equals(e.cardId)) {
                        return entryExpiredLocked(e, wallNowSec);
                    }
                }
            }
        }
        return wallNowSec >= showBefore;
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
                    if (planEnded || planClockExpiredLocked(clock.getAsLong())) {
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
        boolean wakeLinkNow;
        boolean wakeWorkerNow;
        synchronized (board) {
            if (!hasState) return;
            long now = clock.getAsLong();
            if (!clockSane(now)) {
                wakeLinkNow = false;
                wakeWorkerNow = false;
            } else {
                boolean startupChanged = finishClockStartupIfSaneLocked(now);
                wakeLinkNow = checkClockPlanEndLocked(now) || (startupChanged && planEnded);
                offerEpoch++;
                wakeWorkerNow = true;
            }
        }
        if (wakeWorkerNow) wakeWorker();
        if (wakeLinkNow) sender.wakeLink();
    }

    /** Called once a minute from HeraldService's existing tick (no separate timer). */
    void tick() {
        if (storeUnknown()) { wakeWorker(); return; }
        boolean shouldWake;
        boolean wakeLinkNow;
        synchronized (board) {
            if (!hasState) return;
            long now = clock.getAsLong();
            if (!clockSane(now)) {
                shouldWake = connected && (savedVersion < stateVersion || storeMaybeDirty || hasUnsentAnswersLocked());
                wakeLinkNow = false;
            } else {
                long before = stateVersion;
                boolean startupChanged = finishClockStartupIfSaneLocked(now);
                tvTimeAllLocked(now);
                boolean clockPlanChanged = checkClockPlanEndLocked(now) || (startupChanged && planEnded);
                offerEpoch++;
                boolean wakeDaily = isDailyCheckDueLocked(now);
                wakeLinkNow = clockPlanChanged || wakeDaily;
                shouldWake = stateVersion != before || (enabled && !planEnded && !pendingOff && screenOn.getAsBoolean() && hasWaitingLocked())
                        || (connected && (savedVersion < stateVersion || storeMaybeDirty || hasUnsentAnswersLocked()));
            }
        }
        if (shouldWake) wakeWorker();
        if (wakeLinkNow) sender.wakeLink();
    }

    private boolean isDailyCheckDueLocked(long now) {
        if (!clockSane(now)) return false;
        // D1: a next look more than one day away (e.g. saved while clock was far ahead) counts as due.
        return enabled && planEnded && !pendingOff && box != null
                && (nextDailyCheckSec <= 0 || now >= nextDailyCheckSec || nextDailyCheckSec - now > AwaySeal.DAY);
    }

    boolean dailyCheckDue(long now) {
        synchronized (board) {
            return isDailyCheckDueLocked(now);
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
            heldBack = false;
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
        boolean saved = persistIfDirty();
        boolean shouldCleanup = false;
        synchronized (board) {
            if (saved && (enabled || pendingOff)) return true;
            if (!enabled && !pendingOff && box == null) {
                // F3: first "on" failed to save while createStarted was written; drop the unused box name.
                createStarted = false;
                boxServer = null;
                boxId = null;
                boxKey = null;
                stateVersion++;
                updateActiveOrStoredLocked();
                shouldCleanup = true;
            }
        }
        if (shouldCleanup) {
            if (!persistIfDirty()) wakeWorker();
        }
        return false;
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
        boolean stateChanged;
        synchronized (board) {
            long beforeVersion = stateVersion;
            long now = clock.getAsLong();
            boolean sane = clockSane(now);
            if (sane) {
                boolean startupChanged = finishClockStartupIfSaneLocked(now);
                tvTimeAllLocked(now);
                endedByClock = checkClockPlanEndLocked(now) || (startupChanged && planEnded);
            } else {
                endedByClock = false;
            }
            if (storeAtSoftLimitLocked()) {
                // F1 / E6: at SOFT_STORE_BYTES (6 MB), still let a cancel for a known card through;
                // refuse everything else silently (no ack, line stays open) and remember to reconnect once room frees.
                ack = cancelOfKnownCardLocked(linkId, outerId, sealed, now, sane);
                if (ack == null) heldBack = true;
            } else {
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
                            ack = tvCancelLocked(link, msg.id, msg.exp, msg.cancelId, msg.cancelSeq, now, sane);
                        } else {
                            String refused = null;
                            if (planEnded || planClockExpiredLocked(now)) refused = "plan_ended";
                            else if (!AwaySeal.allowed(msg.method, msg.path, msg.body)) refused = "not_allowed_from_away";
                            Req req = refused == null ? new Req(msg.method, msg.path, msg.body) : null;
                            ack = tvMessageLocked(link, msg.id, msg.seq, msg.exp, refused, req, now, json.length(), sane);
                        }
                    }
                }
            }
            if (ack != null) {
                pendingAcks.add(ack);
                offerEpoch++;
            }
            stateChanged = stateVersion != beforeVersion;
        }
        if (ack != null || endedByClock || stateChanged) wakeWorker();
        if (endedByClock) sender.wakeLink();
        return ack;
    }

    /** F1: at the soft store limit, still honors a cancel targeting a card already stored on this link. */
    private Ack cancelOfKnownCardLocked(String linkId, String outerId, String sealed, long now, boolean enforceTime) {
        PhoneLink link = findLinkLocked(linkId);
        if (link == null) return null;
        String json;
        try {
            json = AwaySeal.open(link.key, boxId, link.id, "up", sealed);
        } catch (IllegalArgumentException bad) {
            return null;
        }
        if (json == null) return null;
        AwaySeal.UpMessage msg = AwaySeal.parseUp(json);
        if (msg == null || !msg.isCancel() || !msg.id.equals(outerId)) return null;
        if (findEntryLocked(link, msg.cancelId) == null) return null;
        return tvCancelLocked(link, msg.id, msg.exp, msg.cancelId, msg.cancelSeq, now, enforceTime);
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
                setPlanLocked(incoming, now);
                if (paid > 0) paidThrough = paid;
                planEnded = clockSane(now) && through <= now;
                serverEndedPlan = false;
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
                boolean nextEnded = clockSane(now) && through <= now;
                boolean nextServerEnded = nextEnded && serverEndedPlan;
                long nextDaily = nextEnded ? (planEnded && nextDailyCheckSec > 0 && nextDailyCheckSec - now <= AwaySeal.DAY ? nextDailyCheckSec : now + AwaySeal.DAY) : 0;
                boolean same = plan.end == through && paidThrough == nextPaid
                        && planEnded == nextEnded && serverEndedPlan == nextServerEnded
                        && !pendingPass && nextDailyCheckSec == nextDaily;
                if (!same) {
                    boolean wasEnded = planEnded;
                    setPlanLocked(incoming, now);
                    paidThrough = nextPaid;
                    pendingPass = false;
                    planEnded = nextEnded;
                    serverEndedPlan = nextServerEnded;
                    nextDailyCheckSec = nextDaily;
                    if (planEnded && !wasEnded) tvPlanEndsAllLocked();
                    stateVersion++;
                    changed = true;
                }
            } else {
                AwaySeal.Plan stored = planEnded ? new AwaySeal.Plan(plan.sub, plan.iat, Math.min(plan.end, now)) : plan;
                if (AwaySeal.passCounts(stored, incoming, now)) {
                    setPlanLocked(incoming, now);
                    if (paid > 0) paidThrough = paid;
                    planEnded = false;
                    serverEndedPlan = false;
                    nextDailyCheckSec = 0;
                    pendingPass = false;
                    stateVersion++;
                    changed = true;
                } else if (pass != null && ticket != null && !planEnded && !planClockExpiredLocked(now)) {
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
                serverEndedPlan = true;
                nextDailyCheckSec = now + AwaySeal.DAY;
                if (!planEnded) {
                    planEnded = true;
                    tvPlanEndsAllLocked();
                    endedNow = true;
                }
                stateVersion++;
            } else if (planEnded && (plan == null || plan.sub.equals(sub))) {
                serverEndedPlan = true;
                nextDailyCheckSec = now + AwaySeal.DAY;
                stateVersion++;
            } else if (pass != null && ticket != null && plan != null && !planEnded && !planClockExpiredLocked(now)) {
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
        boolean clockChanged;
        synchronized (board) {
            long now = clock.getAsLong();
            boolean startupChanged = finishClockStartupIfSaneLocked(now);
            clockChanged = checkClockPlanEndLocked(now) || (startupChanged && planEnded);
            String st = stateLocked(now);
            String rsn = storeUnknown ? "service_off" : "unavailable".equals(st) ? unavailableReason : null;
            Long through = (plan == null || paidThrough <= 0) ? null : paidThrough;
            summary = Json.fields("state", st, "reason", rsn, "paid_through", through);
        }
        if (clockChanged) {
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
        return rawPassExpired(pass, now);
    }

    private static boolean rawPassExpired(String rawPass, long now) {
        if (rawPass == null) return true;
        AwaySeal.PassClaims c = AwaySeal.parsePass(rawPass);
        if (c == null) return true;
        if (!clockSane(now)) return false;
        return c.exp <= now;
    }

    private String stateLocked(long now) {
        // Not "off": both phone apps delete their link and its messages when they read that.
        if (storeUnknown) return "unavailable";
        if (!enabled) return "off";
        if (planEnded || planClockExpiredLocked(now)) return "ended";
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
            String offCreatePass = offPass != null ? offPass : pass;
            return new BoxSnapshot(enabled, pendingOff, planEnded, createStarted,
                    passExpiredLocked(now), rawPassExpired(offCreatePass, now),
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
     * D3: Persists a mutation performed under saveLock -> board. On IOException, runs ONLY the
     * caller's surgical undoOwnFieldsLocked (never reloading the whole JSON or reverting other
     * threads' links, card states, or Auth removals), then re-checks Auth so removed phones stay gone.
     */
    private void commitOrUndoLocked(String nextJson, long nextVersion, boolean priorHasState,
                                    long priorVersion, long addedBeforeSave, List<PendingControl> written,
                                    Runnable undoOwnFieldsLocked, Runnable onSavedLocked) {
        long writtenBytes;
        try {
            writtenBytes = saveMeasured(nextJson);
        } catch (IOException failed) {
            boolean needWorkerRetry = false;
            boolean diskMayHaveChanged = !(failed instanceof StoreLimitExceededException);
            synchronized (board) {
                undoOwnFieldsLocked.run();
                boolean pruned = pruneRemovedPhonesLocked();
                if (stateVersion == nextVersion && !pruned) {
                    hasState = priorHasState;
                    if (diskMayHaveChanged) {
                        // K3: store.save may have replaced away.json before throwing; force a rewrite
                        // of the rolled-back memory state so memory and disk cannot stay diverged.
                        storeMaybeDirty = true;
                        stateVersion++;
                        needWorkerRetry = true;
                    } else {
                        stateVersion = priorVersion;
                        if (savedVersion > priorVersion) savedVersion = priorVersion;
                    }
                } else {
                    // Another thread mutated links/entries/removals while save ran: preserve those
                    // changes and leave state dirty so the worker retries saving them.
                    if (diskMayHaveChanged) storeMaybeDirty = true;
                    stateVersion++;
                    needWorkerRetry = true;
                }
                updateActiveOrStoredLocked();
            }
            if (needWorkerRetry) wakeWorker();
            throw new Api.Failure(500, "away store failed");
        }
        boolean needResave;
        synchronized (board) {
            lastStoreBytes = writtenBytes;
            unsavedAddedBytes = Math.max(0L, unsavedAddedBytes - addedBeforeSave);
            for (PendingControl c : written) c.persisted = true;
            if (onSavedLocked != null) onSavedLocked.run();
            if (stateVersion == nextVersion) {
                if (nextVersion > savedVersion) savedVersion = nextVersion;
                storeMaybeDirty = false;
                needResave = false;
            } else {
                needResave = true;
            }
        }
        if (needResave) {
            if (!persistIfDirty()) wakeWorker();
        }
    }

    private boolean pruneRemovedPhonesLocked() {
        if (auth == null) return false;
        boolean pruned = false;
        for (PhoneLink l : new ArrayList<>(links)) {
            if (findPairedClient(l.ownerId) == null) {
                removeLinkLocked(l, true);
                pruned = true;
            }
        }
        return pruned;
    }

    long acceptPass(String rawPass, String rawTicket) {
        String currentUrl = serverUrl.get();
        if (!AwaySeal.passFrameFits(rawPass, rawTicket)) throw new Api.Failure(400, "bad pass");
        AwaySeal.PassClaims claims = verifyPassForServer(rawPass, currentUrl);
        if (claims == null || !AwaySeal.validTicket(rawTicket)) throw new Api.Failure(400, "bad pass");
        long resultThrough;
        synchronized (saveLock) {
            final AwaySeal.Plan prevPlan;
            final long prevPlanMonoEnd;
            final long prevPaidThrough;
            final String prevPass, prevTicket, prevActiveServer, prevUnavailable;
            final boolean prevPlanEnded, prevServerEnded, prevPendingPass, priorHasState;
            final long prevNextDailyCheck, prevPassSentGen, priorVersion, nextVersion, addedBeforeSave;
            final AwaySeal.Plan mine = claims.toPlan();
            final List<PendingControl> written;
            final String nextJson;
            synchronized (board) {
                requireStoreLocked();
                long now = clock.getAsLong();
                AwaySeal.Plan stored = plan == null ? null
                        : (planEnded ? new AwaySeal.Plan(plan.sub, plan.iat, Math.min(plan.end, now)) : plan);
                if (!AwaySeal.passCounts(stored, mine, now)) {
                    throw new Api.Failure(409, "not_taken");
                }
                prevPlan = plan;
                prevPlanMonoEnd = planMonoEnd;
                prevPaidThrough = paidThrough;
                prevPass = pass;
                prevTicket = ticket;
                prevActiveServer = activeServer;
                prevPlanEnded = planEnded;
                prevServerEnded = serverEndedPlan;
                prevNextDailyCheck = nextDailyCheckSec;
                prevUnavailable = unavailableReason;
                prevPendingPass = pendingPass;
                prevPassSentGen = passSentGen;
                priorHasState = hasState;
                priorVersion = stateVersion;

                setPlanLocked(mine, now);
                paidThrough = claims.paid;
                pass = rawPass;
                ticket = rawTicket;
                activeServer = currentUrl;
                planEnded = false;
                serverEndedPlan = false;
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
                addedBeforeSave = unsavedAddedBytes;
                written = new ArrayList<>(controls);
            }
            commitOrUndoLocked(nextJson, nextVersion, priorHasState, priorVersion, addedBeforeSave, written, () -> {
                if (!connected && unavailableReason == null) unavailableReason = prevUnavailable;
                if (pass != rawPass || plan != mine) return;
                plan = prevPlan;
                planMonoEnd = prevPlanMonoEnd;
                paidThrough = prevPaidThrough;
                pass = prevPass;
                ticket = prevTicket;
                activeServer = prevActiveServer;
                if (!planEnded) {
                    planEnded = prevPlanEnded;
                    serverEndedPlan = prevServerEnded;
                    nextDailyCheckSec = prevNextDailyCheck;
                }
                pendingPass = prevPendingPass;
                passSentGen = prevPassSentGen;
            }, null);
        }
        ensureWorker();
        wakeWorker();
        sender.onPassAccepted();
        sender.wakeLink();
        return resultThrough;
    }

    Map<String, Object> setEnabled(boolean on) {
        Map<String, Object> reply;
        boolean needWake;
        List<String> cardsToDrop = new ArrayList<>();
        synchronized (saveLock) {
            if (on) {
                final String prevBoxId, prevBoxKey, prevBox, prevBoxServer, prevUnavailable;
                final boolean prevCreateStarted, prevEnabled, prevPlanEnded, prevServerEnded, priorHasState;
                final boolean createdBox, clearedClockPlanEnd;
                final String myBoxId;
                final long prevNextDailyCheck, priorVersion, nextVersion, addedBeforeSave;
                final List<PendingControl> written;
                final String nextJson;
                synchronized (board) {
                    requireStoreLocked();
                    long now = clock.getAsLong();
                    prevBoxId = boxId;
                    prevBoxKey = boxKey;
                    prevBox = box;
                    prevCreateStarted = createStarted;
                    prevBoxServer = boxServer;
                    prevEnabled = enabled;
                    prevUnavailable = unavailableReason;
                    prevPlanEnded = planEnded;
                    prevServerEnded = serverEndedPlan;
                    prevNextDailyCheck = nextDailyCheckSec;
                    priorHasState = hasState;
                    priorVersion = stateVersion;

                    clearedClockPlanEnd = checkClockPlanEndLocked(now);
                    if (plan == null || planEnded || planClockExpiredLocked(now)) {
                        throw new Api.Failure(409, "no_pass");
                    }
                    if (!pendingOff && boxId == null) {
                        boxId = AwaySeal.randomBase64Url(16);
                        boxKey = AwaySeal.randomBase64Url(32);
                        box = null;
                        createStarted = false;
                        boxServer = null;
                        createdBox = true;
                        myBoxId = boxId;
                    } else {
                        createdBox = false;
                        myBoxId = null;
                    }
                    enabled = true;
                    unavailableReason = null;
                    hasState = true;
                    stateVersion++;
                    updateActiveOrStoredLocked();
                    nextVersion = stateVersion;
                    nextJson = toJsonLocked();
                    addedBeforeSave = unsavedAddedBytes;
                    written = new ArrayList<>(controls);
                    reply = Json.fields("ok", true, "state", stateLocked(now),
                            "paid_through", (plan == null || paidThrough <= 0) ? null : paidThrough);
                    needWake = true;
                }
                commitOrUndoLocked(nextJson, nextVersion, priorHasState, priorVersion, addedBeforeSave, written, () -> {
                    if (createdBox && myBoxId.equals(boxId) && box == null && !createStarted) {
                        boxId = prevBoxId;
                        boxKey = prevBoxKey;
                        box = prevBox;
                        createStarted = prevCreateStarted;
                        boxServer = prevBoxServer;
                    }
                    if (enabled) enabled = prevEnabled;
                    if (!enabled && !pendingOff && box == null && !createStarted) {
                        boxId = null;
                        boxKey = null;
                    }
                    if (!connected && unavailableReason == null) unavailableReason = prevUnavailable;
                    if (clearedClockPlanEnd && !planEnded && !serverEndedPlan) {
                        planEnded = prevPlanEnded;
                        serverEndedPlan = prevServerEnded;
                        nextDailyCheckSec = prevNextDailyCheck;
                    }
                }, null);
            } else {
                // D3 / E1: serialize target-off JSON WITHOUT mutating live links/entries before store.save
                // succeeds, and capture stateVersion so concurrent mutations during save are never counted as saved.
                String offJson = null;
                boolean plannedPendingOff = false;
                long offVersion = 0;
                long addedBeforeSave = 0;
                boolean mustSave;
                synchronized (board) {
                    requireStoreLocked();
                    mustSave = hasState;
                    if (mustSave) {
                        plannedPendingOff = box != null || createStarted;
                        offJson = toOffJsonLocked(plannedPendingOff);
                        offVersion = stateVersion;
                        addedBeforeSave = unsavedAddedBytes;
                    }
                }
                long writtenBytes = 0;
                if (mustSave) {
                    try {
                        writtenBytes = saveMeasured(offJson);
                    } catch (IOException failed) {
                        boolean needWakeWorker;
                        boolean diskMayHaveChanged = !(failed instanceof StoreLimitExceededException);
                        synchronized (board) {
                            boolean pruned = pruneRemovedPhonesLocked();
                            if (diskMayHaveChanged) {
                                storeMaybeDirty = true;
                                stateVersion++;
                            }
                            needWakeWorker = pruned || storeMaybeDirty || savedVersion < stateVersion;
                            updateActiveOrStoredLocked();
                        }
                        if (needWakeWorker) wakeWorker();
                        throw new Api.Failure(500, "away store failed");
                    }
                }
                boolean needResaveOff = false;
                synchronized (board) {
                    if (mustSave) {
                        lastStoreBytes = writtenBytes;
                        unsavedAddedBytes = Math.max(0L, unsavedAddedBytes - addedBeforeSave);
                    }
                    long now = clock.getAsLong();
                    for (PhoneLink l : links) {
                        for (Entry e : l.entries) {
                            if ("waiting".equals(e.state) || "shown".equals(e.state)) cardsToDrop.add(e.cardId);
                        }
                    }
                    links.clear();
                    controls.clear();
                    pendingReplacementUnlink = null;
                    pendingPass = false;
                    enabled = false;
                    unavailableReason = null;
                    boolean actualPendingOff = box != null || createStarted;
                    if (actualPendingOff) {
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
                        boolean untouched = stateVersion == offVersion;
                        stateVersion++;
                        if (mustSave && untouched && actualPendingOff == plannedPendingOff) {
                            savedVersion = stateVersion;
                            storeMaybeDirty = false;
                        } else {
                            needResaveOff = true;
                        }
                    }
                    updateActiveOrStoredLocked();
                    needWake = hasState;
                    reply = Json.fields("ok", true, "state", stateLocked(now),
                            "paid_through", (plan == null || paidThrough <= 0) ? null : paidThrough);
                }
                if (needResaveOff) saveBestEffort();
                sweepStore();
            }
        }
        if (!cardsToDrop.isEmpty()) {
            synchronized (board) {
                for (String cid : cardsToDrop) board.dropAway(cid, true);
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
            serverEndedPlan = false;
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
            planMonoEnd = Long.MIN_VALUE;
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
            requireStoreLocked();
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
            synchronized (board) { requireStoreLocked(); }
            final boolean priorHasState;
            final long priorVersion;
            final String nextJson;
            final long nextVersion;
            final long addedBeforeSave;
            final PreparedLink prep;
            final PendingControl linkCtrl;
            final PendingControl heldUnlinkCtrl;
            final List<PendingControl> written;
            synchronized (board) {
                long now = clock.getAsLong();
                if (!"on".equals(stateLocked(now))) throw new Api.Failure(409, "off");
                PhoneLink existing = findLinkByOwnerLocked(ownerId);
                if (existing == null && links.size() >= 8) throw new Api.Failure(429, "too_many_phones");
                if (pendingOff || box == null || !connected) throw new Api.Failure(503, "no_connection");
                if (existing == null && storeAtSoftLimitLocked()) throw new Api.Failure(500, "away store failed");
                priorHasState = hasState;
                priorVersion = stateVersion;

                String newId = AwaySeal.randomBase64Url(8);
                String newSecret = AwaySeal.randomBase64Url(32);
                String newSecretHash = AwaySeal.hashOf(newSecret);
                String newKey = AwaySeal.randomBase64Url(32);
                String replaces = existing == null ? null : existing.id;
                linkCtrl = new PendingControl("link", newId, newSecretHash, replaces, false);
                heldUnlinkCtrl = new PendingControl("unlink", newId, null, null, true);
                controls.add(linkCtrl);
                controls.add(heldUnlinkCtrl);
                hasState = true;
                stateVersion++;
                updateActiveOrStoredLocked();
                nextVersion = stateVersion;
                nextJson = toJsonLocked();
                addedBeforeSave = unsavedAddedBytes;
                written = new ArrayList<>(controls);
                prep = new PreparedLink(box, newId, newSecret, newSecretHash, newKey, replaces);
            }
            commitOrUndoLocked(nextJson, nextVersion, priorHasState, priorVersion, addedBeforeSave, written, () -> {
                controls.remove(linkCtrl);
                controls.remove(heldUnlinkCtrl);
            }, null);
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
            // E2 / E5: serialize target link state WITHOUT mutating live links/entries/controls before
            // store.save succeeds, so concurrent answers, DELETE, left, and Auth removals survive intact.
            boolean rejectOff = false;
            long baseVersion = 0;
            long rejectVersion = 0;
            long addedBeforeSave = 0;
            PhoneLink oldAtSnap = null;
            PhoneLink newLink = null;
            List<PendingControl> writtenControls = new ArrayList<>();
            boolean[] oldUnlinkWritten = {false};
            String nextJson;
            synchronized (board) {
                long now = clock.getAsLong();
                if (!"on".equals(stateLocked(now))
                        || box == null || !box.equals(prep.box)
                        || (auth != null && findPairedClient(ownerId) == null)
                        || hasActiveUnlinkLocked(prep.linkId)) {
                    rejectOff = true;
                    boolean changed = abortPendingNewLinkLocked(prep.linkId, prep.box);
                    if (changed) {
                        nextJson = toJsonLocked();
                        rejectVersion = stateVersion;
                        addedBeforeSave = unsavedAddedBytes;
                        writtenControls.addAll(controls);
                    } else {
                        nextJson = null;
                    }
                } else {
                    baseVersion = stateVersion;
                    oldAtSnap = findLinkByOwnerLocked(ownerId);
                    if (oldAtSnap == null && storeAtSoftLimitLocked()) throw new Api.Failure(500, "away store failed");
                    newLink = new PhoneLink(prep.linkId, ownerId, prep.keyB64, prep.secretHash);
                    nextJson = toCommitLinkJsonLocked(prep, newLink, oldAtSnap, writtenControls, oldUnlinkWritten);
                    addedBeforeSave = unsavedAddedBytes;
                }
            }
            if (rejectOff) {
                if (nextJson != null) {
                    try {
                        long rb = saveMeasured(nextJson);
                        synchronized (board) {
                            lastStoreBytes = rb;
                            unsavedAddedBytes = Math.max(0L, unsavedAddedBytes - addedBeforeSave);
                            for (PendingControl c : writtenControls) c.persisted = true;
                            if (stateVersion == rejectVersion && rejectVersion > savedVersion) {
                                savedVersion = rejectVersion;
                                storeMaybeDirty = false;
                            }
                        }
                    } catch (IOException ignored) {}
                    wakeWorker();
                }
                throw new Api.Failure(409, "off");
            }
            long writtenBytes;
            try {
                writtenBytes = saveMeasured(nextJson);
            } catch (IOException failed) {
                boolean needWakeWorker;
                boolean diskMayHaveChanged = !(failed instanceof StoreLimitExceededException);
                synchronized (board) {
                    boolean pruned = pruneRemovedPhonesLocked();
                    if (diskMayHaveChanged) {
                        storeMaybeDirty = true;
                        stateVersion++;
                    }
                    needWakeWorker = pruned || storeMaybeDirty || savedVersion < stateVersion;
                    updateActiveOrStoredLocked();
                }
                if (needWakeWorker) wakeWorker();
                throw new Api.Failure(500, "away store failed");
            }
            boolean rejectedAfterSave = false;
            boolean needResave = false;
            synchronized (board) {
                lastStoreBytes = writtenBytes;
                unsavedAddedBytes = Math.max(0L, unsavedAddedBytes - addedBeforeSave);
                for (PendingControl c : writtenControls) c.persisted = true;
                long now2 = clock.getAsLong();
                if (!"on".equals(stateLocked(now2))
                        || box == null || !box.equals(prep.box)
                        || (auth != null && findPairedClient(ownerId) == null)
                        || hasActiveUnlinkLocked(prep.linkId)) {
                    rejectedAfterSave = true;
                    boolean changedReject = abortPendingNewLinkLocked(prep.linkId, prep.box);
                    if (!changedReject) {
                        // nextJson (with the rejected link) was just written to disk; force a rewrite.
                        storeMaybeDirty = true;
                        stateVersion++;
                        updateActiveOrStoredLocked();
                    }
                } else {
                    boolean untouched = stateVersion == baseVersion;
                    controls.removeIf(c -> prep.linkId.equals(c.link)
                            && ("link".equals(c.type) || ("unlink".equals(c.type) && c.hold)));
                    PhoneLink oldNow = findLinkByOwnerLocked(ownerId);
                    if (oldNow != null) {
                        links.remove(oldNow);
                        for (Entry e : oldNow.entries) {
                            if ("waiting".equals(e.state) || "shown".equals(e.state)) cardsToDrop.add(e.cardId);
                        }
                        controls.removeIf(c -> "link".equals(c.type) && oldNow.id.equals(c.link));
                        PendingControl oldCtrl = queueUnlinkReturningLocked(oldNow.id);
                        if (oldCtrl != null && oldNow == oldAtSnap && oldUnlinkWritten[0]) {
                            oldCtrl.persisted = true;
                        }
                        pendingReplacementUnlink = oldNow.id;
                    }
                    links.add(newLink);
                    hasState = true;
                    stateVersion++;
                    updateActiveOrStoredLocked();
                    if (untouched && oldNow == oldAtSnap) {
                        savedVersion = stateVersion;
                        storeMaybeDirty = false;
                    } else {
                        needResave = true;
                    }
                }
            }
            if (rejectedAfterSave) {
                saveBestEffort();
                wakeWorker();
                throw new Api.Failure(409, "off");
            }
            if (needResave) saveBestEffort();
        }
        if (!cardsToDrop.isEmpty()) {
            synchronized (board) {
                for (String cid : cardsToDrop) board.dropAway(cid, true);
            }
        }
        wakeWorker();
    }

    void abortNewLink(String newLinkId) {
        abortNewLink(newLinkId, null);
    }

    void abortNewLink(String newLinkId, String expectedBox) {
        boolean changed;
        synchronized (board) {
            changed = abortPendingNewLinkLocked(newLinkId, expectedBox);
        }
        if (changed) {
            saveBestEffort();
            wakeWorker();
        }
    }

    /**
     * M1: cleans up an aborted/rejected in-flight link. Only queues an `unlink` control when the
     * service is still on for the same box, so turning off during a waiting join never leaves an
     * orphan `unlink` or stuck `pendingReplacementUnlink` behind.
     */
    private boolean abortPendingNewLinkLocked(String newLinkId, String expectedBox) {
        boolean removedCtrl = controls.removeIf(c -> "link".equals(c.type) && newLinkId.equals(c.link));
        boolean sameBox = expectedBox == null || expectedBox.equals(box);
        if (enabled && !pendingOff && box != null && sameBox) {
            activateHeldUnlinkLocked(newLinkId);
            pendingReplacementUnlink = newLinkId;
            stateVersion++;
            updateActiveOrStoredLocked();
            return true;
        }
        boolean removedHold = controls.removeIf(c -> "unlink".equals(c.type) && c.hold && newLinkId.equals(c.link));
        if (newLinkId.equals(pendingReplacementUnlink)) {
            pendingReplacementUnlink = null;
        }
        if (removedCtrl || removedHold) {
            stateVersion++;
            updateActiveOrStoredLocked();
            return true;
        }
        return false;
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
            unsavedAddedBytes += e.sealedOut.length() + (reply != null ? reply.length() : 0L);
        }
        hasState = true;
        stateVersion++;
    }

    private Ack tvMessageLocked(PhoneLink link, String id, long seq, long exp, String refused, Req req, long now) {
        return tvMessageLocked(link, id, seq, exp, refused, req, now, 0, true);
    }

    private Ack tvMessageLocked(PhoneLink link, String id, long seq, long exp, String refused, Req req, long now,
                                int rawReqBytes, boolean enforceTime) {
        if (enforceTime) tvTimeAllLocked(now);
        if (findEntryLocked(link, id) != null) return new Ack(link.id, id, false, null);
        if (!usableLocked(link, seq)) return new Ack(link.id, id, true, "replayed");
        if (link.entries.size() >= AwaySeal.MOST) return new Ack(link.id, id, true, "full");
        int waiting = countWaitingAllLocked();
        Entry e = rememberLocked(link, id, seq, exp);
        if (enforceTime && exp <= now) sayLocked(link, e, "expired", null, null);
        else if (refused != null) sayLocked(link, e, "refused", refused, null);
        else if (waiting >= AwaySeal.WAITING) sayLocked(link, e, "refused", "too_many_waiting", null);
        else {
            if (enforceTime) initEntryMonoLocked(e, now);
            e.req = req;
            sayLocked(link, e, "waiting", null, null);
        }
        unsavedAddedBytes += 256L + (e.req != null ? rawReqBytes : 0L);
        return new Ack(link.id, id, false, null);
    }

    private Ack tvCancelLocked(PhoneLink link, String cancelMsgId, long cancelExp, String targetId, long targetSeq, long now) {
        return tvCancelLocked(link, cancelMsgId, cancelExp, targetId, targetSeq, now, true);
    }

    private Ack tvCancelLocked(PhoneLink link, String cancelMsgId, long cancelExp, String targetId, long targetSeq, long now,
                               boolean enforceTime) {
        if (enforceTime) tvTimeAllLocked(now);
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

    private static boolean clockSane(long now) {
        return now >= MIN_SANE_EPOCH;
    }

    private void setPlanLocked(AwaySeal.Plan next, long wallNow) {
        plan = next;
        planMonoEnd = Long.MIN_VALUE;
        armPlanMonoLocked(wallNow);
    }

    private void armPlanMonoLocked(long wallNow) {
        if (plan == null || planMonoEnd != Long.MIN_VALUE || !clockSane(wallNow)) return;
        long rem = plan.end - wallNow;
        if (rem > 0 && rem <= MAX_PLAN_MONO_SPAN) {
            planMonoEnd = monoClock.getAsLong() + rem;
        }
    }

    private boolean planClockExpiredLocked(long wallNow) {
        if (plan == null || !clockSane(wallNow)) return false;
        if (planMonoEnd != Long.MIN_VALUE) {
            return monoClock.getAsLong() >= planMonoEnd;
        }
        if (wallNow >= plan.end) return true;
        armPlanMonoLocked(wallNow);
        return false;
    }

    private void initEntryMonoLocked(Entry e, long wallNow) {
        if (e.monoExpireAt != Long.MIN_VALUE) return;
        long rem = e.exp - wallNow;
        if (rem > 0 && rem <= MAX_CARD_MONO_SPAN) {
            e.monoExpireAt = monoClock.getAsLong() + rem;
        }
    }

    private boolean entryExpiredLocked(Entry e, long wallNow) {
        if (e.monoExpireAt != Long.MIN_VALUE) {
            long left = e.monoExpireAt - monoClock.getAsLong();
            if (left <= 0) return true;
            // The clock was slow when the message came and is right now: the message ends at its real end.
            // It can have been slow by one card span at most, so a larger jump is a clock gone wrong.
            long ahead = wallNow - (e.exp - left);
            return wallNow >= e.exp && ahead <= MAX_CARD_MONO_SPAN;
        }
        if (e.exp <= wallNow) return true;
        initEntryMonoLocked(e, wallNow);
        return false;
    }

    private void tvTimeAllLocked(long now) {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if ("waiting".equals(e.state) && entryExpiredLocked(e, now)) {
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
        if (!clockSane(now)) return false;
        if (plan != null && !planEnded && planClockExpiredLocked(now)) {
            planEnded = true;
            serverEndedPlan = false;
            nextDailyCheckSec = now + AwaySeal.DAY;
            tvPlanEndsAllLocked();
            stateVersion++;
            return true;
        }
        // D1: if the plan only ended because the TV's clock jumped ahead and the clock is back
        // before plan.end, restore the plan to active without requiring a new pass.
        if (plan != null && planEnded && !serverEndedPlan && !planClockExpiredLocked(now)
                && (box != null || !passExpiredLocked(now))) {
            planEnded = false;
            nextDailyCheckSec = 0;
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
                planMonoEnd = Long.MIN_VALUE;
                paidThrough = 0;
                enabled = false;
                planEnded = false;
                serverEndedPlan = false;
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
        // 3. No. 5: if the TV booted before a sane date (e.g. 1970), defer clock expiry and plan-end
        // checks until the clock becomes sane, then run the full start order before the first offer.
        if (!clockSane(now)) {
            clockStartupPending = true;
            return;
        }
        clockStartupPending = false;
        reconcileClockStartupLocked(now);
    }

    private void reconcileClockStartupLocked(long now) {
        for (PhoneLink link : links) {
            for (Entry e : link.entries) {
                if ("waiting".equals(e.state)) initEntryMonoLocked(e, now);
            }
        }
        armPlanMonoLocked(now);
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

    private boolean finishClockStartupIfSaneLocked(long now) {
        if (!clockStartupPending || !clockSane(now)) return false;
        clockStartupPending = false;
        long before = stateVersion;
        reconcileClockStartupLocked(now);
        return stateVersion != before;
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
            if ("waiting".equals(e.state) || "shown".equals(e.state)) board.dropAway(e.cardId, true);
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

    private boolean hasActiveUnlinkLocked(String linkId) {
        for (PendingControl c : controls) {
            if ("unlink".equals(c.type) && !c.hold && linkId.equals(c.link)) return true;
        }
        return false;
    }

    private void queueUnlinkLocked(String linkId) {
        queueUnlinkReturningLocked(linkId);
    }

    private PendingControl queueUnlinkReturningLocked(String linkId) {
        if (!AwaySeal.validLinkId(linkId)) return null;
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
                    return c;
                }
                if (!c.hold) activeUnlinks++;
            }
        }
        if (activeUnlinks >= MAX_PENDING_UNLINKS) return null;
        PendingControl added = new PendingControl("unlink", linkId, null, null, false);
        controls.add(added);
        hasState = true;
        stateVersion++;
        updateActiveOrStoredLocked();
        return added;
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
        planMonoEnd = Long.MIN_VALUE;
        paidThrough = 0;
        pass = null;
        ticket = null;
        offPass = null;
        offTicket = null;
        planEnded = false;
        serverEndedPlan = false;
        nextDailyCheckSec = 0;
        pendingPass = false;
        pendingOff = false;
        unavailableReason = null;
        controls.clear();
        links.clear();
        pendingAcks.clear();
        pendingReplacementUnlink = null;
        nextOrder = 0;
        lastStoreBytes = 0;
        unsavedAddedBytes = 0;
        heldBack = false;
        storeMaybeDirty = false;
        clockStartupPending = false;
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
            if ("waiting".equals(e.state) && entryExpiredLocked(e, now)) sayLocked(link, e, "expired", null, null);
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
        return serializeDocLocked(ctrlList, links);
    }

    /** E5: builds target JSON for commitNewLink without mutating live links or controls before save succeeds. */
    private String toCommitLinkJsonLocked(PreparedLink prep, PhoneLink newLink, PhoneLink oldAtSnap,
                                          List<PendingControl> writtenControls, boolean[] oldUnlinkWrittenOut) {
        List<Map<String, Object>> ctrlList = new ArrayList<>(controls.size() + 1);
        int activeUnlinks = 0;
        boolean oldUnlinkExists = false;
        for (PendingControl c : controls) {
            if (prep.linkId.equals(c.link)
                    && ("link".equals(c.type) || ("unlink".equals(c.type) && c.hold))) {
                continue;
            }
            if (oldAtSnap != null && "link".equals(c.type) && oldAtSnap.id.equals(c.link)) {
                continue;
            }
            boolean hold = c.hold;
            if (oldAtSnap != null && "unlink".equals(c.type) && oldAtSnap.id.equals(c.link)) {
                hold = false;
                oldUnlinkExists = true;
            }
            if ("unlink".equals(c.type) && !hold) activeUnlinks++;
            Map<String, Object> row = Json.fields("t", c.type, "link", c.link);
            if (c.secretHash != null) row.put("secret_hash", c.secretHash);
            if (c.replaces != null) row.put("replaces", c.replaces);
            if (hold) row.put("hold", true);
            ctrlList.add(row);
            writtenControls.add(c);
        }
        if (oldAtSnap != null && AwaySeal.validLinkId(oldAtSnap.id)) {
            if (oldUnlinkExists) {
                oldUnlinkWrittenOut[0] = true;
            } else if (activeUnlinks < MAX_PENDING_UNLINKS) {
                ctrlList.add(Json.fields("t", "unlink", "link", oldAtSnap.id));
                oldUnlinkWrittenOut[0] = true;
            }
        }
        List<PhoneLink> nextLinks = new ArrayList<>(links.size() + 1);
        for (PhoneLink l : links) {
            if (l != oldAtSnap) nextLinks.add(l);
        }
        nextLinks.add(newLink);
        return serializeDocLocked(ctrlList, nextLinks);
    }

    private String serializeDocLocked(List<Map<String, Object>> ctrlList, List<PhoneLink> linkObjects) {
        List<Map<String, Object>> linkList = new ArrayList<>(linkObjects.size());
        for (PhoneLink l : linkObjects) {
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
                "server_ended", serverEndedPlan,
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

    /** D3: builds the turned-off JSON snapshot without mutating live links/entries before store.save succeeds. */
    private String toOffJsonLocked(boolean nextPendingOff) {
        Map<String, Object> doc = Json.fields(
                "v", 1,
                "enabled", false,
                "active_server", activeServer,
                "box_id", nextPendingOff ? boxId : null,
                "box_key", nextPendingOff ? boxKey : null,
                "box", nextPendingOff ? box : null,
                "box_server", nextPendingOff ? boxServer : null,
                "create_started", nextPendingOff && createStarted,
                "paid_through", paidThrough,
                "pass", pass,
                "ticket", ticket,
                "off_pass", nextPendingOff ? offPass : null,
                "off_ticket", nextPendingOff ? offTicket : null,
                "plan_ended", planEnded,
                "server_ended", serverEndedPlan,
                "next_daily_check", nextDailyCheckSec,
                "pending_pass", false,
                "pending_off", nextPendingOff,
                "next_order", nextOrder,
                "controls", List.of(),
                "links", List.of());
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
        String loadedPass = safeOptString(doc.get("pass"));
        String loadedTicket = safeOptString(doc.get("ticket"));
        if (loadedPass != null || loadedTicket != null) {
            if (AwaySeal.passFrameFits(loadedPass, loadedTicket)) {
                pass = loadedPass;
                ticket = loadedTicket;
            } else {
                pass = null;
                ticket = null;
                dropped = true;
            }
        }
        String loadedOffPass = safeOptString(doc.get("off_pass"));
        String loadedOffTicket = safeOptString(doc.get("off_ticket"));
        if (loadedOffPass != null || loadedOffTicket != null) {
            if (AwaySeal.passFrameFits(loadedOffPass, loadedOffTicket)) {
                offPass = loadedOffPass;
                offTicket = loadedOffTicket;
            } else {
                offPass = null;
                offTicket = null;
                dropped = true;
            }
        }
        planEnded = Boolean.TRUE.equals(doc.get("plan_ended"));
        serverEndedPlan = Boolean.TRUE.equals(doc.get("server_ended"));
        nextDailyCheckSec = safeOptLong(doc.get("next_daily_check"));
        pendingPass = Boolean.TRUE.equals(doc.get("pending_pass")) && pass != null && ticket != null;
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
                        PendingControl loaded = new PendingControl(type, link, optString(c.get("secret_hash")), optString(c.get("replaces")), false);
                        loaded.persisted = true;
                        controls.add(loaded);
                    } else if ("unlink".equals(type)) {
                        if (!AwaySeal.validLinkId(link)) { dropped = true; continue; }
                        boolean effectiveHold = startup ? false : hold;
                        if (startup && hold) dropped = true; // activate crash-recovery unlink on restart
                        boolean dup = false;
                        for (PendingControl existing : controls) {
                            if ("unlink".equals(existing.type) && link.equals(existing.link)) {
                                if (!effectiveHold) existing.hold = false;
                                existing.persisted = true;
                                dup = true;
                                break;
                            }
                        }
                        if (dup) { dropped = true; continue; }
                        if (!effectiveHold && activeUnlinks >= MAX_PENDING_UNLINKS) { dropped = true; continue; }
                        if (!effectiveHold) activeUnlinks++;
                        PendingControl loaded = new PendingControl(type, link, null, null, effectiveHold);
                        loaded.persisted = true;
                        controls.add(loaded);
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
