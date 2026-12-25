package android.graphics;

import java.util.function.IntConsumer;

/** Test frames are FF D8, a 16-bit number, filler, FF D9. Anything else has no size and does not decode. */
public final class BitmapFactory {
    public static final class Options {
        public boolean inJustDecodeBounds;
        public int inSampleSize = 1, outWidth, outHeight;
    }

    /** Test hook: runs with the frame number inside each full decode, on the decoding thread; it may block or throw. */
    public static volatile IntConsumer onDecode;

    private BitmapFactory() {}

    public static Bitmap decodeByteArray(byte[] data, int offset, int length, Options opts) {
        if (length < 6 || (data[offset] & 0xFF) != 0xFF || (data[offset + 1] & 0xFF) != 0xD8) return null;
        opts.outWidth = 640;
        opts.outHeight = 360;
        if (opts.inJustDecodeBounds) return null;
        int frame = (data[offset + 2] & 0xFF) << 8 | data[offset + 3] & 0xFF;
        IntConsumer hook = onDecode;
        if (hook != null) hook.accept(frame);
        return new Bitmap(640, 360, frame);
    }
}
