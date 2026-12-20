package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** One volatile offer. Only a local remote action can turn it into a saved Look. */
final class PhoneLooks {
    static final long REVIEW_MS = 120_000L;
    static final long ADJUST_MS = 86_400_000L;

    enum Rule {
        FREE("free", "This uses this TV’s one free phone import. You can adjust the same Look for 24 hours."),
        ADJUST("adjust", "This updates your free import within its original 24 hours."),
        PRO("pro", "This TV has Pro. Phone imports are unlimited."),
        PAID_STYLE("requires_pro", "You can preview this Look. Its effects need Pro to save."),
        SPENT("requires_pro", "You can preview this Look. This TV has used its free phone import."),
        CAPACITY("requires_pro", "This TV has three saved Looks. Delete one or unlock Pro to save another."),
        FULL("full", "Delete a saved Look to make room, then try again."),
        CONFLICT("conflict", "Choose a different design name in Studio and try again.");

        final String key, description;
        Rule(String key, String description) { this.key = key; this.description = description; }
        boolean canSave() { return this == FREE || this == ADJUST || this == PRO; }
    }

    static final class Offer {
        final Auth.Client from;
        final Look look;
        final long created;
        Offer(Auth.Client from, Look look, long created) {
            this.from = from;
            this.look = look;
            this.created = created;
        }
    }

    static final class Review {
        final Offer offer;
        final Rule rule;
        final Look existing;
        Review(Offer offer, Rule rule, Look existing) {
            this.offer = offer;
            this.rule = rule;
            this.existing = existing;
        }
        String action() { return existing == null ? "Save Look" : "Replace Look"; }
    }

    private final Auth auth;
    private final Settings settings;
    private final LongSupplier elapsed, wall;
    private Offer pending;

    PhoneLooks(Auth auth, Settings settings) {
        this(auth, settings, () -> System.nanoTime() / 1_000_000L, System::currentTimeMillis);
    }

    PhoneLooks(Auth auth, Settings settings, LongSupplier elapsed, LongSupplier wall) {
        this.auth = auth;
        this.settings = settings;
        this.elapsed = elapsed;
        this.wall = wall;
    }

    /** Accepts one complete Studio Look and refuses everything else. */
    static Look parse(Map<String,Object> doc) {
        Object version = doc.get("v");
        if (doc.size() != 4 || !(version instanceof Number) || ((Number)version).doubleValue() != 1
                || !"look".equals(doc.get("kind"))) throw CardSpec.bad("design");
        String name = Companion.text(doc, "name", 40);
        if (name.isEmpty() || !name.equals(name.trim()) || name.matches("(?s).*[\\p{C}\\p{Zl}\\p{Zp}<>\\[\\]{}`*].*")
                || Character.isSpaceChar(name.charAt(0)) || Character.isSpaceChar(name.charAt(name.length()-1)))
            throw CardSpec.bad("name");
        Map<String,Object> style = Settings.object(doc.get("style"), "style");
        if (style.isEmpty() || !Look.VISUAL_KEYS.containsAll(style.keySet())) throw CardSpec.bad("style");
        for (Object value : style.values()) {
            if (!(value instanceof Number || value instanceof String || value instanceof Boolean)
                    || value instanceof String && ((String)value).startsWith("image:")) throw CardSpec.bad("style");
        }
        // A deterministic TV-owned ID allows the same design to be adjusted from another paired phone.
        String suffix = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        return Look.validate("phone_" + suffix.substring(0, 26), Json.fields("name", name, "style", style), "look");
    }

    synchronized Map<String,Object> submit(Auth.Client client, Map<String,Object> doc) {
        if (client.role != Auth.Role.HOUSEHOLD) throw new Api.Failure(403, "access denied");
        Look look = parse(doc);
        if (current() != null && pending.from != client) throw new Api.Failure(409, "another Look is being reviewed");
        if (!auth.active(client)) throw expired();
        Offer offer = new Offer(client, look, elapsed.getAsLong());
        Review review = settings.reviewPhoneLook(offer, wall.getAsLong());
        pending = offer;
        return Json.fields("ok", true, "state", "review", "expires_in", REVIEW_MS / 1000,
                "access", review.rule.key, "replaces", review.existing != null);
    }

    synchronized void clearPreview() { pending = null; }

    synchronized Offer current() {
        if (pending != null) {
            long age = elapsed.getAsLong() - pending.created;
            if (age < 0 || age >= REVIEW_MS || !auth.active(pending.from)) pending = null;
        }
        return pending;
    }

    synchronized Review review(Offer offer) {
        if (offer == null || current() != offer) throw expired();
        return settings.reviewPhoneLook(offer, wall.getAsLong());
    }

    synchronized void discard(Offer offer) {
        if (offer != null && pending == offer) pending = null;
    }

    synchronized void approve(Review shown) {
        synchronized (auth) {
            if (shown == null || current() != shown.offer) throw expired();
            settings.savePhoneLook(shown, wall.getAsLong());
            pending = null;
        }
    }

    private static Api.Failure expired() {
        return new Api.Failure(409, "This review ended. Send the Look again from the phone.");
    }
}
