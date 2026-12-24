package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Validated stream order and the optional policy for keeping other sources ready. */
final class MonitorSpec {
    final List<CardSpec> streams;
    final List<CardSpec> rawSources;
    final String preload;
    final String motionOwner;
    final int initialIndex;
    final boolean withHud;
    final boolean hasFeedButtons;
    /** single, rotate or wall (PLAN-20261201-camera-wall). */
    final String mode;
    /** Seconds between automatic advances; 0 means manual only. */
    final int interval;
    /** Cells per wall page. */
    final int max;
    final String wallTitle;
    /** Non-null when owned by CameraTours (release-1.md C); tourTest marks a 12s silent sample. */
    final String tourId;
    final boolean tourTest;

    boolean wall() { return "wall".equals(mode); }
    boolean isTour() { return tourId != null; }

    boolean wantsWarm(int selected, int direction, int index) {
        if (wall() || "on_demand".equals(preload) || index < 0 || index >= streams.size() || index == selected)
            return false;
        CardSpec stream = streams.get(index);
        if (CardSpec.web(stream) || CardSpec.imageStream(stream)) return false;
        Object rawUrl = stream.video == null ? null : stream.video.get("url");
        if (!(rawUrl instanceof String) || !MjpegParser.surelyVideoUrl((String) rawUrl)) return false;
        return "all".equals(preload) || "next".equals(preload)
                && index == Math.floorMod(selected + direction, streams.size());
    }

    /**
     * Caller buttons for a monitor (PLAN-20261201-monitor-buttons): card button rules, exactly one dismiss so
     * the remote can always close it, at most one expand; an event button keeps the monitor unless keep:false.
     */
    static List<Map<String, Object>> monitorButtons(Object value) {
        List<Map<String, Object>> parsed;
        try { parsed = CardSpec.buttons(value); }
        catch (Api.Failure invalid) { throw CardSpec.bad("monitor"); }
        long dismiss = parsed.stream().filter(b -> "dismiss".equals(b.get("action"))).count();
        long expand = parsed.stream().filter(b -> "expand".equals(b.get("action"))).count();
        if (dismiss != 1 || expand > 1) throw CardSpec.bad("monitor");
        List<Map<String, Object>> result = new ArrayList<>();
        List<?> raw = (List<?>) value;
        for (int i = 0; i < parsed.size(); i++) {
            Map<String, Object> button = new LinkedHashMap<>(parsed.get(i));
            Object asked = ((Map<?, ?>) raw.get(i)).get("keep");
            if ("event".equals(button.get("action")) && !Boolean.FALSE.equals(asked)) button.put("keep", true);
            result.add(button);
        }
        return result;
    }

    MonitorSpec(Map<String, Object> request, Settings settings) {
        this(request, settings, null, 0);
    }

    MonitorSpec(Map<String, Object> request, Settings settings, String owner, int index) {
        motionOwner = owner;
        initialIndex = index;
        for (String field : request.keySet())
            if (!Arrays.asList("streams", "preload", "visibility", "id", "title", "category", "look", "icon", "style",
                    "mode", "interval", "max", "start", "buttons", "reply_session", "wake").contains(field))
                throw CardSpec.bad("monitor");
        Object kind = request.getOrDefault("mode", "single");
        if (!Arrays.asList("single", "rotate", "wall").contains(kind)) throw CardSpec.bad("monitor");
        mode = (String) kind;
        // JSON numbers arrive as Double; Settings.integer accepts any whole Number in range.
        try {
            if (request.containsKey("interval") && "single".equals(mode)) throw CardSpec.bad("monitor");
            interval = request.containsKey("interval") ? Settings.integer(request.get("interval"), "", 5, 600)
                    : "rotate".equals(mode) ? 15 : 0;
            if (request.containsKey("max") && !wall()) throw CardSpec.bad("monitor");
            max = request.containsKey("max") ? Settings.integer(request.get("max"), "", 1, 9) : 4;
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("monitor"); }
        Object start = request.get("start");
        if (request.containsKey("start") && !"minimized".equals(start) && !"expanded".equals(start))
            throw CardSpec.bad("monitor");
        Object preloadMode = request.getOrDefault("preload", "rotate".equals(mode) ? "next" : "on_demand");
        if (!Arrays.asList("on_demand", "next", "all").contains(preloadMode)) throw CardSpec.bad("monitor");
        if (wall() && !"on_demand".equals(preloadMode)) throw CardSpec.bad("monitor");
        preload = (String) preloadMode;
        Object input = request.get("streams");
        List<?> sources = input instanceof List ? (List<?>)input : Collections.singletonList(input);
        if (sources.isEmpty() || sources.size() > 16) throw CardSpec.bad("streams");
        if (index < 0 || index >= sources.size()) throw new Api.Failure(400, "bad index");
        Map<String,Object> card = new LinkedHashMap<>(request);
        card.remove("streams");
        card.remove("preload");
        card.remove("mode");
        card.remove("interval");
        card.remove("max");
        card.remove("start");
        Object custom = card.remove("buttons");
        Object visibility = card.remove("visibility");
        if (request.containsKey("visibility") && !Arrays.asList("independent", "hud").contains(visibility))
            throw CardSpec.bad("monitor");
        withHud = "hud".equals(visibility);
        if (card.containsKey("reply_session") && (!card.containsKey("id") || withHud || owner != null))
            throw CardSpec.bad("reply_session");
        card.putIfAbsent("id", "monitor");
        Map<String,Object> style = Json.fields("duration", 0, "sticky_cap", 0, "stacking", "stack",
                "sound", "none", "layout", "card", "corner", "small");
        if (wall()) style.put("size", "large");
        if (card.containsKey("style")) style.putAll(CardSpec.object(card.get("style"), "style"));
        if ("expanded".equals(start)) style.put("placement", "fullscreen");
        card.put("style", style);
        card.put("buttons", custom == null ? Arrays.asList(Json.fields("id","expand","label","Expand","action","expand"),
                Json.fields("id","dismiss","label",withHud ? "Dismiss monitor" : "Dismiss","action","dismiss"))
                : monitorButtons(custom));
        Object sharedButtons = card.get("buttons");
        boolean perFeed = false;
        List<CardSpec> parsed = new ArrayList<>();
        for (Object source : sources) {
            Map<String,Object> video = source instanceof String ? Json.fields("url", source)
                    : new LinkedHashMap<>(CardSpec.object(source, "streams"));
            Object name = video.remove("name");
            // A wall has one focus target per page, so only page-wide controls are meaningful.
            if (wall() && video.containsKey("buttons")) throw CardSpec.bad("streams");
            perFeed |= video.containsKey("buttons");
            card.put("buttons", video.containsKey("buttons")
                    ? monitorButtons(video.remove("buttons")) : sharedButtons);
            for (String field : video.keySet())
                if (!Arrays.asList("url","whep","webrtc","mjpeg","snapshot","tcp","muted","timeout","preview","cert_sha256","decoder","buffer_ms","headers","crop","fallback","tls_insecure","push").contains(field))
                    throw CardSpec.bad("streams");
            if (name != null && (!(name instanceof String) || ((String)name).trim().isEmpty()))
                throw CardSpec.bad("streams");
            String fallback = sources.size() == 1 ? "Camera" : "Camera " + (parsed.size() + 1);
            card.put("title", name != null ? name : request.getOrDefault("title", fallback));
            card.put("video", video);
            parsed.add(new CardSpec(card, settings));
        }
        hasFeedButtons = perFeed;
        rawSources = Collections.unmodifiableList(parsed);
        tourId = null;
        tourTest = false;
        if (wall()) {
            Object title = request.get("title");
            String pageTitle = title instanceof String ? (String) title : "Cameras";
            wallTitle = pageTitle;
            List<CardSpec> pages = new ArrayList<>();
            for (int i = 0; i < parsed.size(); i += max)
                pages.add(parsed.get(i).asWall(parsed.subList(i, Math.min(i + max, parsed.size())), pageTitle));
            streams = Collections.unmodifiableList(pages);
        } else {
            wallTitle = null;
            streams = rawSources;
        }
    }

