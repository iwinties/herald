package co.tbrkr.herald;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntConsumer;

/** Remote and touch use the same draft. Only Save, mode and publisher buttons can commit. */
final class ViewingEditor {
    private final CardBoard board;
    private final Auth auth;
    private final Function<String,String> word;
    private final List<Row> rows = new ArrayList<>();
    private String page = "home", notice = "";
    private Map<String,Object> draft;
    private Map<String,Object> shown;
    private static final List<String> AUTO = Arrays.asList("normal", "cinema", "gaming", "night");

    static final class Row {
        final String key, label, value;
        private final IntConsumer run;
        boolean adjustable() {
            return key.equals("bottom") || key.equals("stack") || key.equals("audio") || key.matches("zone\\.[0-2]\\.[xywh]")
                    || key.startsWith("rule.") && !key.endsWith(".up") && !key.endsWith(".delete");
        }
        Row(String key, String label, String value, IntConsumer run) {
            this.key = key; this.label = label; this.value = value; this.run = run;
        }
    }

    ViewingEditor(CardBoard board, Auth auth, Function<String,String> word) {
        this.board = board;
        this.auth = auth;
        this.word = word;
        synchronized (board) { reset(); }
    }

    private String text(String name) { return word.apply(name); }
    String page() { return page; }

