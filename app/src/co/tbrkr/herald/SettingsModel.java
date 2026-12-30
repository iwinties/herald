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
    static boolean explicitLaunch(boolean fresh, boolean main, boolean launcher, boolean indirect) {
        return fresh && main && launcher && !indirect;
    }

    /** Header, invitation and three local frames per sample. */
    static int sceneLine(int demo, int frame) { return demo * 5 + frame; }

    static final List<String> SECTIONS = Collections.unmodifiableList(Arrays.asList("Setup", "Pairing & clients", "Looks",
            "Categories", "Display", "Remote", "Sound & voice", "Integrations", "Status", "Herald Pro", "About"));

    static final List<String> INTEGRATIONS = Collections.unmodifiableList(Arrays.asList("MQTT", "ntfy", "TvOverlay"));

    static String sectionIcon(String section) {
        if (section == null) return "mdi:tune";
        switch (section) {
            case "Setup": return "mdi:rocket-launch";
            case "Pairing & clients": return "mdi:link-variant";
            case "Looks": return "mdi:palette";
            case "Categories": return "mdi:bell-badge";
            case "Display": return "mdi:television";
            case "Remote": return "mdi:remote";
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

        /** remoteKeys: this TV runs learned keys (Remote shortcut edition or the Herald Remote Keys add-on). */
        DemoRoom(String edition, boolean remoteKeys) { keys = remoteKeys || "remote_shortcut".equals(edition); }

        int brightness() { return brightness; }
        boolean atDriveway() { return camera != 0; }
        boolean fanOn() { return fan; }
        boolean usesKeys() { return keys; }
        boolean movieOn() { return movie; }

        void press(int tile) {
            switch (tile) {
                case 0: brightness = (brightness + 25) % 125; break;
                case 1: camera = 1 - camera; break;
                case 2: fan = !fan; break;
                case 3: movie = !movie; brightness = movie ? 10 : 75; break;
            }
        }
    }

    /** Immutable offline showcase specification for the 10-foot Preview Pro Looks dialog. */
    static final class ProShowcaseItem {
        final String lookId, lookName, highlight, category, title, message;
        final List<String> buttons;
        private final int dismissIndex;

        ProShowcaseItem(String lookId, String lookName, String highlight, String category,
                        String title, String message, List<String> buttons) {
            this(lookId, lookName, highlight, category, title, message, buttons, buttons.indexOf("Dismiss"));
        }

        private ProShowcaseItem(String lookId, String lookName, String highlight, String category,
                                String title, String message, List<String> buttons, int dismissIndex) {
            this.dismissIndex = dismissIndex;
            this.lookId = lookId;
            this.lookName = lookName;
            this.highlight = highlight;
            this.category = category;
            this.title = title;
            this.message = message;
            this.buttons = Collections.unmodifiableList(new ArrayList<>(buttons));
        }

        String buttonAction(int index) { return index == dismissIndex ? "dismiss" : "event"; }

        ProShowcaseItem localized(String[] copy) {
            if (copy.length != buttons.size() + 3) return this;
            for (String text : copy) if (text == null || text.trim().isEmpty()) return this;
            return new ProShowcaseItem(lookId, lookName, copy[0], category, copy[1], copy[2],
                    Arrays.asList(copy).subList(3, copy.length), dismissIndex);
        }
    }

    // Display order only. Stored Look IDs, categories and custom designs are independent.
    static final List<String> BROWSE_ORDER = Collections.unmodifiableList(Arrays.asList(
            "glass viewport aurora-glass aperture porcelain stereo index satsuma whisper paper-note night-shift classic pill minimal banner on-air alert golden-hour glass-orchid northern-lights levitate ridgeline tidal-glass marquee fluted-glass after-rain liquid-pearl soundcheck atlas prism orbit weave louver departures extra-life lowlight sidecar cove thread mist proof bookmark bonbon form-club cutout cobalt halftone sprint fanfare fringe odeon koi canopy terrazzo reserve selvedge pit-lane pink-press lunar-tide mint-grid vfd terminal blueprint swiss daylight chyron subtitle spotlight ambient-glow ember terracotta editorial turntable quick-controls".split(" ")));
    private static final String TOUR = "aperture aurora-glass index porcelain stereo satsuma whisper departures glass-orchid louver canopy extra-life";
    static final List<ProShowcaseItem> PRO_SHOWCASE = buildTour();

    private static List<ProShowcaseItem> buildTour() {
        List<ProShowcaseItem> items = new ArrayList<>();
        for (String id : TOUR.split(" ")) {
            Look look = Look.builtin(id);
            if (look != null) items.add(new ProShowcaseItem(id, look.name, "Live preview", "general",
                    "Lamps", "Living room", Arrays.asList("Dim", "Turn off")));
        }
        return Collections.unmodifiableList(items);
    }

    static ProShowcaseItem proShowcaseAt(int index) {
        return PRO_SHOWCASE.get(Math.floorMod(index, PRO_SHOWCASE.size()));
    }

    static int proShowcaseIndexForReason(String rawReason) {
        if (rawReason == null || rawReason.trim().isEmpty()) return 0;
        String clean = rawReason.replaceAll("\\s*\\(https?://[^)]*\\)", "").trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < PRO_SHOWCASE.size(); i++) {
            ProShowcaseItem item = PRO_SHOWCASE.get(i);
            if (containsShowcaseToken(clean, item.lookId.toLowerCase(Locale.ROOT))
                    || containsShowcaseToken(clean, item.lookName.toLowerCase(Locale.ROOT))) {
                return i;
            }
        }
        return 0;
    }

    private static boolean containsShowcaseToken(String haystack, String needle) {
        int from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            int before = from - 1;
            int after = from + needle.length();
            boolean startOk = before < 0 || (!Character.isLetterOrDigit(haystack.charAt(before))
                    && haystack.charAt(before) != '-' && haystack.charAt(before) != '_');
            boolean endOk = after >= haystack.length() || (!Character.isLetterOrDigit(haystack.charAt(after))
                    && haystack.charAt(after) != '-' && haystack.charAt(after) != '_');
            if (startOk && endOk) return true;
            from += needle.length();
        }
        return false;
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
            if (subLower.contains("grid")) return "The two-column grid requires Herald Pro";
            if (subLower.contains("panel")) return "Panel styling requires Herald Pro";
            if (subLower.contains("metrics")) return "Metrics cards require Herald Pro";
            if (subLower.contains("web") || subLower.contains("lovelace")) return "Dashboards and web cards require Herald Pro";
            if (!subject.isEmpty()) {
                return subject.substring(0, 1).toUpperCase(Locale.ROOT) + subject.substring(1) + " requires Herald Pro";
            }
        }
        return clean;
    }

    static String typeSummary(Map<String,Object> style, String role) {
        List<String> parts = new ArrayList<>();
        for (String suffix : new String[]{"_font", "_font_weight", "_text_scale"}) {
            String key = role + suffix;
            Object value = style.get(key);
            if (value == null || value.equals(Style.TYPOGRAPHY_DEFAULTS.get(key))) continue;
            if (suffix.equals("_font")) {
                // Show the family as it will be used, without a superseded weight suffix.
                value = new Typography(style, role, false).font.replaceFirst("^(google|system):", "");
            }
            parts.add(value instanceof Number ? value + "%" : value.toString());
        }
        return parts.isEmpty() ? "Shared settings" : String.join(" · ", parts);
    }

    static String fieldLabel(String key) {
        switch (key) {
            case "effect_x": return "Effect horizontal position";
            case "effect_y": return "Effect vertical position";
            case "effect_scale": return "Effect size";
            case "pattern_x": return "Pattern horizontal position";
            case "pattern_y": return "Pattern vertical position";
            case "pattern_scale": return "Pattern size";
            case "pattern_mode": return "Pattern layout";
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
            case "button_border": return "Button border";
            case "button_border_color": return "Button border color";
            case "button_focus_border_color": return "Selected button border";
            case "width": return "Card width";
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
            case "motif": return "Sculpted motif";
            case "motif_color": return "Motif accent";
            case "motif_secondary_color": return "Motif highlight";
            case "motif_surface_color": return "Motif surface";
            case "motif_motion": return "Motif motion";
            case "motif_navigation": return "Controls navigation";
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

    /**
     * The one thing to do next for iPhone alerts, or that they work. Names phones, never their alerts.
     * listed: this Android version can advertise what an iPhone's Bluetooth settings look for.
     */
    static String ancsStatus(Map<String, Object> status, Map<String, Object> settings, boolean listed) {
        if (!Boolean.TRUE.equals(status.get("supported"))) return "This TV cannot receive alerts over Bluetooth.";
        if (!Boolean.TRUE.equals(status.get("permission_granted"))) return "Choose Allow nearby devices so Herald can reach an iPhone.";
        if (!Boolean.TRUE.equals(status.get("bluetooth_on"))) return "Turn on Bluetooth in Android Settings.";
        List<?> phones = (List<?>) status.get("connected_devices");
        if (phones.isEmpty()) {
            if (!Boolean.TRUE.equals(status.get("advertising"))) return "Starting Bluetooth…";
            Object rawName = status.get("bluetooth_name");
            String btName = rawName instanceof String ? ((String) rawName).trim() : "";
            String target = btName.isEmpty() ? "this TV" : btName;
            return listed ? "Ready. On the iPhone, open Settings → Bluetooth and choose " + target + ". Then allow notifications."
                    : "Waiting for an iPhone app. An iPhone’s Bluetooth settings can list this TV only from Android 12.";
        }
        StringBuilder names = new StringBuilder("Connected to ");
        for (Object phone : phones) names.append(names.length() > 13 ? ", " : "").append(phone);
        if ("allowlist".equals(settings.get("mode")) && ((List<?>) settings.get("allow_apps")).isEmpty())
            return names + ". No apps are allowed yet. Choose them in Herald Companion with Manager access.";
        return names + ".";
    }

    static String help(String key) {
        switch (key) {
            case "MQTT": return "Connect a broker for messages and device discovery.";
            case "ntfy": return "Show messages from subscribed topics.";
            case "TvOverlay": return "Receive cards from existing TvOverlay senders.";
            case "sticky_cap": return "Seconds before sticky cards expire. Use 0 for no time limit.";
            case "chip_visibility": case "clock_visibility": return "Choose With cards for notifications and camera monitors, or On demand for the HUD.";
            case "hud_close_visibility": return "Choose Briefly to show the hint for 4 seconds. Back closes the HUD. Other buttons bring the hint back.";
            case "hud_on_card": return "Pause hides the HUD until the card closes. Keep shows both. Close dismisses the HUD.";
            case "pixel_shift": return "Moves persistent chips slightly to reduce burn-in.";
            case "focus_while_playing": return "Lets card buttons use the remote while media plays.";
            case "video_decoder": return "Auto and Hardware fall back to software if needed. Choose Software if another app is using the hardware decoder.";
            case "base_topic": return "Prefix shared by this TV’s MQTT topics.";
            case "Catch-up (seconds)": return "How far back to fetch messages after reconnecting.";
            case "Allowed senders (comma-separated)": return "Separate trusted IP addresses or network ranges with commas.";
            case "camera_header": return "Show a bar above the video, overlay it, flash it on camera changes or hide it.";
            case "live_badge": return "Show Live, a colored dot, both or neither.";
            case "live_badge_color": return "Use Auto or enter a hex color for the Live badge or dot.";
            case "padding": return "Inner spacing around card text and headers.";
            case "camera_buttons": return "Always shows a bar. On focus reveals controls when selected. Floating keeps corner icons visible.";
            case "camera_icon_buttons": return "Choose a corner for icon-only controls, or use a bar. Labeled buttons always use a bar.";
            case "camera_icon_opacity": return "Set the opacity of unselected icons over video.";
            case "wall_labels": return "Show camera names above or below each feed, or hide them.";
            case "media_fit": return "Fit the full picture or crop to fill the frame without black bars.";
            case "image_position": return "Stack still images below text, or place a thumbnail on the left or right.";
            case "max_lines": return "Limit the number of message lines. Use 0 for no limit.";
            case "text_align": return "Align card text to the start edge or center.";
            case "progress_bar": return "Show the time left along the bottom of a card.";
            case "chip_size": return "Text and icon size for status chips.";
            case "chip_padding": return "Inner padding for status chips.";
            case "chip_gap": return "Space between neighboring status chips.";
            case "chip_max_visible": return "Limit the chips at each position. A counter shows how many are hidden.";
            case "chip_layout": return "Arrange chips in a row, column, grid, Look layout, radial dial, or paged controls.";
            case "motif": return "Choose a sculpted Look silhouette and ornament style.";
            case "motif_color": return "Set the primary motif accent color, or use Auto to follow focus colors.";
            case "motif_secondary_color": return "Set the secondary motif highlight color, or use Auto.";
            case "motif_surface_color": return "Set the recessed motif surface color, or use Auto to follow the background.";
            case "motif_motion": return "Control motif micro-motion. Auto keeps Odeon still and respects reduced motion.";
            case "motif_navigation": return "Optionally use the Look's native radial or paged Quick Controls navigation.";
            case "hud_idle_timeout": return "Close the HUD after this many idle seconds. The timer pauses while the remote is on a camera or a camera fills the screen.";
            case "clock_pill": return "Match the clock background to the chip Look.";
            case "clock_date": return "Show a short or full date under the clock.";
            case "clock_seconds": return "Show seconds on the clock.";
            case "blur": return "Frost the card surface. Android 12+ can also blur the background.";
            case "gradient_start_color": case "gradient_middle_color": case "gradient_end_color":
                return "Auto follows the surface preset. Press OK to enter #RRGGBB or #AARRGGBB.";
            case "surface": return "Flat fill, accent tint, overhead gradient, studio sweep, or radial vignette.";
            case "pattern": return "Try dots, lines or rings. Draw or import a custom tile in Design Studio.";
            case "pattern_spacing": return "Fine packs the pattern closer. Wide leaves more room.";
            case "pattern_color": return "Auto uses light marks on a dark background or dark marks on a light one.";
            case "button_style": return "Solid, outline, underline and raised are free. Press OK to see every style.";
            case "background_effect": return "Choose a decorative effect behind the card. None turns it off.";
            case "effect_motion": return "Choose Still, Slow or Normal. Turning off Android animations keeps the light still.";
            case "effect_color": return "Set the main effect color. Auto uses the original color for this effect.";
            case "effect_highlight_color": return "Set the second effect color. Auto restores its original highlights.";
            case "effect_scale": case "pattern_scale": return "Resize the artwork from 40% to 600%. Press OK for common sizes.";
            case "pattern_mode": return "Repeat the pattern across the surface or show a single motif.";
            case "effect_x": case "pattern_x": return "Set the horizontal center. 0% is left, 50% is centered and 100% is right. Press OK for presets and Auto.";
            case "effect_y": case "pattern_y": return "Set the vertical center. 0% is top, 50% is centered and 100% is bottom. Press OK for presets and Auto.";
            case "effect_strength": return "Set the effect intensity from 20% to 100%.";
            case "pattern_opacity": return "Choose the pattern strength from 5% to 35%.";
            case "stripe": return "Add a stripe along one edge. It stays inside the corners.";
            case "stripe_width": return "Choose a single line or two fine parallel lines.";
            case "stripe_color": return "Auto follows the card accent or the chip color.";
            case "frame_accent": return "Add corner brackets to the card or camera view.";
            case "edge_glow": return "Pulse a soft glow around the screen while the card is visible.";
            case "dnd": return "Suppress non-urgent cards and routine chips while watching movies.";
            case "sound": return "Play a chime or cached clip when a card arrives, without speech.";
            case "sound_volume": return "Volume for this category\u2019s card chime or clip.";
            case "video_sound": return "Play camera audio when a card doesn\u2019t set muted or unmuted.";
            case "audio_focus": return "None mixes audio. Duck and Pause ask other apps to lower their volume or pause playback.";
            case "focus_while_shown": return "Keep the audio setting until the card closes. Most apps stay paused or play at a lower volume.";
            case "width": return "Set the part of the screen a card fills. By size follows the size setting.";
            case "button_border_color": return "Auto uses the button text color.";
            case "button_focus_border_color": return "Auto keeps the usual ring around the selected button.";
            case "focus_ring": return "Highlight the selected button. Choose Strong or Large to see it from across the room.";
            default: return null;
        }
    }

    // OK offers common stops. Left and Right still walk the exact wire values.
    static List<Integer> artworkStops(String key, Object current) {
        List<Integer> stops;
        switch (key) {
            case "effect_x": case "effect_y": case "pattern_x": case "pattern_y":
                stops = Arrays.asList(-1, 0, 25, 50, 75, 100);
                break;
            case "effect_scale": case "pattern_scale":
                stops = Arrays.asList(40, 50, 100, 150, 200, 300, 360, 400, 600);
                break;
            default: return Collections.emptyList();
        }
        if (!(current instanceof Integer) || stops.contains(current)) return stops;
        List<Integer> withCurrent = new ArrayList<>(stops);
        withCurrent.add((Integer)current);
        Collections.sort(withCurrent);
        return withCurrent;
    }

    static String fieldValue(String key, Object value) {
        if (value instanceof Boolean) return (boolean) value ? "On" : "Off";
        if (key.equals("pattern_x") || key.equals("pattern_y") || key.equals("effect_x") || key.equals("effect_y"))
            return Integer.valueOf(-1).equals(value) ? "Auto" : value + "%";
        if (key.equals("effect_scale") || key.equals("pattern_scale")) return value + "%";
        if (key.equals("width")) return "auto".equals(value) ? "By size" : value instanceof Number ? value + "%" : value + " at 1080p";
        if (key.equals("speaker_at_night") && "urgent".equals(value)) return "Urgent only";
        if (key.equals("sound")) return "none".equals(value) ? "None" : "chime".equals(value) ? "Chime" : String.valueOf(value);
        if (key.equals("volume_tv") || key.equals("volume_speaker") || key.equals("sound_volume") || key.equals("opacity") || key.equals("chip_tooltip_opacity")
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
            for (String id : BROWSE_ORDER) {
                Look builtIn = Look.builtin(id);
                if (builtIn != null) tiles.put(builtIn, new ArrayList<>());
            }
            for (Map<String,Object> row : settings.looks())
                tiles.putIfAbsent(settings.look((String)row.get("id")), new ArrayList<>());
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
        return label + "  " + (value == null ? "Unknown" : value instanceof Map ? Json.stringify(value) : value);
    }
}
