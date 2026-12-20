package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/**
 * Pure TV remote and touch editor/controller for named camera tours (release-1.md C).
 *
 * <p>Uses an isolated unsaved draft until Save, respects Guest privacy and Free/expired read-only
 * delete rules, and routes Start, Test, Pause, Resume, Previous, Next and Stop through the single
 * {@link CameraTours} state machine.
 */
final class TourEditor {
    private static final List<Integer> INTERVALS = Arrays.asList(5, 10, 15, 30, 45, 60, 120, 300, 600);
    private static final List<String> PRELOADS = Arrays.asList("on_demand", "next", "all");
    private static final List<String> STARTS = Arrays.asList("minimized", "expanded");

    static final class Row {
        final String key, label, value;
        private final IntConsumer run;

        boolean adjustable() {
            return key.equals("edit.mode") || key.equals("edit.interval")
                    || key.equals("edit.preload") || key.equals("edit.max") || key.equals("edit.start");
        }

        boolean needsTextInput() { return key.equals("edit.name"); }

        Row(String key, String label, String value, IntConsumer run) {
            this.key = key;
            this.label = label;
            this.value = value;
            this.run = run;
        }
    }

    private final CardBoard board;
    private final List<Row> rows = new ArrayList<>();
    private String page = "home";
    private String notice = "";
    private int seenRevision = -1;
    private Map<String, Object> draft;
    private boolean draftIsNew;
    private int draftRevision;

    TourEditor(CardBoard board) {
        this.board = board;
        synchronized (board) {
            seenRevision = currentRevision();
        }
    }

    String page() { return page; }

    String draftName() {
        return draft != null && draft.get("name") instanceof String ? (String) draft.get("name") : "";
    }

    boolean setDraftName(String name) {
        synchronized (board) {
            if (draft == null || !"edit".equals(page)) return false;
            try {
                draft.put("name", CameraTours.validName(name));
                notice = "";
                return true;
            } catch (Api.Failure invalid) {
                notice = "Name must be 1–40 characters with no links or markup.";
                return false;
            }
        }
    }

    private int currentRevision() {
        return ((Number) board.tours().state(false).get("revision")).intValue();
    }

    String status() {
        synchronized (board) {
            board.tick();
            if (board.guest()) {
                return "Guest mode is active · Camera tours are hidden.";
            }
            CameraTours tours = board.tours();
            StringBuilder sb = new StringBuilder();
            if (!notice.isEmpty()) sb.append(notice).append("\n");
            if (!tours.activeId().isEmpty()) {
                sb.append("Active: ").append(tours.activeLabel())
                        .append(" · ").append(formatState(tours.activeState()));
            } else {
                sb.append("Idle");
                Object why = tours.state(false).get("reason");
                if (why instanceof String && !((String) why).isEmpty()) {
                    sb.append(" · ").append(formatReason((String) why));
                }
            }
            sb.append(" · ").append(tours.count()).append("/").append(CameraTours.MAX_TOURS).append(" saved");
            if (!tours.paid()) sb.append(" · Herald Pro required to edit or start");
            return sb.toString();
        }
    }

    private static String formatState(String s) {
        switch (s) {
            case "running": return "Running";
            case "paused": return "Paused";
            case "manual": return "Manual (Pro expired)";
            default: return "Idle";
        }
    }

    private static String formatReason(String r) {
        switch (r) {
            case "no_usable_feed": return "No usable camera";
            case "camera_missing": return "Camera removed";
            case "tour_deleted": return "Tour deleted";
            case "screen_off": return "Stopped on screen off";
            case "owner_revoked": return "Controller disconnected";
            case "pro_expired": return "Pro expired";
            case "privacy": return "Hidden in Guest mode";
            case "dismissed": return "Dismissed";
            default: return r;
        }
    }

    private void add(String key, String label, String value, IntConsumer run) {
        rows.add(new Row(key, label, value, run));
    }

    private void syncRevisionOutsideDraft() {
        int rev = currentRevision();
        if (seenRevision != rev) {
            seenRevision = rev;
            if (!"edit".equals(page) && !"home".equals(page)) {
                String id = page.startsWith("tour:") ? page.substring(5) : "";
                if (findTour(id) == null) page = "home";
            }
        }
    }

    private CameraTours.Tour findTour(String id) {
        for (CameraTours.Tour t : board.tours().catalog()) if (t.id.equals(id)) return t;
        return null;
    }

    private List<Map<String, Object>> savedCameras() {
        CameraProfiles store = board.tours().profilesOrNull();
        return store == null ? new ArrayList<>() : store.summaries();
    }

    private String cameraName(String key, List<Map<String, Object>> cams) {
        for (Map<String, Object> c : cams) {
            if (key.equals(c.get("id"))) return (String) c.get("name");
        }
        return key + " (missing)";
    }