    private void reset() {
        page = "home";
        // state() includes the live, already validated lists. Never mutate those before commit.
        draft = Json.parse(Json.stringify(board.viewing().state("")));
        shown = draft;
    }
    private int revision() { return ((Number)draft.get("revision")).intValue(); }
    private boolean fresh() {
        shown = board.viewing().state("");
        if (revision() == ((Number)shown.get("revision")).intValue()) return true;
        reset();
        notice = text("changed");
        return false;
    }
    String status() {
        String summary = text((String)shown.get("mode")) + " · " + text((String)shown.get("mode_source"));
        if (!"guest".equals(shown.get("selection")))
            summary += " · " + text((String)shown.get("playback")) + " (" + text((String)shown.get("playback_source"))
                    + ") · " + text(Boolean.TRUE.equals(shown.get("context_active")) ? "fresh" : "stale");
        return notice.isEmpty() ? summary : notice + "\n" + summary;
    }
    private void commit(Map<String,Object> body) {
        body.put("revision", revision());
        if (!body.containsKey("selection")) body.put("selection", draft.get("selection"));
        board.viewing().put(body);
        saved();
    }
    private void publish(String id) {
        board.viewing().publisher(Json.fields("revision", revision(), "id", id), "", auth::mayPublish);
        saved();
    }
    private void saved() {
        board.tick();
        reset();
        notice = text("saved");
    }
    private void add(String key, String label, String value, IntConsumer run) {
        rows.add(new Row(key, label, value, run));
    }
    boolean press(String key, int delta) {
        synchronized (board) {
            if (!fresh()) return true;
            if ("back".equals(key) && page.equals("home")) return false;
            notice = "";
            for (Row row : rows()) if (row.key.equals(key)) {
                try { row.run.accept(delta < 0 ? -1 : 1); }
                catch (Api.Failure error) { notice = text(error.status == 409 ? "changed" : "failed"); }
                break;
            }
            return true;
        }
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> items(Map<String,Object> owner, String field) {
        return (List<Map<String,Object>>)owner.get(field);
    }
    Map<String,Object> preview() {
        for (Map<String,Object> p : items(draft, "presets")) if (page.equals(p.get("id"))) return p;
        return null;
    }
    List<Row> rows() {
        synchronized (board) {
            fresh();
            rows.clear();
            ViewingPolicy policy = board.viewing();
            boolean paid = policy.paid();
            String selected = (String)draft.get("selection");
            if (page.equals("home")) {
                for (String m : ViewingPolicy.MODES) {
                    if (!"normal".equals(m) && (!paid || policy.guest())) continue;
                    add("choose." + m, text(policy.guest() ? "exit" : m), text(selected.equals(m) ? "selected" : "choose"),
                            v -> commit(Json.fields("selection", m)));
                }
                if (!policy.guest()) {
                    if (paid) {
                        add("rules", text("rules"), items(draft, "rules").size() + " / 12", v -> page = "rules");
                        for (Map<String,Object> p : items(draft, "presets")) {
                            String id = (String)p.get("id");
                            add("edit." + id, text(id), text("layout"), v -> page = id);
                        }
                    }
                    if (board.panels != null && board.panels.linked())
                        add("disconnect_panels", "Quick Controls panels", text("unlink"), v -> board.panels.disconnect());
                    boolean linked = !"none".equals(shown.get("publisher"));
                    if (auth != null && (paid || linked))
                        add("publishers", text("publisher"), text(linked ? "linked" : "none"), v -> page = "publishers");
                }
            } else {
                add("back", text("back"), text("discard"), v -> reset());
                if (page.equals("publishers")) {
                    add("unlink", text("publisher"), text("unlink"), v -> publish("none"));
                    if (paid) for (Auth.Client c : auth.localClients()) if (c.role.canManage()) {
                        String id = c.opaqueId();
                        add("link." + id, c.name, text(policy.linked(id) ? "linked" : "link"), v -> publish(id));
                    }
                } else if (page.equals("rules")) rules(items(draft, "rules"));
                else layout(preview());
            }
            return new ArrayList<>(rows);
        }
    }

    private static String next(List<String> options, String value, int delta) {
        return options.get((options.indexOf(value) + delta + options.size()) % options.size());
    }
    private void rules(List<Map<String,Object>> all) {
        add("save", text("save"), text("first"), v -> commit(Json.fields("rules", all)));
        if (all.size() < 12) {
            template(all, "time", "22:00-07:00", "night");
            template(all, "playback", "playing", "cinema");
            template(all, "source", "console", "gaming");
            template(all, "presence", "away", "night");
        }
        for (int i = 0; i < all.size(); i++) {
            final int index = i;
            Map<String,Object> r = all.get(i);
            String id = "rule." + i + ".", prefix = (i + 1) + " · ";
            String kind = (String)r.get("kind"), value = (String)r.get("value");
            add(id + "mode", prefix + text(kind) + " · " + value, text((String)r.get("mode")),
                    v -> r.put("mode", next(AUTO, (String)r.get("mode"), v)));
            if (kind.equals("time")) {
                for (int j = 0; j < 2; j++) {
                    final int end = j;
                    for (String unit : Arrays.asList("hour", "minute"))
                        add(id + j + "." + unit, prefix + text(j == 0 ? "start" : "end") + " · " + text(unit),
                                value.split("-")[j], v -> {
                                    String[] parts = value.split("-");
                                    parts[end] = LocalTime.parse(parts[end]).plusMinutes(v * (unit.equals("hour") ? 60 : 1)).toString();
                                    r.put("value", parts[0] + "-" + parts[1]);
                                });
                }
            } else if (kind.equals("playback") || kind.equals("presence")) {
                List<String> choices = kind.equals("playback") ? Arrays.asList("playing", "paused", "stopped") :
                        Arrays.asList("present", "away");
                add(id + "condition", prefix + text("match"), value, v -> r.put("value", next(choices, value, v)));
            }
            if (i > 0) add(id + "up", prefix + text("priority"), text("up"), v -> all.add(index - 1, all.remove(index)));
            add(id + "delete", prefix + text("remove"), text((String)r.get("mode")), v -> all.remove(index));
        }
        add("clear", text("rules"), text("reset"), v -> all.clear());
    }
    private void template(List<Map<String,Object>> all, String kind, String value, String mode) {
        add("add." + kind, "+ " + text(kind), value, v -> all.add(Json.fields("kind", kind, "value", value, "mode", mode)));
    }
    private static int number(Map<String,Object> doc, String name) { return ((Number)doc.get(name)).intValue(); }
    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
    private void layout(Map<String,Object> p) {
        List<Map<String,Object>> zones = items(p, "zones");
        add("save", text("save"), text(page), v -> commit(Json.fields("presets", draft.get("presets"))));
        int bottom = number(p, "safe_bottom");
        add("bottom", text("bottom"), bottom + "%", v -> p.put("safe_bottom", clamp(bottom + v, 0, 40)));
        add("stack", text("stack"), text(Boolean.TRUE.equals(p.get("stack")) ? "on" : "off"),
                v -> p.put("stack", !Boolean.TRUE.equals(p.get("stack"))));
        if (!"guest".equals(page)) {
            String audio = p.get("allow_audio") instanceof String
                    ? (String) p.get("allow_audio")
                    : ViewingPolicy.defaultAllowAudio(page);
            add("audio", text("audio"), text("audio_" + audio),
                    v -> p.put("allow_audio", next(ViewingPolicy.ALLOW_AUDIO, audio, v)));
        }
        if (zones.size() < 3) add("zone.add", "+ " + text("zone"), "30 × 20%", v -> zones.add(zone()));
        for (int i = 0; i < zones.size(); i++) {
            final int index = i;
            Map<String,Object> zone = zones.get(i);
            String id = "zone." + i + ".", prefix = text("zone") + " " + (i + 1);
            for (int j = 0; j < 4; j++) {
                String key = "xywh".substring(j, j + 1);
                int min = j < 2 ? 0 : 1, max = 100 - number(zone, "whxy".substring(j, j + 1));
                int current = number(zone, key);
                add(id + key, prefix + " · " + text(key), current + "%",
                        v -> zone.put(key, clamp(current + 5 * v, min, max)));
            }
            add(id + "delete", prefix, text("remove"), v -> zones.remove(index));
        }
        add("reset", text("layout"), text("reset"), v -> {
            p.put("safe_bottom", page.equals("cinema") ? 18 : 0);
            zones.clear();
            if (page.equals("gaming")) zones.add(zone());
            p.put("stack", page.equals("gaming") || page.equals("cinema"));
            p.put("allow_audio", ViewingPolicy.defaultAllowAudio(page));
        });
    }
    private static Map<String,Object> zone() { return Json.fields("x", 0, "y", 0, "w", 30, "h", 20); }
}
