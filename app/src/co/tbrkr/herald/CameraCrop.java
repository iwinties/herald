package co.tbrkr.herald;

import java.util.Map;

/** Per-camera framing. Position uses the same percentages as CSS object-position plus transform-origin. */
final class CameraCrop {
    final int x, y, zoom;

    private CameraCrop(Map<String,Object> values) {
        if (values.isEmpty()) throw CardSpec.bad("video");
        for (String k : values.keySet())
            if (!k.equals("x") && !k.equals("y") && !k.equals("zoom")) throw CardSpec.bad("video");
        try {
            x = Settings.integer(values.getOrDefault("x", 50), "x", 0, 100);
            y = Settings.integer(values.getOrDefault("y", 50), "y", 0, 100);
            zoom = Settings.integer(values.getOrDefault("zoom", 100), "zoom", 100, 300);
        } catch (Settings.Invalid invalid) { throw CardSpec.bad("video"); }
    }

    static CameraCrop parse(Object raw) { return new CameraCrop(CardSpec.object(raw, "video")); }

    static CameraCrop of(CardSpec spec) {
        return spec.video != null && spec.video.containsKey("crop") ? parse(spec.video.get("crop")) : null;
    }

    Map<String,Object> fields() { return Json.fields("x", x, "y", y, "zoom", zoom); }

    /** Rect in the destination viewport. Clamp to fit on expand, independently of the Look. */
    float[] rect(float width, float height, float aspect, float expanded) {
        float compact = Math.max(width, height * aspect) * zoom / 100f;
        float full = Math.min(width, height * aspect);
        float f = Math.max(0, Math.min(1, expanded));
        float w = compact + (full - compact) * f;
        float left = (width - compact) * x / 100f;
        float top = (height - compact / aspect) * y / 100f;
        return new float[]{left + ((width - full) / 2f - left) * f,
                top + ((height - full / aspect) / 2f - top) * f, w, w / aspect};
    }
}
