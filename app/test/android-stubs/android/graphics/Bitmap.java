package android.graphics;

/** Only a size and the test's frame number: no pixels. */
public final class Bitmap {
    public enum Config { ARGB_8888 }

    private final int width, height;
    /** Test hook: the frame this picture was decoded from. */
    public final int frame;

    Bitmap(int width, int height, int frame) {
        this.width = width;
        this.height = height;
        this.frame = frame;
    }

    public int getWidth() { return width; }

    public int getHeight() { return height; }

    public Bitmap copy(Config config, boolean mutable) { return new Bitmap(width, height, frame); }

    public static Bitmap createScaledBitmap(Bitmap src, int width, int height, boolean filter) {
        return new Bitmap(width, height, src.frame);
    }
}