    private MonitorSpec(List<CardSpec> streams, List<CardSpec> rawSources, String preload, String motionOwner,
            int initialIndex, boolean withHud, boolean hasFeedButtons, String mode, int interval, int max,
            String wallTitle, String tourId, boolean tourTest) {
        this.streams = streams;
        this.rawSources = rawSources;
        this.preload = preload;
        this.motionOwner = motionOwner;
        this.initialIndex = initialIndex;
        this.withHud = withHud;
        this.hasFeedButtons = hasFeedButtons;
        this.mode = mode;
        this.interval = interval;
        this.max = max;
        this.wallTitle = wallTitle;
        this.tourId = tourId;
        this.tourTest = tourTest;
    }

    /** Produces a muted, tour-tagged MonitorSpec using the supplied isolated card ID. */
    MonitorSpec asTour(String tourId, boolean test, String cardId) {
        List<CardSpec> mutedRaw = new ArrayList<>(rawSources.size());
        for (CardSpec source : rawSources) mutedRaw.add(source.forTour(cardId, test));
        List<CardSpec> unmodRaw = Collections.unmodifiableList(mutedRaw);
        List<CardSpec> nextStreams;
        if (wall()) {
            String title = wallTitle == null ? "Cameras" : wallTitle;
            List<CardSpec> pages = new ArrayList<>();
            for (int i = 0; i < unmodRaw.size(); i += max)
                pages.add(unmodRaw.get(i).asWall(unmodRaw.subList(i, Math.min(i + max, unmodRaw.size())), title));
            nextStreams = Collections.unmodifiableList(pages);
        } else {
            nextStreams = unmodRaw;
        }
        String nextPreload = test ? "on_demand" : preload;
        int nextInterval = test ? 0 : interval;
        return new MonitorSpec(nextStreams, unmodRaw, nextPreload, null, 0, false, hasFeedButtons,
                mode, nextInterval, max, wallTitle, tourId, test);
    }

    /** Downgrades a running Pro tour on expiry to a muted manual view sized to the Free baseline. */
    MonitorSpec downgradeToManual(int baselineWallCells, String cardId, int startIndex) {
        List<CardSpec> mutedRaw = new ArrayList<>(rawSources.size());
        for (CardSpec source : rawSources) mutedRaw.add(source.forTour(cardId, false));
        List<CardSpec> unmodRaw = Collections.unmodifiableList(mutedRaw);
        if (wall()) {
            int nextMax = Math.max(1, Math.min(max, baselineWallCells));
            String title = wallTitle == null ? "Cameras" : wallTitle;
            List<CardSpec> pages = new ArrayList<>();
            for (int i = 0; i < unmodRaw.size(); i += nextMax)
                pages.add(unmodRaw.get(i).asWall(unmodRaw.subList(i, Math.min(i + nextMax, unmodRaw.size())), title));
            int clamped = Math.max(0, Math.min(startIndex, pages.size() - 1));
            return new MonitorSpec(Collections.unmodifiableList(pages), unmodRaw, "on_demand", null, clamped,
                    false, hasFeedButtons, "wall", 0, nextMax, title, tourId, false);
        }
        int clamped = Math.max(0, Math.min(startIndex, unmodRaw.size() - 1));
        return new MonitorSpec(unmodRaw, unmodRaw, "on_demand", null, clamped, false, hasFeedButtons,
                "single", 0, max, null, tourId, false);
    }
}
