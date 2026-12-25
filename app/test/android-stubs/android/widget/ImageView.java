package android.widget;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;
import java.util.ArrayList;
import java.util.List;

public class ImageView extends View {
    /** Test hook: the frame number of every picture set, in order. */
    public final List<Integer> painted = new ArrayList<>();

    public ImageView(Context context) {}

    public void setImageBitmap(Bitmap picture) { painted.add(picture.frame); }
}
