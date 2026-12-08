package co.tbrkr.herald;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clock font names (PLAN-20261201-monitor-buttons T12). Pure. A clock_font is a built-in name, system:<family>
 * for a family the TV's font configuration declares, or google:<Family>[:<weight>] for a Google Font.
 */
final class FontNames {
    static final String BUILTIN = "sans condensed serif mono light thin";
    static final String WEIGHTS = "thin extralight light normal medium semibold bold extrabold black";
    static final Pattern GOOGLE = Pattern.compile("google:([A-Za-z0-9][A-Za-z0-9 ]{0,63})(?::([1-9]00))?");
    static final Pattern SYSTEM = Pattern.compile("system:([a-z0-9][a-z0-9-]{0,63})");
    private static final Pattern TTF_URL = Pattern.compile("url\\((https://fonts\\.gstatic\\.com/[^)\\s]+\\.ttf)\\)");
    private static final Pattern FAMILY = Pattern.compile("<(?:family|alias)\\s[^>]*?name=\"([a-z0-9][a-z0-9-]{0,63})\"");

    private FontNames() {}

    /** The value when it names a font this TV can use or fetch, else Settings.Invalid. */
    static String validate(Object value, String field) {
        if (value instanceof String) {
            String s = (String) value;
            if (Arrays.asList(BUILTIN.split(" ")).contains(s) || GOOGLE.matcher(s).matches() || SYSTEM.matcher(s).matches())
                return s;
        }
        throw new Settings.Invalid(field);
    }

    /** The weight word for a settings or style field, else Settings.Invalid. */
    static String weight(Object value, String field) { return Settings.choice(value, field, WEIGHTS); }

    /** 100 (thin) to 900 (black); normal, an unknown word or null is 400. */
    static int weightValue(Object word) {
        int i = word instanceof String ? Arrays.asList(WEIGHTS.split(" ")).indexOf(word) : -1;
        return i < 0 ? 400 : (i + 1) * 100;
    }

    /** Exact-weight downloaded font files already carry their weight; only the weight-400 fallback needs synthetic weighting. */
    static boolean needsSyntheticWeight(boolean exactWeightLoaded, int wantedWeight) {
        return !exactWeightLoaded && wantedWeight != 400;
    }

    /** The Android family for a built-in name (sans for anything else). */
    static String builtinFamily(String value) {
        switch (value == null ? "" : value) {
            case "serif": return "serif";
            case "mono": return "monospace";
            case "condensed": return "sans-serif-condensed";
            case "light": return "sans-serif-light";
            case "thin": return "sans-serif-thin";
            default: return "sans-serif";
        }
    }

    /** Google Fonts' CSS for one family and weight; with an Android user agent it names a TrueType file. */
    static String cssUrl(String family, int weight) {
        try {
            return "https://fonts.googleapis.com/css2?family=" + URLEncoder.encode(family, "UTF-8").replace("+", "%20")
                    + ":wght@" + weight;
        } catch (UnsupportedEncodingException impossible) { throw new IllegalStateException(impossible); }
    }

    /** The TrueType file the CSS names, or null. */
    static String ttfUrl(String css) {
        Matcher m = TTF_URL.matcher(css);
        return m.find() ? m.group(1) : null;
    }

    /** TrueType or OpenType data by its first four bytes. */
    static boolean fontData(byte[] data) {
        if (data == null || data.length < 12) return false;
        int tag = (data[0] & 0xff) << 24 | (data[1] & 0xff) << 16 | (data[2] & 0xff) << 8 | data[3] & 0xff;
        return tag == 0x00010000 || tag == 0x4f54544f /* OTTO */ || tag == 0x74727565 /* true */ || tag == 0x74746366 /* ttcf */;
    }

    /** The cached file for one family and weight. */
    static String fileName(String family, int weight) {
        return family.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-") + "-" + weight + ".ttf";
    }

    /** Families the TV's font configuration declares, for system:<family>. */
    static List<String> systemFamilies() {
        TreeSet<String> names = new TreeSet<>();
        for (String path : new String[]{"/system/etc/fonts.xml", "/system/etc/font_fallback.xml",
                "/product/etc/fonts_customization.xml"}) {
            try {
                names.addAll(families(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)),
                        java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.io.IOException | RuntimeException absent) {
                // Not every Android version has every file.
            }
        }
        return new ArrayList<>(names);
    }

    /** Family and alias names in a fonts.xml, sorted and unique. */
    static List<String> families(String fontsXml) {
        TreeSet<String> names = new TreeSet<>();
        Matcher m = FAMILY.matcher(fontsXml);
        while (m.find()) names.add(m.group(1));
        return new ArrayList<>(names);
    }
}
