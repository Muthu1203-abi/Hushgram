/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.reels;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import app.hushgram.extension.instagram.settings.FamilyNames;
import app.hushgram.extension.instagram.settings.Settings;
import app.hushgram.extension.shared.Logger;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.HookStatus;

/**
 * The liked reels after the ones a viewer opened with (#1143). Instagram's own request for the posts you
 * liked answers them newest first, a page at a time, as Likes shows them. While the viewer is up this
 * asks for page after page until it finds a reel the viewer opened with, then keeps {@link #AHEAD} of
 * the reels after them ready. Only the last liked viewer opened is kept.
 *
 * <p>The viewer opens with the reels {@link LikedGrid} read from the grid, the tapped one first, or the
 * tapped one alone. Each reel it opened with counts as seen, so the reels handed after them are the ones
 * the grid hadn't loaded.
 *
 * <p>Finding a reel far down Likes takes a page for every 20 or so reels before it, each a request, so
 * the reels each viewer has gone past are kept, in order, with what asks for the page after the last
 * one ({@link Known}). The next viewer opened on one of them starts from there instead of from your
 * newest like. A reel not among them searches again from the newest, which is where a reel liked since
 * comes. They're dropped after {@link #KEEP_MS}.
 */
final class LikedPages {
    /** One page of your likes: the ids of its reels in order, and what asks for the page after, null at the end. */
    static final class Page {
        final List<String> reels;
        @Nullable final String after;

        Page(List<String> reels, @Nullable String after) {
            this.reels = reels;
            this.after = after;
        }
    }

    /**
     * Your liked reels as far as the viewers have read them, newest first, with what asks for the page
     * after the last read, and whether that was the last page.
     */
    private static final class Known {
        final List<String> ids = new ArrayList<>();
        final Set<String> keys = new HashSet<>();
        @Nullable String after;
        boolean ended;
        final long since = SystemClock.elapsedRealtime();

        boolean fresh() {
            return SystemClock.elapsedRealtime() - since < KEEP_MS;
        }

        void add(List<String> reels, @Nullable String next, boolean last) {
            for (String id : reels) {
                String key = SeenReels.key(id);
                if (key != null && keys.add(key)) ids.add(id);
            }
            after = next;
            ended = last;
        }

        /** Where the first of [keys] stands among these, or -1. */
        int indexOfAny(Set<String> wanted) {
            for (int i = 0; i < ids.size(); i++) {
                if (wanted.contains(SeenReels.key(ids.get(i)))) return i;
            }
            return -1;
        }
    }

    /** How many reels are kept ready, and how many the viewer gets at a time. */
    static final int AHEAD = 20;
    static final int BATCH = 20;

    /** How many pages may go by without a reel the viewer opened with before it counts as not among your likes. */
    static final int SEARCH = 200;

    /** How many requests in a row may fail before the likes count as ended, and the wait between them. */
    static final int TRIES = 3;
    private static final long RETRY_MS = 1000;

    /** How long the liked reels read are kept for the next viewer. */
    static final long KEEP_MS = 30 * 60 * 1000L;

    @Nullable private static volatile LikedPages running;

    /** The liked reels read so far, or null. Only the running one adds to it. */
    @Nullable private static volatile Known known;

    private final List<String> opened;
    /** The keys of the reels the viewer opened with, any of which starts the reels after it. */
    private final Set<String> starts = new HashSet<>();
    private final Function<String, Page> pages;
    private final Known reading;
    private final Set<String> seen = new HashSet<>();
    private final ArrayDeque<String> ready = new ArrayDeque<>();
    @Nullable private String after;
    private int asked;
    private boolean found;
    private boolean busy;
    private boolean ended;

    private LikedPages(List<String> opened, Function<String, Page> pages) {
        this.opened = opened;
        this.pages = pages;
        for (String id : opened) {
            String key = SeenReels.key(id);
            if (key == null) continue;
            starts.add(key);
            seen.add(key);
        }
        Known kept = known;
        if (kept == null || !kept.fresh()) {
            reading = new Known();
            return;
        }
        int at;
        boolean last;
        // The viewer before may still be adding a page to it.
        synchronized (kept) {
            at = kept.indexOfAny(starts);
            if (at >= 0) {
                for (int i = at + 1; i < kept.ids.size(); i++) {
                    String id = kept.ids.get(i);
                    if (seen.add(SeenReels.key(id))) ready.add(id);
                }
                after = kept.after;
                ended = kept.ended;
            }
            last = kept.ended;
        }
        if (at < 0) {
            reading = new Known();
            return;
        }
        // The pages before it were read already: go on after the last of them.
        reading = kept;
        found = true;
        int queued = ready.size();
        Logger.printDebug(() -> "Liked reels: found among the " + (at + 1) + "+ reels read before, "
                + queued + " ready after it" + (last ? ", the last of your likes" : ""));
    }