    boolean press(String key, int delta) {
        synchronized (board) {
            board.tick();
            if (board.guest()) {
                page = "home";
                draft = null;
                return !"back".equals(key);
            }
            if ("back".equals(key) && "home".equals(page)) return false;
            notice = "";
            for (Row row : rows()) {
                if (row.key.equals(key)) {
                    try {
                        row.run.accept(delta < 0 ? -1 : 1);
                    } catch (Api.Failure error) {
                        if (error.status == 409 && "revision conflict".equals(error.getMessage())) {
                            notice = "Tours changed elsewhere. Review and try again.";
                            seenRevision = currentRevision();
                            draft = null;
                            page = "home";
                        } else {
                            notice = error.getMessage();
                        }
                    }
                    break;
                }
            }
            return true;
        }
    }

    List<Row> rows() {
        synchronized (board) {
            board.tick();
            rows.clear();
            if (board.guest()) {
                page = "home";
                draft = null;
                add("back", "Back", "Close", v -> {});
                return new ArrayList<>(rows);
            }
            syncRevisionOutsideDraft();
            CameraTours tours = board.tours();
            boolean paid = tours.paid();
            if ("home".equals(page)) {
                buildHome(tours, paid);
            } else if ("edit".equals(page) && draft != null) {
                buildEdit();
            } else if (page.startsWith("tour:")) {
                CameraTours.Tour t = findTour(page.substring(5));
                if (t == null) {
                    page = "home";
                    buildHome(tours, paid);
                } else {
                    buildDetail(t, paid);
                }
            } else {
                page = "home";
                buildHome(tours, paid);
            }
            return new ArrayList<>(rows);
        }
    }

    private void buildHome(CameraTours tours, boolean paid) {
        if (!tours.activeId().isEmpty()) {
            String activeId = tours.activeId();
            String st = tours.activeState();
            if ("running".equals(st)) {
                add("active.pause", "Pause active tour", tours.activeLabel(), v -> {
                    tours.run(Json.fields("id", activeId, "action", "pause"), null, board);
                    notice = "Tour paused";
                });
            } else if ("paused".equals(st) && paid) {
                add("active.resume", "Resume active tour", tours.activeLabel(), v -> {
                    tours.run(Json.fields("id", activeId, "action", "resume"), null, board);
                    notice = "Tour resumed";
                });
            }
            add("active.prev", "Previous camera", tours.activeLabel(), v -> {
                tours.run(Json.fields("id", activeId, "action", "previous"), null, board);
                notice = "Previous camera";
            });
            add("active.next", "Next camera", tours.activeLabel(), v -> {
                tours.run(Json.fields("id", activeId, "action", "next"), null, board);
                notice = "Next camera";
            });
            add("active.stop", "Stop active tour", tours.activeLabel(), v -> {
                tours.run(Json.fields("id", activeId, "action", "stop"), null, board);
                notice = "Tour stopped";
            });
        }
        List<Map<String, Object>> cams = savedCameras();
        if (paid && tours.count() < CameraTours.MAX_TOURS && !cams.isEmpty()) {
            add("new", "+ New camera tour", tours.count() + " / " + CameraTours.MAX_TOURS, v -> startNewDraft(cams));
        }
        for (CameraTours.Tour t : tours.catalog()) {
            String summary = ("wall".equals(t.mode) ? "Wall " + t.max : "Rotate")
                    + " · " + t.feeds.size() + " cam · " + t.interval + "s";
            if (t.id.equals(tours.activeId())) summary = formatState(tours.activeState()) + " · " + summary;
            add("open." + t.id, t.name, summary, v -> page = "tour:" + t.id);
        }
        if (!paid && tours.count() == 0) {
            add("back", "Back", "Camera tours", v -> {});
        } else if (tours.count() == 0 && cams.isEmpty()) {
            add("nocams", "No saved cameras", "Add cameras under Pairing & clients", v -> {});
        }
        if (rows.isEmpty()) {
            add("back", "Close", "Back", v -> {});
        }
    }

    private void buildDetail(CameraTours.Tour tour, boolean paid) {
        add("back", "Back", "Tours", v -> page = "home");
        if (paid) {
            add("run.start", "Start tour", tour.name, v -> {
                board.tours().run(Json.fields("id", tour.id, "action", "start"), null, board);
                notice = "Started " + tour.name;
            });
            add("run.test", "Test (12s silent)", "Preview without changing active tour", v -> {
                board.tours().run(Json.fields("id", tour.id, "action", "test"), null, board);
                notice = "Testing " + tour.name + " for 12s";
            });
            add("tour.edit", "Edit tour", tour.mode + " · " + tour.interval + "s", v -> openEditDraft(tour));
        }
        add("tour.delete", "Delete tour", tour.name, v -> deleteTour(tour.id));
    }

    private void startNewDraft(List<Map<String, Object>> cams) {
        int n = 1;
        while (findTour("tour_" + n) != null) n++;
        List<String> initialFeeds = new ArrayList<>();
        initialFeeds.add((String) cams.get(0).get("id"));
        draft = Json.fields("id", "tour_" + n, "name", "Tour " + n, "mode", "rotate",
                "feeds", initialFeeds, "interval", 15, "preload", "next", "start", "minimized");
        draftIsNew = true;
        draftRevision = currentRevision();
        page = "edit";
    }

