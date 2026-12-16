/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;

/**
 * Singleton audio preview player: one recording plays at a time anywhere
 * in the app (picker rows, pending list, preview page). Starting a new
 * item stops the previous one; leaving a screen calls {@link #stop()}.
 */
public final class AudioPreview {
    private AudioPreview() {}

    public interface Listener {
        void onState(String key, boolean playing, int posMs, int durMs);
    }

    private static MediaPlayer player;
    private static String currentKey;
    private static Listener listener;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            if (player == null) return;
            notifyState();
            UI.postDelayed(this, 250);
        }
    };

    public static synchronized boolean isPlaying(String key) {
        try {
            return player != null && key != null && key.equals(currentKey)
                    && player.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    public static synchronized String currentKey() { return currentKey; }

    public static synchronized void setListener(Listener l) { listener = l; }

    /** Toggles playback of a content Uri; returns false when it cannot play. */
    public static synchronized boolean toggle(Context ctx, String key, Uri uri) {
        if (key != null && key.equals(currentKey) && player != null) {
            try {
                if (player.isPlaying()) {
                    player.pause();
                    UI.removeCallbacks(TICK);
                    notifyState();
                    return true;
                }
                player.start();
                UI.post(TICK);
                notifyState();
                return true;
            } catch (Exception e) {
                stopLocked();
                return false;
            }
        }
        stopLocked();
        try {
            player = new MediaPlayer();
            player.setDataSource(ctx, uri);
            return prepareAndPlay(key);
        } catch (Exception e) {
            stopLocked();
            return false;
        }
    }

    /** Toggles playback of a plain file path (pending list entries). */
    public static synchronized boolean toggleFile(String key, File file) {
        if (file == null || !file.isFile()) return false;
        if (key != null && key.equals(currentKey) && player != null) {
            try {
                if (player.isPlaying()) {
                    player.pause();
                    UI.removeCallbacks(TICK);
                    notifyState();
                    return true;
                }
                player.start();
                UI.post(TICK);
                notifyState();
                return true;
            } catch (Exception e) {
                stopLocked();
                return false;
            }
        }
        stopLocked();
        try {
            player = new MediaPlayer();
            player.setDataSource(file.getAbsolutePath());
            return prepareAndPlay(key);
        } catch (Exception e) {
            stopLocked();
            return false;
        }
    }

    private static boolean prepareAndPlay(final String key) throws Exception {
        currentKey = key;
        player.setOnCompletionListener(mp -> {
            synchronized (AudioPreview.class) {
                UI.removeCallbacks(TICK);
                notifyState();
            }
        });
        player.setOnErrorListener((mp, what, extra) -> {
            synchronized (AudioPreview.class) { stopLocked(); }
            return true;
        });
        player.prepare();
        player.start();
        UI.post(TICK);
        notifyState();
        return true;
    }

    public static synchronized void seekTo(int ms) {
        if (player == null) return;
        try {
            player.seekTo(Math.max(0, ms));
            notifyState();
        } catch (Exception ignored) {}
    }

    public static synchronized int positionMs() {
        try { return player == null ? 0 : player.getCurrentPosition(); }
        catch (Exception e) { return 0; }
    }

    public static synchronized int durationMs() {
        try { return player == null ? 0 : player.getDuration(); }
        catch (Exception e) { return 0; }
    }

    public static synchronized void stop() { stopLocked(); }

    private static void stopLocked() {
        UI.removeCallbacks(TICK);
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
        String was = currentKey;
        currentKey = null;
        if (listener != null && was != null) listener.onState(was, false, 0, 0);
    }

    private static void notifyState() {
        Listener l = listener;
        if (l == null || currentKey == null) return;
        l.onState(currentKey, isPlaying(currentKey), positionMs(), durationMs());
    }

    public static String clock(int ms) {
        int sec = Math.max(0, ms / 1000);
        return (sec / 60) + ":" + String.format("%02d", sec % 60);
    }

    /**
     * Compact inline player row: play/pause button, seek bar, time label.
     * The host calls {@link #bind} whenever the row is (re)built and the
     * singleton listener keeps every visible row in sync.
     */
    public static final class Bar {
        public final LinearLayout view;
        private final TextView playBtn;
        private final SeekBar seek;
        private final TextView time;
        private String key;
        private boolean scrubbing;

        public Bar(Context ctx) {
            view = Ui.row(ctx);
            view.setGravity(Gravity.CENTER_VERTICAL);
            playBtn = Ui.text(ctx, "▶", 16, Theme.ACCENT_DEEP, Theme.body());
            playBtn.setGravity(Gravity.CENTER);
            int s = Theme.dp(ctx, 40);
            playBtn.setLayoutParams(new LinearLayout.LayoutParams(s, s));
            playBtn.setBackground(Theme.round(ctx, Theme.PASTEL_PEACH, 20));
            playBtn.setClickable(true);
            view.addView(playBtn);
            seek = new SeekBar(ctx);
            seek.setMax(1000);
            view.addView(seek, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            time = Ui.mono(ctx, "0:00 / 0:00", 11, Theme.TEXT_DIM);
            view.addView(time);
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int p, boolean user) {
                    if (!user || key == null || !key.equals(currentKey())) return;
                    int dur = durationMs();
                    if (dur > 0) time.setText(clock(dur * p / 1000) + " / " + clock(dur));
                }
                @Override public void onStartTrackingTouch(SeekBar sb) { scrubbing = true; }
                @Override public void onStopTrackingTouch(SeekBar sb) {
                    scrubbing = false;
                    if (key == null || !key.equals(currentKey())) return;
                    int dur = durationMs();
                    if (dur > 0) seekTo(dur * sb.getProgress() / 1000);
                }
            });
        }

        /** Binds this bar to an item; tap handler supplied by the host. */
        public void bind(String itemKey, long knownDurationMs, Runnable onToggle) {
            key = itemKey;
            playBtn.setOnClickListener(x -> { if (onToggle != null) onToggle.run(); });
            refresh(knownDurationMs);
        }

        public void refresh(long knownDurationMs) {
            boolean mine = key != null && key.equals(currentKey());
            boolean playing = mine && isPlaying(key);
            playBtn.setText(playing ? "⏸" : "▶");
            int dur = mine ? durationMs() : (int) Math.max(0, knownDurationMs);
            int pos = mine ? positionMs() : 0;
            if (!scrubbing) {
                seek.setProgress(dur > 0 ? (int) (1000L * pos / dur) : 0);
            }
            time.setText(clock(pos) + " / " + clock(dur));
        }

        public String key() { return key; }
    }
}
