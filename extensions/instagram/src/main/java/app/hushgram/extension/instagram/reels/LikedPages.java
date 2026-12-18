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
 * The liked reels after the one a viewer opened on (#1143). Instagram's own request for the posts you
 * liked answers them newest first, a page at a time, as Likes shows them. While the viewer is up this
 * asks for page after page until it finds the tapped reel, then keeps {@link #AHEAD} of the reels after
 * it ready. Only the last liked viewer opened is kept.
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

    /** How many reels are kept ready, and how many the viewer gets at a time. */
    static final int AHEAD = 20;
    static final int BATCH = 20;

    /** How many pages may go by without the tapped reel before it counts as not among your likes. */
    static final int SEARCH = 60;

    /** How many requests in a row may fail before the likes count as ended, and the wait between them. */
    static final int TRIES = 3;
    private static final long RETRY_MS = 1000;

    @Nullable private static volatile LikedPages running;

    private final String tapped;
    private final List<String> opened;
    private final Function<String, Page> pages;
    private final Set<String> seen = new HashSet<>();
    private final ArrayDeque<String> ready = new ArrayDeque<>();
    @Nullable private String after;
    private int asked;
    private boolean found;
    private boolean busy;
    private boolean ended;

    private LikedPages(String tapped, Function<String, Page> pages) {
        this.tapped = SeenReels.key(tapped);
        this.opened = Collections.singletonList(tapped);
        this.pages = pages;
        seen.add(this.tapped);
    }

    /** Starts loading the likes after [tapped], the one reel its viewer opened with, each page read by [pages] from what asks for it. */
    static void start(String tapped, Function<String, Page> pages) {
        LikedPages next = new LikedPages(tapped, pages);
        running = next;
        next.load();
    }

    static void stop() {
        running = null;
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
        Logger.printDebug(() -> "Liked reels: no more after " + (seen.size() - 1) + " reels in " + asked + " pages, " + why);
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
        for (String id : page.reels) {
            String key = SeenReels.key(id);
            if (key == null) continue;
            if (!found) {
                found = key.equals(tapped);
            } else if (seen.add(key)) {
                ready.add(id);
            }
        }
        Logger.printDebug(() -> "Liked reels: page " + asked + " of your likes has " + page.reels.size() + " reels, "
                + (found ? (ready.size() - before) + " of them after the tapped one" : "not the tapped one yet"));
        if (ready.size() > before) notifyAll();
        if (page.after == null || page.after.isEmpty() || page.after.equals(after)) {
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