    private void openEditDraft(CameraTours.Tour tour) {
        draft = Json.parse(Json.stringify(tour.toMap()));
        draftIsNew = false;
        draftRevision = currentRevision();
        page = "edit";
    }

    private void deleteTour(String id) {
        CameraTours tours = board.tours();
        int rev = currentRevision();
        List<Map<String, Object>> next = new ArrayList<>();
        for (CameraTours.Tour t : tours.catalog()) {
            if (!t.id.equals(id)) next.add(t.toMap());
        }
        tours.put(Json.fields("revision", rev, "items", next), board);
        seenRevision = currentRevision();
        page = "home";
        notice = "Tour deleted";
    }

    @SuppressWarnings("unchecked")
    private void buildEdit() {
        add("back", "Back", "Discard changes", v -> {
            draft = null;
            page = "home";
        });
        add("save", "Save tour", draftIsNew ? "Create" : "Update", v -> saveDraft());

        String name = (String) draft.get("name");
        String mode = (String) draft.get("mode");
        int interval = ((Number) draft.get("interval")).intValue();
        String preload = (String) draft.get("preload");
        String start = (String) draft.get("start");
        List<String> feeds = (List<String>) draft.get("feeds");

        add("edit.name", "Name", name, v -> {});
        add("edit.mode", "Mode", "wall".equals(mode) ? "Wall" : "Rotate", v -> {
            if ("wall".equals(mode)) {
                draft.put("mode", "rotate");
                draft.remove("max");
                draft.put("preload", "next");
            } else {
                draft.put("mode", "wall");
                draft.put("max", 4);
                draft.put("preload", "on_demand");
            }
        });
        add("edit.interval", "Interval", interval + "s", v -> {
            int idx = INTERVALS.indexOf(interval);
            if (idx < 0) idx = 2;
            int nextIdx = Math.max(0, Math.min(INTERVALS.size() - 1, idx + v));
            draft.put("interval", INTERVALS.get(nextIdx));
        });
        if ("wall".equals(mode)) {
            int max = draft.get("max") instanceof Number ? ((Number) draft.get("max")).intValue() : 4;
            add("edit.max", "Wall cells", max + " per page", v ->
                    draft.put("max", Math.max(1, Math.min(9, max + v))));
            add("edit.preload", "Preload", "On demand (wall)", v -> {});
        } else {
            add("edit.preload", "Preload", preloadLabel(preload), v -> {
                int idx = PRELOADS.indexOf(preload);
                if (idx < 0) idx = 1;
                draft.put("preload", PRELOADS.get((idx + v + PRELOADS.size()) % PRELOADS.size()));
            });
        }
        add("edit.start", "Start view", "expanded".equals(start) ? "Expanded" : "Minimized", v -> {
            int idx = STARTS.indexOf(start);
            if (idx < 0) idx = 0;
            draft.put("start", STARTS.get((idx + v + STARTS.size()) % STARTS.size()));
        });

        List<Map<String, Object>> cams = savedCameras();
        for (int i = 0; i < feeds.size(); i++) {
            final int index = i;
            String camId = feeds.get(i);
            String camLabel = (i + 1) + " · " + cameraName(camId, cams);
            if (i > 0) {
                add("feed." + i + ".up", camLabel, "Move up", v -> {
                    String moved = feeds.remove(index);
                    feeds.add(index - 1, moved);
                });
            }
            if (feeds.size() > 1) {
                add("feed." + i + ".remove", camLabel, "Remove", v -> feeds.remove(index));
            } else {
                add("feed." + i + ".only", camLabel, "Required (1+)", v -> {});
            }
        }
        if (feeds.size() < CameraTours.MAX_FEEDS) {
            for (Map<String, Object> c : cams) {
                String camId = (String) c.get("id");
                if (feeds.contains(camId)) continue;
                add("feed.add." + camId, "+ Add camera", (String) c.get("name"), v -> feeds.add(camId));
            }
        }
    }

    private static String preloadLabel(String p) {
        switch (p) {
            case "next": return "Next";
            case "all": return "All";
            default: return "On demand";
        }
    }

    private void saveDraft() {
        CameraTours tours = board.tours();
        List<Map<String, Object>> next = new ArrayList<>();
        String draftId = (String) draft.get("id");
        boolean replaced = false;
        for (CameraTours.Tour t : tours.catalog()) {
            if (t.id.equals(draftId)) {
                next.add(new LinkedHashMap<>(draft));
                replaced = true;
            } else {
                next.add(t.toMap());
            }
        }
        if (!replaced) next.add(new LinkedHashMap<>(draft));
        tours.put(Json.fields("revision", draftRevision, "items", next), board);
        seenRevision = currentRevision();
        draft = null;
        page = "tour:" + draftId;
        notice = "Tour saved";
    }
}