    /** Starts loading the likes after [tapped], the one reel its viewer opened with, each page read by [pages] from what asks for it. */
    static void start(String tapped, Function<String, Page> pages) {
        start(Collections.singletonList(tapped), pages);
    }

    /**
     * Starts loading the likes after [opened], the reels its viewer opened with, the tapped one first,
     * each page read by [pages] from what asks for it.
     */
    static void start(List<String> opened, Function<String, Page> pages) {
        LikedPages next = new LikedPages(opened, pages);
        running = next;
        known = next.reading;
        next.load();
    }

    static void stop() {
        running = null;
    }

    /** Drops the liked reels kept for the next viewer, as when Instagram is asked another way. */
    static void forget() {
        known = null;
    }

    /**
     * The next reels for the viewer that opened with [opened]: empty while they're still loading, null
     * when your likes have ended or the viewer isn't the liked one.
     */
    @Nullable
    static List<String> next(@Nullable List<?> opened) {
        LikedPages pages = running;
        return pages == null || !pages.live() || !pages.opened.equals(opened) ? null : pages.take();
    }

    /** Waits up to [millis] for the liked viewer's next reels. Not for the main thread. */
    static void await(long millis) throws InterruptedException {
        LikedPages pages = running;
        if (pages == null) return;
        long until = SystemClock.elapsedRealtime() + millis;
        synchronized (pages) {
            while (pages.live() && pages.ready.isEmpty() && !pages.ended) {
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) return;
                pages.wait(left);
            }
        }
    }

    private boolean live() {
        return running == this && Settings.SWIPE_LIKED_REELS.get();
    }

    // shortcut: reels handed to a request that fails aren't handed out again, keep them until the page lands if that shows up.
    @Nullable
    private synchronized List<String> take() {
        if (ready.isEmpty() && ended) return null;
        List<String> batch = new ArrayList<>();
        while (batch.size() < BATCH && !ready.isEmpty()) batch.add(ready.poll());
        load();
        return batch;
    }

    private synchronized void load() {
        if (busy || ended || ready.size() >= AHEAD) return;
        busy = true;
        if (!Utils.runOnBackgroundThread(this::ask)) end("no thread to ask on");
    }

    private synchronized void end(String why) {
        busy = false;
        ended = true;
        notifyAll();
        Logger.printDebug(() -> "Liked reels: no more after " + (seen.size() - starts.size()) + " reels in " + asked
                + " pages, " + why);
    }

    /** Asks for pages until enough reels are ready or your likes end. */
    private void ask() {
        int failed = 0;
        while (live()) {
            Page page = null;
            try {
                page = pages.apply(after);
            } catch (Throwable failure) {
                HookStatus.threw(FamilyNames.LIKED_REELS_SWIPE, "liked reels request", failure);
            }
            if (page == null) {
                if (++failed >= TRIES) {
                    end("Instagram didn't answer");
                    return;
                }
                try {
                    Thread.sleep(RETRY_MS);
                } catch (InterruptedException stopped) {
                    end("it was stopped");
                    return;
                }
                continue;
            }
            failed = 0;
            if (keep(page)) return;
        }
        end("the viewer is gone");
    }

    /** Takes in [page] and says whether the asking is over for now. */
    private synchronized boolean keep(Page page) {
        asked++;
        int before = ready.size();
        boolean last = page.after == null || page.after.isEmpty() || page.after.equals(after);
        // Only the running viewer's pages are kept, so one gone past can't add a page out of turn.
        if (running == this) {
            synchronized (reading) {
                reading.add(page.reels, last ? null : page.after, last);
            }
        }
        for (String id : page.reels) {
            String key = SeenReels.key(id);
            if (key == null) continue;
            if (!found) {
                found = starts.contains(key);
            } else if (seen.add(key)) {
                ready.add(id);
            }
        }
        Logger.printDebug(() -> "Liked reels: page " + asked + " of your likes has " + page.reels.size() + " reels, "
                + (found ? (ready.size() - before) + " of them after the ones opened" : "not the tapped one yet"));
        if (ready.size() > before) notifyAll();
        if (last) {
            end(found ? "your likes end there" : "the tapped reel isn't in them");
            return true;
        }
        after = page.after;
        if (!found && asked >= SEARCH) {
            end("the tapped reel isn't in them");
            return true;
        }
        if (ready.size() < AHEAD) return false;
        busy = false;
        return true;
    }
}
