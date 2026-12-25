package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.IOException;
import java.util.Map;

final class IconViews {
    static View styled(Context context, String icon, int sizePx, int fallback, Object color, ImageStore images) {
        boolean explicit = Style.validColor(color);
        int tint = explicit ? android.graphics.Color.parseColor((String)color) : fallback;
        View view = make(context, icon, sizePx, tint, images);
        if (explicit && view instanceof ImageView) ((ImageView)view).setColorFilter(tint);
        return view;
    }

    static View make(Context context, String icon, int sizePx, int tint, ImageStore images) {
        if ("none".equals(icon)) return null;
        if (Mdi.known(icon)) {
            TextView symbol = new TextView(context);
            symbol.setTypeface(context.getResources().getFont(R.font.mdi));
            symbol.setTextColor(tint);
            symbol.setIncludeFontPadding(false);
            symbol.setGravity(Gravity.CENTER);
            symbol.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
            symbol.setText(Mdi.glyph(icon));
            return symbol;
        }
        if (icon.startsWith("emoji:")) {
            TextView emoji = new TextView(context);
            emoji.setIncludeFontPadding(false);
            emoji.setSingleLine();
            emoji.setGravity(Gravity.CENTER);
            emoji.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
            emoji.setText(icon.substring(6));
            return emoji;
        }
        if (icon.startsWith("image:")) {
            Bitmap bitmap = stored(images, icon.substring(6), 1280);
            if (bitmap == null) return null;
            ImageView picture = new ImageView(context);
            picture.setImageBitmap(bitmap);
            picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            picture.setBackground(circle);
            picture.setClipToOutline(true);
            return picture;
        }
        return new Icons(context, icon, tint);
    }

    /** A tile's own picture, or null when the TV doesn't have it or can't read it. */
    static TilePicture picture(ImageStore images, Map<?, ?> picture) {
        Bitmap bitmap = picture == null ? null : stored(images, (String) picture.get("key"), Overlay.WALL_STILL_EDGE);
        return bitmap == null ? null : new TilePicture(bitmap, (String) picture.get("shape"));
    }

    private static Bitmap stored(ImageStore images, String key, int edge) {
        if (images == null) return null;
        try {
            return Overlay.decode(images.read(key), edge);
        } catch (Api.Failure | IOException unavailable) { return null; }
    }
}
