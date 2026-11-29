package co.tbrkr.herald;

import java.util.HashMap;
import java.util.Map;

final class Mdi {
    private static final class Catalog {
        static final Map<String, Integer> codes = load();

        private static Map<String, Integer> load() {
            Map<String, Integer> result = new HashMap<>();
            for (String chunk : MdiIndex.CHUNKS) {
                for (String entry : chunk.split(" ")) {
                    int split = entry.indexOf('=');
                    result.put(entry.substring(0, split), Integer.parseInt(entry.substring(split + 1), 16));
                }
            }
            return result;
        }
    }

    static boolean known(Object icon) {
        return icon instanceof String && ((String)icon).startsWith("mdi:")
                && Catalog.codes.containsKey(((String)icon).substring(4));
    }

    static String glyph(String icon) {
        return new String(Character.toChars(Catalog.codes.get(icon.substring(4))));
    }
}
