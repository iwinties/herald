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

        String panelLook() {
            for (Map<String, Object> row : all) {
                if (row.get("look") instanceof String && !((String) row.get("look")).isEmpty())
                    return (String) row.get("look");
            }
            return null;
        }

        // Shared motif options belong to the panel. Per-tile colors stay on the tile.
        Map<String, Object> panelOptions() {
            Map<String, Object> options = new LinkedHashMap<>();
            if (!all.isEmpty() && all.get(0).get("style") instanceof Map) {
                Map<?, ?> style = (Map<?, ?>) all.get(0).get("style");
                for (String key : new String[]{"motif", "motif_navigation", "motif_motion", "motif_color",
                        "motif_secondary_color", "motif_surface_color"}) {
                    if (style.get(key) instanceof String) options.put(key, style.get(key));
                }
            }
            for (Map<String, Object> row : all) {
                if (!(row.get("style") instanceof Map)) continue;
                Map<?, ?> style = (Map<?, ?>) row.get("style");
                if (!LookMotif.sharesPanelPalette(row, style)) continue;
                // The first control can have a local fill and omit the shared motif.
                if (!options.containsKey("motif")) options.put("motif", style.get("motif"));
                for (String key : new String[]{"background", "opacity", "chip_focus_background", "chip_focus_text_color",
                        "chip_focus_border_color"}) {
                    if (style.containsKey(key)) options.put(key, style.get(key));
                }
                break;
            }
            return options;
        }

        void revealPage(String selectedId, int pageSize) {
            int selected = 0;
            for (int i = 0; i < all.size(); i++) {
                if (selectedId != null && selectedId.equals(all.get(i).get("id"))) { selected = i; break; }
            }
            LookMotif.PageSlice page = LookMotif.pageSlice(all.size(), selected, pageSize);
            offset = page.start;
            visible.clear();
            visible.addAll(all.subList(page.start, page.end));
            hidden = all.size() - visible.size();
        }

        void reveal(String id, int start) { reveal(id, start, LIMIT, 1); }

        void reveal(String id, int start, int limit) { reveal(id, start, limit, 1); }

        void reveal(String id, int start, int limit, int stride) {
            int cap = Math.max(1, limit);
            int step = (stride > 1 && cap >= stride) ? stride : 1;
            int maxOff = Math.max(0, all.size() - cap);
            offset = Math.max(0, Math.min(start, maxOff));
            if (step > 1) offset -= offset % step;
            for (int i = 0; i < all.size(); i++) {
                if (!all.get(i).get("id").equals(id)) continue;
                if (i < offset) offset = (i / step) * step;
                if (i >= offset + cap) {
                    int needed = i - cap + 1;
                    offset = ((needed + step - 1) / step) * step;
                }
            }
            visible.clear();
            visible.addAll(all.subList(offset, Math.min(all.size(), offset + cap)));
            hidden = all.size() - visible.size();
        }
    }

    static int compassSlot(int count, int index) {
        return (count == 2 && index == 0) || (count == 3 && index == 2) ? 3 : index;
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

    static int survivor(List<Map<String,Object>> actions, Map<String,Object> selected, int prior) {
        int index = actions.indexOf(selected);
        if (index >= 0) return index;
        Object id = selected.get("id");
        if (id != null) {
            for (int i = 0; i < actions.size(); i++) {
                if (id.equals(actions.get(i).get("id"))) return i;
            }
        }
        return Math.min(prior, actions.size()-1);
    }

    static boolean keepsPress(List<Map<String,Object>> actions, int index, Map<String,Object> selected) {
        // A redraw reconstructs row maps. The captured ChipSpec still guards replacement at key-up.
        return index >= 0 && selected.equals(actions.get(index));
    }

    static int gridColumns(String position, int count) {
        if (count <= 1) return 1;
        if (position != null && (position.endsWith("left") || position.endsWith("right"))) return 2;
        return Math.max(2, (count + 1) / 2);
    }

    static int gridColumns(String position, Group group) {
        if (group == null) return 1;
        return gridColumns(position, group.visible.size() + (group.hidden > 0 ? 1 : 0));
    }

    static int move(Map<String,Group> groups, List<Map<String,Object>> actions, int index, int key) {
        return move(groups, actions, index, key, "row");
    }

    static int move(Map<String,Group> groups, List<Map<String,Object>> actions, int index, int key, boolean vertical) {
        return move(groups, actions, index, key, vertical ? "column" : "row");
    }

    /**
     * What an arrow does to the focused chip: "step_up", "step_down", "alt_up", "alt_down", or null to move focus.
     * Rows step with Up and Down, columns and grids with Left and Right. Holding OK keeps focus on the chip: a grid then
     * steps, and the other pair of arrows reaches the chip's second action. A chip with one of the two uses every arrow.
     */
    static String arrow(int key, boolean grid, boolean vertical, boolean step, boolean alt, boolean adjusting) {
        boolean stepAxis = (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT) == (grid || vertical);
        String direction = key == KeyPolicy.UP || key == KeyPolicy.RIGHT ? "up" : "down";
        if (!adjusting) return step && stepAxis && !grid ? "step_" + direction : null;
        if (step && (stepAxis || grid && !alt)) return "step_" + direction;
        return alt ? "alt_" + direction : null;
    }

    /** The key caps for stepping and for the second action in the focus tooltip; null hides one. */
    static String[] arrowCaps(boolean grid, boolean vertical, boolean step, boolean alt, boolean adjustOnOk, boolean adjusting) {
        boolean sideways = grid || vertical;
        String stepCap = !step ? null
                : grid && !adjusting ? (adjustOnOk ? null : "Hold OK")
                : sideways ? "←→" : "↑↓";
        String altCap = !alt ? null
                : adjusting ? (step && sideways ? "↑↓" : "←→")
                : adjustOnOk || grid && step ? null : "Hold OK";
        return new String[]{stepCap, altCap};
    }

    /** Stable identity for a pending confirmation: chip id + button id + displayed label + occurrence. */
    static String confirmKey(String id, Map<?, ?> button, Object occurrence) {
        String btnId = button != null && button.get("id") != null ? String.valueOf(button.get("id")) : "";
        String btnLabel = button != null && button.get("label") != null ? String.valueOf(button.get("label")) : "";
        String occ = occurrence != null ? String.valueOf(occurrence) : "";
        return (id == null ? "" : id) + "\0" + btnId + "\0" + btnLabel + "\0" + occ;
    }

    static String confirmKey(Map<String, Object> row) {
        if (row == null) return "";
        Map<?, ?> btn = row.get("button") instanceof Map ? (Map<?, ?>) row.get("button") : null;
        return confirmKey(row.get("id") instanceof String ? (String) row.get("id") : null, btn, row.get("occurrence"));
    }

    /** Strict spatial neighbor inside a 2D grid, or -1 if moving past the grid's outer edge in that direction. */
    static int moveGridSpatial(Map<String,Group> groups, List<Map<String,Object>> actions, int index, int key) {
        String currentPos = positionOf(groups, actions.get(index));
        Group group = currentPos == null ? null : groups.get(currentPos);
        if (group == null) return -1;
        int cols = gridColumns(currentPos, group);
        int local = -1;
        for (int i = 0; i < group.visible.size(); i++) {
            if (group.visible.get(i) == actions.get(index)) { local = i; break; }
        }
        if (local < 0) return -1;
        int row = local / cols, col = local % cols;
        int rows = (group.visible.size() + cols - 1) / cols;
        int targetRow = row, targetCol = col;
        if (key == KeyPolicy.LEFT) targetCol--;
        else if (key == KeyPolicy.RIGHT) targetCol++;
        else if (key == KeyPolicy.UP) targetRow--;
        else if (key == KeyPolicy.DOWN) targetRow++;
        while (targetRow >= 0 && targetRow < rows && targetCol >= 0 && targetCol < cols) {
            int candLocal = targetRow * cols + targetCol;
            if (candLocal < group.visible.size()) {
                int actIdx = actions.indexOf(group.visible.get(candLocal));
                if (actIdx >= 0) return actIdx;
            }
            if (key == KeyPolicy.LEFT) targetCol--;
            else if (key == KeyPolicy.RIGHT) targetCol++;
            else if (key == KeyPolicy.UP) targetRow--;
            else if (key == KeyPolicy.DOWN) targetRow++;
        }
        return -1;
    }

    static int move(Map<String,Group> groups, List<Map<String,Object>> actions, int index, int key, String layoutMode) {
        if ("grid".equals(layoutMode)) {
            int spatial = moveGridSpatial(groups, actions, index, key);
            if (spatial >= 0) return spatial;
            String currentPos = positionOf(groups, actions.get(index));
            Group group = currentPos == null ? null : groups.get(currentPos);
            if (group != null) {
                int firstAct = index, lastAct = index;
                while (firstAct > 0 && currentPos.equals(positionOf(groups, actions.get(firstAct - 1)))) firstAct--;
                while (lastAct + 1 < actions.size() && currentPos.equals(positionOf(groups, actions.get(lastAct + 1)))) lastAct++;
                int cols = gridColumns(currentPos, group);
                int local = -1;
                for (int i = 0; i < group.visible.size(); i++) {
                    if (group.visible.get(i) == actions.get(index)) { local = i; break; }
                }
                // Linear fallback inside the same group keeps ragged, mixed sensor, and overflowing grids 100% reachable,
                // while Up from the top drawn row (with offset 0) returns index so Overlay exits chip focus cleanly.
                if (key == KeyPolicy.RIGHT || key == KeyPolicy.DOWN) {
                    if (index < lastAct) return index + 1;
                } else if (key == KeyPolicy.LEFT || (key == KeyPolicy.UP && !(local >= 0 && local < cols && group.offset == 0))) {
                    if (index > firstAct) return index - 1;
                }
                // Moving horizontally past the group boundary hops to another position group if one exists.
                if (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT) {
                    int dir = key == KeyPolicy.RIGHT ? 1 : -1;
                    for (int step = 1; step < actions.size(); step++) {
                        int next = (index + dir * step + actions.size()) % actions.size();
                        if (!currentPos.equals(positionOf(groups, actions.get(next)))) return next;
                    }
                }
                return index;
            }
        }
        if ("column".equals(layoutMode)) {
            if (key == KeyPolicy.UP) return Math.max(0, index - 1);
            if (key == KeyPolicy.DOWN) return Math.min(actions.size() - 1, index + 1);
            if (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT) {
                String current = positionOf(groups, actions.get(index));
                int dir = key == KeyPolicy.RIGHT ? 1 : -1;
                for (int step = 1; step < actions.size(); step++) {
                    int next = (index + dir * step + actions.size()) % actions.size();
                    if (!current.equals(positionOf(groups, actions.get(next)))) return next;
                }
            }
            return index;
        }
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

    /** Optional per-Look / radial / paged navigation; delegates directly to move(...) when not opted in. */
    static int moveWithNav(Map<String, Group> groups, List<Map<String, Object>> actions, int index, int key,
                           String layoutMode, Map<String, Object> lookStyle) {
        LookMotif.ControlsNav nav = LookMotif.resolveNav(layoutMode, lookStyle);
        if (!nav.optedIn || actions == null || actions.isEmpty()) {
            return move(groups, actions, index, key, layoutMode);
        }
        String currentPos = positionOf(groups, actions.get(index));
        Group group = groups.get(currentPos);
        if (group == null) return index;
        int cell = group.all.indexOf(actions.get(index));
        if (cell < 0) return index;
        String dir = key == KeyPolicy.UP ? "up" : key == KeyPolicy.DOWN ? "down"
                : key == KeyPolicy.LEFT ? "left" : key == KeyPolicy.RIGHT ? "right" : "";
        for (int attempt = 0; attempt < group.all.size(); attempt++) {
            int next = LookMotif.stepNav(nav, group.all.size(), cell, dir, false).index;
            if (next == cell) break;
            cell = next;
            int target = actions.indexOf(group.all.get(cell));
            if (target >= 0) return target;
        }
        return index;
    }

    /** The next hidden action along the row, column or grid, or -1. Arrows scroll there before they leave the group. */
    static int hiddenNeighbor(Group group, String id, int key, boolean vertical, int columns) {
        if (group.hidden == 0 || vertical != (key == KeyPolicy.UP || key == KeyPolicy.DOWN)) return -1;
        int at = -1;
        for (int i = 0; i < group.all.size(); i++) if (id.equals(group.all.get(i).get("id"))) at = i;
        int step = vertical ? Math.max(1, columns) : 1, end = group.offset + group.visible.size();
        if (key == KeyPolicy.DOWN || key == KeyPolicy.RIGHT) {
            int want = Math.max(at + step, end);
            for (int i = want; i < group.all.size(); i++) if (group.all.get(i).get("button") != null) return i;
            for (int i = Math.min(want, group.all.size()) - 1; i >= end; i--)
                if (group.all.get(i).get("button") != null) return i;
            return -1;
        }
        int want = Math.min(at - step, group.offset - 1);
        for (int i = want; i >= 0; i--) if (group.all.get(i).get("button") != null) return i;
        for (int i = Math.max(want, -1) + 1; i < group.offset; i++) if (group.all.get(i).get("button") != null) return i;
        return -1;
    }

    /** True when HUD auto-focus should immediately select an actionable chip without stealing from fullscreen media. */
    static boolean canAutoSelect(boolean hudOpen, boolean pairingVisible, boolean coversStatus,
            boolean hasSelected, boolean hasFocus, String closeVisibility, boolean hasQuickControl) {
        return !hasSelected && hudOpen && !pairingVisible && !coversStatus && hasFocus
                && ("never".equals(closeVisibility) || hasQuickControl);
    }

    /** Prefers the first actionable quick_control tile when auto-selecting, falling back to the first action overall. */
    static int preferredAutoSelect(List<Map<String, Object>> actions) {
        if (actions == null || actions.isEmpty()) return -1;
        return Math.max(0, firstQuickControl(actions));
    }

    /** Where the remote returns: the chip it was on, or {@code first} when that one is gone. */
    static int resume(List<Map<String, Object>> actions, String last, int first) {
        for (int i = 0; i < actions.size(); i++) if (actions.get(i).get("id").equals(last)) return i;
        return first;
    }

    /** The first Quick Control with a button, whatever its tile looks like. An opening HUD puts focus there; -1 without one. */
    static int firstQuickControl(List<Map<String, Object>> rows) {
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            if (("quick_control".equals(row.get("variant")) || "quick_controls".equals(row.get("source")))
                    && row.get("button") != null) return i;
        }
        return -1;
    }

    /** The text x that centers glyph bounds (left and right relative to that x) in a box this wide. */
    static int inkX(int width, int left, int right) {
        return (width - (right - left)) / 2 - left;
    }

    /** Active time pattern for a detached TextClock before API 26-28's mShouldRunTicker populates text. */
    static String clockPattern(String format, boolean system24h, String shortTime, String longTime) {
        if ("24h".equals(format)) return longTime;
        if ("12h".equals(format)) return shortTime;
        return system24h ? longTime : shortTime;
    }

    static final int LEVEL_TRACK = 0, LEVEL_FILL = 1, LEVEL_TICK = 2;

    /** The parts of a tile's slider bar in drawing order, each {x, y, width, height, corner radius, LEVEL_*}. */
    static float[][] levelParts(String style, float ratio, int steps, float width, float height) {
        List<float[]> parts = new ArrayList<>();
        if ("segmented".equals(style)) {
            int count = Math.max(1, Math.min((int) (width / 4f), Math.max(4, Math.min(12, steps))));
            float gap = Math.max(2f, Math.min(4f, width * .022f));
            float each = (width - gap * (count - 1)) / count;
            int lit = ratio > 0f ? Math.max(1, Math.round(ratio * count)) : 0;
            for (int i = 0; i < count; i++) {
                parts.add(new float[]{i * (each + gap), 0f, each, height, Math.min(each * .35f, height / 2f), i < lit ? LEVEL_FILL : LEVEL_TRACK});
            }
            return parts.toArray(new float[0][]);
        }
        parts.add(new float[]{0f, 0f, width, height, height / 2f, LEVEL_TRACK});
        if (ratio > 0f) parts.add(new float[]{0f, 0f, Math.max(height, width * ratio), height, height / 2f, LEVEL_FILL});
        if ("ticks".equals(style) && steps >= 2 && steps <= 12) {
            for (int i = 1; i < steps; i++) parts.add(new float[]{width * i / steps - 1f, -2f, 2f, height + 4f, 1f, LEVEL_TICK});
        }
        return parts.toArray(new float[0][]);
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

    static int squareNaturalWidth(int measuredW, int padH, int textW, int screenHeight) {
        int intrinsicW = padH + textW;
        return Math.max(Math.max(measuredW, intrinsicW), Math.round(screenHeight * .142f));
    }

    static int tileNaturalWidth(int measuredW, int padH, int textW, int textSizePx, int screenHeight) {
        int minContentW = padH + textW + Math.round(textSizePx * 3.8f);
        return Math.max(Math.max(measuredW, minContentW), Math.round(screenHeight * .185f));
    }

    static int slotMinHeight(boolean isSquare, boolean isQuickControl, String tileSize, boolean hasBadge,
            boolean hasMeter, int screenHeight) {
        if (isSquare) return Math.round(screenHeight * .128f);
        if (!isQuickControl) return 0;
        if ("tall".equals(tileSize) || hasBadge) return Math.round(screenHeight * .148f);
        if ("medium".equals(tileSize) || ("auto".equals(tileSize) && hasMeter)) return Math.round(screenHeight * .112f);
        return Math.round(screenHeight * .058f);
    }

    /**
     * Compute ChipBar window outset and inner padding {outsetX, outsetY, barPadL, barPadT, barPadR, barPadB}
     * so pill faces (or the outer dock plate when dockPad > 0) stay inside screen edges at `inset`
     * without clipping `dockRect` off-screen or against `ChipBar` bounds at any `status_edge_inset`.
     */
    static int[] barInsets(int inset, boolean leftEdge, boolean rightEdge, boolean topEdge,
            int stableL, int stableT, int stableR, int stableB,
            int edgePadL, int edgePadT, int edgePadR, int edgePadB,
            int dockPadL, int dockPadT, int dockPadR, int dockPadB, int slideRoom) {
        int needL = inset + dockPadL;
        int needR = inset + dockPadR;
        int needT = inset + dockPadT;
        int needB = inset + dockPadB;
        int outsetX, barPadL, barPadR;
        if (leftEdge) {
            outsetX = Math.min(0, needL - Math.max(Math.max(stableL, edgePadL), dockPadL));
            barPadL = Math.max(Math.max(0, dockPadL - edgePadL), needL - outsetX - edgePadL);
            barPadR = Math.max(Math.max(0, dockPadR - edgePadR), inset - edgePadR);
        } else if (rightEdge) {
            outsetX = Math.min(0, needR - Math.max(Math.max(stableR, edgePadR), dockPadR));
            barPadR = Math.max(Math.max(0, dockPadR - edgePadR), needR - outsetX - edgePadR);
            barPadL = Math.max(Math.max(0, dockPadL - edgePadL), inset - edgePadL);
        } else {
            outsetX = 0;
            barPadL = Math.max(Math.max(0, dockPadL - edgePadL), inset - edgePadL);
            barPadR = Math.max(Math.max(0, dockPadR - edgePadR), inset - edgePadR);
        }
        int outsetY, barPadT, barPadB;
        if (topEdge) {
            outsetY = Math.min(0, needT - Math.max(Math.max(stableT, edgePadT), dockPadT));
            barPadT = Math.max(Math.max(0, dockPadT - edgePadT), needT - outsetY - edgePadT);
            barPadB = Math.max(Math.max(slideRoom, Math.max(0, dockPadB - edgePadB)), inset - edgePadB);
        } else {
            outsetY = Math.min(0, needB - Math.max(Math.max(stableB, edgePadB), dockPadB));
            barPadB = Math.max(Math.max(0, dockPadB - edgePadB), needB - outsetY - edgePadB);
            barPadT = Math.max(Math.max(slideRoom, Math.max(0, dockPadT - edgePadT)), inset - edgePadT);
        }
        return new int[]{outsetX, outsetY, barPadL, barPadT, barPadR, barPadB};
    }

    /** Compass container margins {left, top, right, bottom} for a radial Look panel (Aperture). */
    static int[] compassMargins(int height, int maxPadL, int maxPadT, int maxPadR, int maxPadB) {
        int side = Math.round(height * 18f / 1080f);
        return new int[]{Math.max(maxPadL, side), maxPadT, Math.max(maxPadR, side), maxPadB};
    }
}
