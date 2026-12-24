package co.tbrkr.herald;

import android.text.StaticLayout;
import android.view.View;
import android.widget.TextView;

import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * One text of a card with {clock} or {remaining}. The widest text reserves the room when the card is laid out. From then
 * on only the characters change, never the card's size or its line breaks.
 */
final class LiveLabel implements View.OnLayoutChangeListener {
    private final TextView view;
    private final int maxLines;
    private final Function<UnaryOperator<String>, CharSequence> text;
    private String clock, remaining = "", wideClock, wideRemaining;
    private Long seconds;
    private int[] ends = {};
    private int width;
    private boolean placed;

    /** text builds the view's text from its templates; maxLines 1 is a single line, 0 has no limit. */
    LiveLabel(TextView view, int maxLines, Function<UnaryOperator<String>, CharSequence> text) {
        this.view = view;
        this.maxLines = maxLines;
        this.text = text;
        view.setFontFeatureSettings("tnum");
        view.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
        view.addOnLayoutChangeListener(this);
    }

    void show(String nextClock, Long nextSeconds) {
        // A value never breaks inside itself.
        String shownClock = nextClock.replace(' ', '\u00a0');
        String shownRemaining = LiveText.remaining(nextSeconds).replace(' ', '\u00a0');
        if (shownClock.equals(clock) && shownRemaining.equals(remaining)) return;
        boolean fits = wideClock != null && shownClock.length() <= wideClock.length()
                && shownRemaining.length() <= wideRemaining.length();
        clock = shownClock;
        remaining = shownRemaining;
        seconds = nextSeconds;
        if (!fits) reserve();
        else if (placed) update();
    }

    /** Also after a downloaded font arrives. */
    void reserve() {
        if (clock == null) return;
        String digit = "0";
        for (char c = '1'; c <= '9'; c++)
            if (view.getPaint().measureText(String.valueOf(c)) > view.getPaint().measureText(digit)) digit = String.valueOf(c);
        wideClock = LiveText.wideClock(clock, digit);
        wideRemaining = LiveText.wideRemaining(seconds, digit).replace(' ', '\u00a0');
        placed = false;
        set(widest());
        view.requestLayout();
    }

    private CharSequence widest() { return text.apply(template -> LiveText.render(template, wideClock, wideRemaining)); }

    @Override public void onLayoutChange(View v, int left, int top, int right, int bottom, int l, int t, int r, int b) {
        int room = right - left - view.getCompoundPaddingLeft() - view.getCompoundPaddingRight();
        if (wideClock == null || room <= 0 || placed && room == width) return;
        width = room;
        if (maxLines != 1) ends = ends(room);
        // A pill is as wide as its text.
        else if (view.getMinWidth() < right - left) view.setMinWidth(right - left);
        placed = true;
        update();
    }

    private int[] ends(int room) {
        CharSequence wide = widest();
        StaticLayout lines = StaticLayout.Builder.obtain(wide, 0, wide.length(), view.getPaint(), room)
                .setBreakStrategy(view.getBreakStrategy()).setHyphenationFrequency(view.getHyphenationFrequency())
                .setIncludePad(view.getIncludeFontPadding()).build();
        int count = lines.getLineCount() - 1;
        if (maxLines > 0) count = Math.min(count, maxLines - 1);
        int[] result = new int[count];
        for (int i = 0; i < count; i++) result[i] = lines.getLineEnd(i);
        return result;
    }

    private void update() {
        set(text.apply(template -> LiveText.render(maxLines == 1 ? template
                : LiveText.broken(template, wideClock, wideRemaining, ends), clock, remaining)));
    }

    private void set(CharSequence value) {
        if (view instanceof TickerText) ((TickerText) view).swap(value);
        else view.setText(value);
    }
}
