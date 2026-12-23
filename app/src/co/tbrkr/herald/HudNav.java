package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Focus in the open HUD follows the screen: an arrow reaches the nearest item in its direction or stays put.
 * Samsung (HudNav.cs) and LG (hud_nav.js) follow the same rules; tests/fixtures/hud_focus_r1.json checks all three.
 */
final class HudNav {
    private HudNav() {}

    /** A chip with a button, or a camera, with its place on the screen in pixels. */
    static final class Target {
        final String id, group;
        final int x, y, width, height;

        Target(String id, String group, int x, int y, int width, int height) {
            this.id = id;
            this.group = group;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * The target an arrow moves to, or null when nothing lies in that direction. Targets in line with {@code from} win,
     * then the nearest one. Entering another group returns to the item focused there last ({@code remembered}, by group).
     */
    static Target move(List<Target> targets, int screenHeight, Target from, int key, Map<String, String> remembered) {
        int slop = Math.max(1, screenHeight / 135);
        boolean sideways = key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT;
        Target best = null;
        boolean bestAside = false;
        long bestDistance = 0, bestOff = 0;
        for (Target to : targets) {
            if (to.id.equals(from.id)) continue;
            int gap = key == KeyPolicy.RIGHT ? to.x - from.x - from.width : key == KeyPolicy.LEFT ? from.x - to.x - to.width
                    : key == KeyPolicy.DOWN ? to.y - from.y - from.height : from.y - to.y - to.height;
            if (gap < -slop) continue;
            int a = sideways ? from.y : from.x, aSize = sideways ? from.height : from.width;
            int b = sideways ? to.y : to.x, bSize = sideways ? to.height : to.width;
            int cross = Math.max(0, Math.max(b - a - aSize, a - b - bSize));
            boolean aside = cross > 0;
            long distance = Math.max(0, gap) + 2L * cross, off = Math.abs(2L * b + bSize - 2L * a - aSize);
            if (best != null && (aside != bestAside ? aside
                    : distance != bestDistance ? distance > bestDistance : off >= bestOff)) continue;
            best = to;
            bestAside = aside;
            bestDistance = distance;
            bestOff = off;
        }
        if (best == null) best = overlapping(targets, from, key);
        if (best == null || best.group.equals(from.group)) return best;
        String last = remembered.get(best.group);
        for (Target to : targets) if (to.id.equals(last) && to.group.equals(best.group)) return to;
        return best;
    }

    /** Nothing lies past the edge: an item {@code from} overlaps, such as a camera under a tile, counts by its middle. */
    private static Target overlapping(List<Target> targets, Target from, int key) {
        Target best = null;
        long bestDistance = 0;
        for (Target to : targets) {
            if (to.x >= from.x + from.width || from.x >= to.x + to.width || to.y >= from.y + from.height || from.y >= to.y + to.height) continue;
            long x = 2L * to.x + to.width - 2L * from.x - from.width, y = 2L * to.y + to.height - 2L * from.y - from.height;
            long ahead = key == KeyPolicy.RIGHT ? x : key == KeyPolicy.LEFT ? -x : key == KeyPolicy.DOWN ? y : -y;
            if (ahead <= 0 || best != null && Math.abs(x) + Math.abs(y) >= bestDistance) continue;
            best = to;
            bestDistance = Math.abs(x) + Math.abs(y);
        }
        return best;
    }

    /**
     * Where the center row goes, {sideways, away from its edge}: past the corner rows it would run into, then beside the
     * cameras. With no room beside them it only clears the corner rows. Boxes are {x, y, width, height}.
     */
    static int[] rowMove(boolean top, int[] center, List<int[]> corners, List<int[]> cameras, int screenWidth, int screenHeight) {
        int gap = screenHeight / 100, line = 0, last = 0;
        for (int[] c : corners) {
            int past = top ? c[1] + c[3] + gap - center[1] : center[1] + center[3] + gap - c[1];
            last = Math.max(last, past);
            if (center[0] < c[0] + c[2] + gap && c[0] < center[0] + center[2] + gap
                    && center[1] < c[1] + c[3] && c[1] < center[1] + center[3]) line = Math.max(line, past);
        }
        if (cameras.isEmpty()) return new int[]{0, line};
        List<int[]> others = new ArrayList<>(corners);
        others.addAll(cameras);
        for (int move : new int[]{line, last}) {
            int[] box = {center[0], top ? center[1] + move : center[1] - move, center[2], center[3]};
            Integer side = slide(box, others, null, screenWidth, gap);
            if (side != null) return new int[]{side, move};
        }
        return new int[]{0, line};
    }

    /** How far a chip's bubble moves sideways to leave the center row visible; 0 when it would lose its chip. */
    static int bubbleMove(int[] bubble, int[] chip, int[] center, int screenWidth, int screenHeight) {
        Integer side = slide(bubble, Collections.singletonList(center), chip, screenWidth, screenHeight / 100);
        return side == null ? 0 : side;
    }

    /** The shortest way sideways to a spot clear of the others, left before right, or null. A bubble keeps half its chip. */
    private static Integer slide(int[] box, List<int[]> others, int[] chip, int screenWidth, int gap) {
        List<int[]> near = new ArrayList<>();
        List<Integer> spots = new ArrayList<>();
        spots.add(box[0]);
        for (int[] o : others) {
            if (box[1] >= o[1] + o[3] || o[1] >= box[1] + box[3]) continue;
            near.add(o);
            spots.add(o[0] - gap - box[2]);
            spots.add(o[0] + o[2] + gap);
        }
        Integer best = null;
        for (int x : spots) {
            int side = x - box[0];
            if (side != 0 && (x < gap || x + box[2] > screenWidth - gap)) continue;
            if (chip != null && 2 * (Math.min(x + box[2], chip[0] + chip[2]) - Math.max(x, chip[0])) < Math.min(box[2], chip[2])) continue;
            boolean free = true;
            for (int[] o : near) if (x < o[0] + o[2] + gap && o[0] < x + box[2] + gap) free = false;
            if (free && (best == null || Math.abs(side) < Math.abs(best) || side == -best && side < 0)) best = side;
        }
        return best;
    }

    /**
     * Where "Back · Close HUD" can go, best first: the bottom center unless a row is in its way, a bottom corner without
     * chips, the top. {@code taken} holds the positions with chips or the clock, {@code rows} those not stacked in a column.
     */
    static List<String> closeSpots(Collection<String> taken, Collection<String> rows) {
        List<String> spots = new ArrayList<>();
        if (!taken.contains("bottom") && !rows.contains("bottom_left") && !rows.contains("bottom_right")) spots.add("bottom_center");
        if (!taken.contains("bottom_right")) spots.add("bottom_right");
        if (!taken.contains("bottom_left")) spots.add("bottom_left");
        spots.add("top");
        return spots;
    }

    /** The viewing mode button, such as "Mode: Cinema · Auto". {@code pattern} holds %1$s for the mode. */
    static String modeLabel(String pattern, String mode, String source, String auto) {
        String text = pattern.replace("%1$s", mode);
        return "rule".equals(source) || "default".equals(source) ? text + " · " + auto : text;
    }
}
