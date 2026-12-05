package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ChipLayout {
    private static final int LIMIT = 5;

    static final class Group {
        final List<Map<String, Object>> all = new ArrayList<>();
        final List<Map<String, Object>> visible = new ArrayList<>();
        int offset, hidden;

        void reveal(String id, int start) { reveal(id, start, LIMIT); }

        void reveal(String id, int start, int limit) {
            int cap = Math.max(1, limit);
            offset = Math.max(0, Math.min(start, all.size() - cap));
            for (int i = 0; i < all.size(); i++) {
                if (!all.get(i).get("id").equals(id)) continue;
                if (i < offset) offset = i;
                if (i >= offset + cap) offset = i - cap + 1;
            }
            visible.clear();
            visible.addAll(all.subList(offset, Math.min(all.size(), offset + cap)));
            hidden = all.size() - visible.size();
        }
    }

    static Map<String, Group> groups(List<Map<String, Object>> rows, String defaultPosition) {
        return groups(rows, defaultPosition, LIMIT);
    }

    static Map<String, Group> groups(List<Map<String, Object>> rows, String defaultPosition, int limit) {
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String position = (String) row.get("position");
            groups.computeIfAbsent(position == null ? defaultPosition : position, k -> new Group()).all.add(row);
        }
        for (Group group : groups.values()) group.reveal(null, 0, limit);
        return groups;
    }

    static List<Map<String,Object>> actions(Map<String,Group> groups) {
        List<Map<String,Object>> result = new ArrayList<>();
        for (String position : ChipSpec.POSITIONS.split(" ")) {
            Group group = groups.get(position);
            if (group != null) for (Map<String,Object> row : group.all)
                if (row.get("button") != null) result.add(row);
        }
        return result;
    }

    static String positionOf(Map<String,Group> groups, Map<String,Object> row) {
        for (Map.Entry<String,Group> entry : groups.entrySet())
            if (entry.getValue().all.contains(row)) return entry.getKey();
        return null;
    }

    static int nearest(int key, boolean directional, int x, int y, int[][] centers) {
        int index = -1;
        double best = Double.POSITIVE_INFINITY;
        for (int i = 0; i < centers.length; i++) {
            if (centers[i] == null) continue;
            int dx = centers[i][0] - x, dy = centers[i][1] - y;
            double distance = directional ? KeyPolicy.focusDistance(dx,dy,true,key) : Math.hypot(dx,dy);
            if (distance < best) { best = distance; index = i; }
        }
        return index;
    }

    static int survivor(List<Map<String,Object>> actions, Map<String,Object> selected, int prior) {
        int index = actions.indexOf(selected);
        return index >= 0 ? index : Math.min(prior, actions.size()-1);
    }

    static boolean keepsPress(List<Map<String,Object>> actions, int index, Map<String,Object> selected) {
        // A redraw reconstructs row maps. The captured ChipSpec still guards replacement at key-up.
        return index >= 0 && selected.equals(actions.get(index));
    }

    static int move(Map<String,Group> groups, List<Map<String,Object>> actions, int index, int key) {
        if (key == KeyPolicy.LEFT) return Math.max(0,index-1);
        if (key == KeyPolicy.RIGHT) return Math.min(actions.size()-1,index+1);
        if (key == KeyPolicy.DOWN) {
            String current = positionOf(groups,actions.get(index));
            for (int step = 1; step < actions.size(); step++) {
                int next = (index + step) % actions.size();
                if (!current.equals(positionOf(groups,actions.get(next)))) return next;
            }
        }
        return index;
    }

    /** The chip at the far side of the screen, for a sideways press with nothing in its direction. */
    static int wrap(int key, int y, int[][] centers) {
        int index = -1;
        for (int i = 0; i < centers.length; i++) {
            if (centers[i] == null) continue;
            if (index < 0) { index = i; continue; }
            int dx = (centers[i][0] - centers[index][0]) * (key == KeyPolicy.RIGHT ? -1 : 1);
            if (dx > 0 || dx == 0 && Math.abs(centers[i][1] - y) < Math.abs(centers[index][1] - y)) index = i;
        }
        return index;
    }

    /** Chips entered sideways from a monitor form a loop with its buttons: Left or Right past either end returns there. */
    static boolean returns(int entryKey, int key, int index, int moved) {
        return entryKey != 0 && moved == index && (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT);
    }

    /** The text x that centers glyph bounds (left and right relative to that x) in a box this wide. */
    static int inkX(int width, int left, int right) {
        return (width - (right - left)) / 2 - left;
    }

    static int tooltipX(int center, int width, int screenWidth) {
        return Math.max(0, Math.min(center - width / 2, screenWidth - width));
    }

    static int[] room(int width, int height) {
        return new int[]{(int) Math.ceil(.04 * width), (int) Math.ceil(.04 * height)};
    }

    static String glowColor(Map<String, Object> visual, String chipColor) {
        if ("border".equals(visual.get("glow"))) return (String) visual.get("border_color");
        return "accent".equals(visual.get("glow")) ? chipColor : null;
    }
}
