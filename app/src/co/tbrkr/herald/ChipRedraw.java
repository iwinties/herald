package co.tbrkr.herald;

import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * When a stored chip change is drawn: at once after a quiet moment, a little later for the ones right behind it, and
 * with the overlay's 500 ms tick while changes keep coming. Changes share a waiting redraw, so the last value always shows.
 *
 * <p>changed() runs on the writer's thread, inside the chip board's lock and sometimes the card board's. So post and
 * cancel may only touch the message queue: render() takes both locks and must never wait for one that waits for it.
 */
final class ChipRedraw {
    /** A scene that sets a handful of chips takes one more redraw, not one for each chip. */
    static final long FOLLOW_MS = 250;
    /**
     * Longer than from tick to tick, a slow TV's render included. So the tick draws a lasting stream, as often as without
     * this class, and ChipBar's hold after a rebuild (up to 420 ms) ends in between: a held row can't update in place.
     */
    static final long STREAM_MS = 750;

    private final LongSupplier clock;
    private final LongConsumer post;
    private final Runnable cancel;
    private boolean waiting;
    private long drawnAt = -STREAM_MS, gap = STREAM_MS;

    ChipRedraw(LongSupplier clock, LongConsumer post, Runnable cancel) {
        this.clock = clock;
        this.post = post;
        this.cancel = cancel;
    }

    /** A changed chip is stored, so any render that starts from now on shows it. */
    synchronized void changed() {
        if (waiting) return;
        waiting = true;
        post.accept(Math.max(clock.getAsLong(), drawnAt + gap));
    }

    /** A render, whoever asked for it, is about to read the board. It draws what a waiting redraw was for. */
    synchronized void drawing() {
        if (!waiting) return;
        waiting = false;
        long now = clock.getAsLong();
        gap = now - drawnAt >= STREAM_MS ? FOLLOW_MS : STREAM_MS;
        drawnAt = now;
        cancel.run();
    }
}
