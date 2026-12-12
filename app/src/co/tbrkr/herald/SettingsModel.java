package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Map;

final class SettingsModel {
    static final List<String> SECTIONS = Collections.unmodifiableList(Arrays.asList("Setup", "Pairing & clients", "Looks",
            "Categories", "Display", "Sound & voice", "Integrations", "Status", "Herald Pro", "About"));

    static final List<String> INTEGRATIONS = Collections.unmodifiableList(Arrays.asList("MQTT", "ntfy", "TvOverlay"));

    static String sectionIcon(String section) {
        if (section == null) return "mdi:tune";
        switch (section) {
            case "Setup": return "mdi:rocket-launch";
            case "Pairing & clients": return "mdi:link-variant";
            case "Looks": return "mdi:palette";
            case "Categories": return "mdi:bell-badge";
            case "Display": return "mdi:television";
            case "Sound & voice": return "mdi:volume-high";
            case "Integrations": return "mdi:puzzle";
            case "Status": return "mdi:heart-pulse";
            case "Herald Pro": return "mdi:crown";
            case "About": return "mdi:information-outline";
            default: return "mdi:tune";
        }
    }

    /** Ephemeral sample room. No service, settings, billing or action references. */
    static final class DemoRoom {
        private final boolean keys;
        private int brightness = 75;
        private int camera;
        private boolean fan, movie;

        DemoRoom(String edition) { keys = "remote_shortcut".equals(edition); }

        String label(int tile) {
            switch (tile) {
                case 0: return "Lamp · " + brightness + "%";
                case 1: return "Motion · " + (camera == 0 ? "Porch" : "Driveway");
                case 2: return "Fan · " + (fan ? "On" : "Off");
                default: return (keys ? "Red key" : "Scene") + (movie ? " · Lights up" : " · Movie night");
            }
        }

        void press(int tile) {
            switch (tile) {
                case 0: brightness = (brightness + 25) % 125; break;
                case 1: camera = 1 - camera; break;
                case 2: fan = !fan; break;
                case 3: movie = !movie; brightness = movie ? 10 : 75; break;
            }
        }
    }

    static boolean isProStyleField(String key) {
        return key != null && (Entitlements.PRO_STYLE_KEYS.contains(key) || key.startsWith("gradient_"));
    }

