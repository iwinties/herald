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
    final String preload;
    final boolean withHud;

    boolean wantsWarm(int selected, int direction, int index) {
        if (index == selected) return false;
        return "all".equals(preload) || "next".equals(preload)
                && index == Math.floorMod(selected + direction, streams.size());
    }

    MonitorSpec(Map<String, Object> request, Settings settings) {
        for (String field : request.keySet())
            if (!Arrays.asList("streams", "preload", "visibility", "id", "title", "category", "look", "icon", "style").contains(field))
                throw CardSpec.bad("monitor");
        Object mode = request.getOrDefault("preload", "on_demand");
        if (!Arrays.asList("on_demand", "next", "all").contains(mode)) throw CardSpec.bad("monitor");
        preload = (String) mode;
        Object input = request.get("streams");
        List<?> sources = input instanceof List ? (List<?>)input : Collections.singletonList(input);
        if (sources.isEmpty() || sources.size() > 16) throw CardSpec.bad("streams");
        Map<String,Object> card = new LinkedHashMap<>(request);
        card.remove("streams");
        card.remove("preload");
        Object visibility = card.remove("visibility");
        if (request.containsKey("visibility") && !Arrays.asList("independent", "hud").contains(visibility))
            throw CardSpec.bad("monitor");
        withHud = "hud".equals(visibility);
        card.putIfAbsent("id", "monitor");
        Map<String,Object> style = Json.fields("duration", 0, "sticky_cap", 0, "stacking", "stack",
                "sound", "none", "layout", "card", "corner", "small");
        if (card.containsKey("style")) style.putAll(CardSpec.object(card.get("style"), "style"));
        card.put("style", style);
        card.put("buttons", Arrays.asList(Json.fields("id","expand","label","Expand","action","expand"),
                Json.fields("id","dismiss","label",withHud ? "Dismiss monitor" : "Dismiss","action","dismiss")));
        List<CardSpec> parsed = new ArrayList<>();
        for (Object source : sources) {
            Map<String,Object> video = source instanceof String ? Json.fields("url", source)
                    : new LinkedHashMap<>(CardSpec.object(source, "streams"));
            Object name = video.remove("name");
            for (String field : video.keySet())
                if (!Arrays.asList("url","tcp","muted","timeout","preview").contains(field))
                    throw CardSpec.bad("streams");
            if (name != null && (!(name instanceof String) || ((String)name).trim().isEmpty()))
                throw CardSpec.bad("streams");
            String fallback = sources.size() == 1 ? "Camera" : "Camera " + (parsed.size() + 1);
            card.put("title", name != null ? name : request.getOrDefault("title", fallback));
            card.put("video", video);
            parsed.add(new CardSpec(card, settings));
        }
        streams = Collections.unmodifiableList(parsed);
    }
}