    static String proFeatureHeadline(String rawReason) {
        if (rawReason == null || rawReason.trim().isEmpty()) {
            return "This feature requires Herald Pro";
        }
        String clean = rawReason.replaceAll("\\s*\\(https?://[^)]*\\)", "").trim();
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.startsWith("herald pro required for ")) {
            String subject = clean.substring("Herald Pro required for ".length()).trim();
            if (subject.endsWith(".")) subject = subject.substring(0, subject.length() - 1).trim();
            String subLower = subject.toLowerCase(Locale.ROOT);
            if (subLower.startsWith("the ") && subLower.endsWith(" look")) {
                String lookId = subject.substring(4, subject.length() - 5).trim();
                Look builtin = Look.builtin(lookId);
                String pretty = builtin != null ? builtin.name : lookId.replace('-', ' ').replace('_', ' ');
                if (!pretty.isEmpty()) pretty = pretty.substring(0, 1).toUpperCase(Locale.ROOT) + pretty.substring(1);
                return pretty + " is a Herald Pro Look";
            }
            if (subLower.contains("advanced visual effects")) return "Visual effects require Herald Pro";
            if (subLower.contains("grid")) return "2-column Grid layout requires Herald Pro";
            if (subLower.contains("panel")) return "Panel dock styling requires Herald Pro";
            if (subLower.contains("metrics")) return "Native Metrics cards require Herald Pro";
            if (subLower.contains("web") || subLower.contains("lovelace")) return "Lovelace & Web cards require Herald Pro";
            if (!subject.isEmpty()) {
                return subject.substring(0, 1).toUpperCase(Locale.ROOT) + subject.substring(1) + " requires Herald Pro";
            }
        }
        return clean;
    }

    static String fieldLabel(String key) {
        switch (key) {
            case "max_visible": return "Maximum visible cards";
            case "night_start": return "Night starts";
            case "night_end": return "Night ends";
            case "pixel_shift": return "Pixel shift";
            case "sticky_cap": return "Maximum sticky duration";
            case "focus_while_playing": return "Allow button focus during playback";
            case "video_decoder": return "Video decoder";
            case "volume_tv": return "Announcement volume (TV)";
            case "volume_speaker": return "Announcement volume (box speaker)";
            case "allowed": return "Allow pairing";
            case "speaker_at_night": return "Speaker at night";
            case "clock_visibility": return "Clock visibility";
            case "chip_visibility": return "Show status chips";
            case "hud_close_visibility": return "Close HUD hint";
            case "hud_on_card": return "HUD when a card arrives";
            case "hud_idle_timeout": return "HUD idle auto-close";
            case "clock_enabled": return "Show clock";
            case "clock_font": return "Clock typeface";
            case "clock_weight": return "Clock weight";
            case "clock_color": return "Clock color";
            case "clock_placement": return "Clock position";
            case "clock_stroke": return "Clock text outline";
            case "clock_shadow": return "Clock text shadow";
            case "status_edge_inset": return "Clock and chip edge inset";
            case "clock_size": return "Clock size";
            case "clock_format": return "Time format";
            case "tint_opacity": return "Screen tint strength (%)";
            case "tint_color": return "Screen tint color";
            case "backdrop_opacity": return "Backdrop strength (%)";
            case "backdrop_color": return "Backdrop color";
            case "chip_placement": return "Chip position";
            case "button_focus_text_color": return "Selected button text";
            case "chip_focus_background": return "Selected chip fill";
            case "chip_focus_border_color": return "Selected chip outline";
            case "chip_focus_text_color": return "Selected chip text";
            case "button_focus_background": return "Selected button fill";
            case "focus_ring": return "Remote focus ring";
            case "camera_header": return "Camera header";
            case "live_badge": return "Live badge";
            case "live_badge_color": return "Live badge color";
            case "padding": return "Card padding";
            case "camera_buttons": return "Camera buttons";
            case "camera_icon_buttons": return "Camera icon buttons";
            case "camera_icon_opacity": return "Camera icon opacity";
            case "wall_labels": return "Wall camera labels";
            case "media_fit": return "Media framing";
            case "image_position": return "Image position";
            case "max_lines": return "Max message lines";
            case "text_align": return "Text alignment";
            case "progress_bar": return "Countdown bar";
            case "chip_size": return "Chip size";
            case "chip_padding": return "Chip padding";
            case "chip_gap": return "Chip spacing";
            case "chip_max_visible": return "Visible chips per bar";
            case "chip_layout": return "Chip bar layout";
            case "clock_pill": return "Clock pill background";
            case "clock_date": return "Clock date";
            case "clock_seconds": return "Clock seconds";
            case "blur": return "Frosted glass blur";
            case "surface": return "Surface fill";
            case "gradient_start_color": return "Gradient start color";
            case "gradient_middle_color": return "Gradient middle color";
            case "gradient_end_color": return "Gradient end color";
            case "gradient_start_position": return "Start position";
            case "gradient_middle_position": return "Middle position";
            case "gradient_end_position": return "End position";
            case "frame_accent": return "Frame accent";
            case "edge_glow": return "Screen edge glow";
            case "dnd": return "Do Not Disturb (Movie Mode)";
            case "audio_focus": return "Audio focus";
            case "focus_while_shown": return "Pause while shown";
            case "Allowed senders (comma-separated)": return "Allowed senders";
            case "tls": return "TLS";
            default: return key.substring(0, 1).toUpperCase(Locale.ROOT) + key.substring(1).replace('_', ' ');
        }
    }

    static String help(String key) {
        switch (key) {
            case "MQTT": return "Connect a broker for messages and device discovery.";
            case "ntfy": return "Show messages from subscribed topics.";
            case "TvOverlay": return "Receive cards from existing TvOverlay senders.";
            case "sticky_cap": return "Seconds before sticky cards expire. Use 0 for no time limit.";
            case "chip_visibility": case "clock_visibility": return "With cards follows notifications and monitors. On demand waits for the HUD.";
            case "hud_close_visibility": return "Briefly fades the hint after 4 seconds. Back still closes the HUD; another key shows the hint again.";
            case "hud_on_card": return "Pause hides the HUD until the card clears, Keep leaves it visible alongside the card, or Close dismisses it.";
            case "pixel_shift": return "Moves persistent chips slightly to reduce burn-in.";
            case "focus_while_playing": return "Lets card buttons use the remote while media plays.";
            case "video_decoder": return "Auto and Hardware try hardware decoding first and fall back to software on failure. Choose Software if live TV or another app locks the hardware decoder.";
            case "base_topic": return "Prefix shared by this TV’s MQTT topics.";
            case "Catch-up (seconds)": return "How far back to fetch messages after reconnecting.";
            case "Allowed senders (comma-separated)": return "Separate trusted IP addresses or network ranges with commas.";
            case "camera_header": return "Bar above video, translucent overlay, brief flash on switch, or none for frameless video.";
            case "live_badge": return "Show text, a colored dot, dot + Live, or hide the Live indicator.";
            case "live_badge_color": return "Auto or a custom hex color for the Live badge or dot.";
            case "padding": return "Inner spacing around card text and headers.";
            case "camera_buttons": return "Show camera buttons always, or reveal them only when focused.";
            case "camera_icon_buttons": return "Where icon-only camera buttons sit, or keep the bar.";
            case "camera_icon_opacity": return "How solid unselected icon buttons are over the video.";
            case "wall_labels": return "Show camera names at the bottom or top of each wall cell, or hide them.";
            case "media_fit": return "Fit the full picture or crop to fill the frame without black bars.";
            case "image_position": return "Stack still images below text, or place a thumbnail on the left or right.";
            case "max_lines": return "Maximum message lines before ellipsis (0 for unlimited).";
            case "text_align": return "Align card text to the start edge or center.";
            case "progress_bar": return "Show a subtle countdown bar along the bottom edge of timed cards.";
            case "chip_size": return "Text and icon size for status chips.";
            case "chip_padding": return "Inner padding for status chips.";
            case "chip_gap": return "Space between neighboring status chips.";
            case "chip_max_visible": return "Maximum chips shown per position before the overflow count.";
            case "chip_layout": return "Arrange status chips in a horizontal row, vertical column, or 2D grid.";
            case "hud_idle_timeout": return "Automatically close the HUD after idle seconds (pauses while a camera monitor is open).";
            case "clock_pill": return "Draw a pill behind the clock matching the status chip look.";
            case "clock_date": return "Show a short or full date under the clock.";
            case "clock_seconds": return "Include seconds in the clock display.";
            case "blur": return "Adds frosted sheen on cards and hardware backdrop blur on Android 12+ TVs.";
            case "gradient_start_color": case "gradient_middle_color": case "gradient_end_color":
                return "Auto follows the surface preset. Press OK to enter #RRGGBB or #AARRGGBB.";
            case "surface": return "Flat fill, accent tint, overhead gradient, studio sweep, or radial vignette.";
            case "frame_accent": return "Draw viewfinder corner brackets around the card or camera viewport.";
            case "edge_glow": return "Breathe a soft colored glow along the TV bezel while the card is active.";
            case "dnd": return "Suppress non-urgent cards and routine chips while watching movies.";
            case "audio_focus": return "None mixes with TV audio, Duck lowers volume, Pause pauses playback while sounding.";
            case "focus_while_shown": return "Keeps the audio focus above for as long as the card is on screen, so most players pause or duck until it ends.";
            case "focus_ring": return "Strength of the selection ring on card and chip buttons. Choose Strong or Large for easy reading across the room.";
            default: return null;
        }
    }

    static String fieldValue(String key, Object value) {
        if (value instanceof Boolean) return (boolean) value ? "On" : "Off";
        if (key.equals("speaker_at_night") && "urgent".equals(value)) return "Urgent only";
        if (key.equals("volume_tv") || key.equals("volume_speaker") || key.equals("opacity") || key.equals("chip_tooltip_opacity")
                || key.equals("camera_icon_opacity")) return value + "%";
        if (key.startsWith("gradient_") && key.endsWith("_position")) return value + "%";
        if (key.equals("status_edge_inset")) return value + " px at 1080p";
        if (key.equals("duration") || key.equals("sticky_cap")) return value.equals(0) ? "Until cleared" : value + " s";
        if (key.equals("hud_idle_timeout")) return value.equals(0) ? "Never" : value + " s";
        if (key.equals("max_lines")) return value.equals(0) ? "Unlimited" : String.valueOf(value);
        if (key.endsWith("_visibility") || key.equals("placement") || key.equals("chip_placement")
                || key.equals("camera_icon_buttons")) return fieldLabel(value.toString().replace('_', ' '));
        return "".equals(value) ? "Not set" : String.valueOf(value);
    }

    static Map<Look,List<String>> lookTiles(Settings settings) {
        synchronized (settings) {
            Map<Look,List<String>> tiles = new LinkedHashMap<>();
            for (Map<String,Object> row : settings.looks())
                tiles.put(settings.look((String)row.get("id")), new ArrayList<>());
            for (Map<String,Object> row : settings.categories())
                tiles.get(settings.look((String)row.get("look"))).add((String)row.get("name"));
            return tiles;
        }
    }

    static String newLookId(String name, Set<String> taken) {
        String stem = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
        if (stem.isEmpty()) stem = "look";
        stem = stem.substring(0, Math.min(32, stem.length()));
        String candidate = stem;
        for (int n = 2; taken.contains(candidate); n++) {
            String suffix = "_" + n;
            candidate = stem.substring(0, Math.min(stem.length(), 32 - suffix.length())) + suffix;
        }
        return candidate;
    }

    static List<String> statusRows(Map<String,Object> status, List<String> clients, List<String> addresses, boolean details) {
        List<String> rows = new ArrayList<>();
        rows.add(row("Version", status.get("version")));
        if (addresses == null || addresses.isEmpty()) rows.add(row("Address", null));
        else for (String address : addresses) rows.add(row("Address", address));
        rows.add(row("API", status.get("api_status")));
        rows.add(row("Paired clients", clients == null ? null : clients.size()
                + (clients.isEmpty() ? "" : " · " + String.join(", ", clients))));
        rows.add(row("Last card", status.get("last_card")));
        rows.add(row("Last audio", status.get("last_audio")));
        rows.add(row("Last stop", Setup.lastStop(status.get("last_stop"), java.time.ZoneId.systemDefault())));
        if (!details) return rows;
        rows.add(row("Sound playing", status.get("sound_playing")));
        rows.add(row("Screen on", status.get("screen_on")));
        rows.add(row("MQTT", status.get("mqtt")));
        rows.add(row("ntfy", status.get("ntfy")));
        rows.add(row("Compatibility", status.get("compat")));
        rows.add(row("Overlay permission", status.get("overlay_allowed")));
        rows.add(row("Battery exemption", status.get("battery_exempt")));
        rows.add(row("Receiving", "On"));
        return rows;
    }

    private static String row(String label, Object value) {
        return label + "  " + (value == null ? "—" : value instanceof Map ? Json.stringify(value) : value);
    }
}
