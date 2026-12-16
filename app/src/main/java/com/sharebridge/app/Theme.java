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
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;

/**
 * Design tokens for ShareBridge. Warm ivory editorial light theme,
 * terracotta accent, hairline borders, flat pastel blocks; near-black
 * sheets reserved for the live transfer / hotspot surfaces.
 */
public final class Theme {
    private Theme() {}

    // Light editorial surfaces
    public static final int BG          = 0xFFF7F6F1;
    public static final int BG_ELEV     = 0xFFF0EEE6;
    public static final int SURFACE     = 0xFFFFFFFF;
    public static final int SURFACE_HI  = 0xFFECEAE2;
    public static final int LINE        = 0xFFDFDCD0;
    public static final int LINE_SOFT   = 0xFFE9E7DE;

    public static final int TEXT        = 0xFF1B1B1E;
    public static final int TEXT_DIM    = 0xFF5F5F64;
    public static final int TEXT_MUTE   = 0xFF76767B;

    /** Terracotta: fills and large/graphic accents. */
    public static final int ACCENT      = 0xFFD97757;
    /** Deeper terracotta for text on light backgrounds (contrast). */
    public static final int ACCENT_DEEP = 0xFFB9552F;
    public static final int ACCENT_DIM  = 0xFFF3E2D8;
    public static final int GREEN       = 0xFF1F7A4D;
    public static final int AMBER       = 0xFF8F5C05;
    public static final int RED         = 0xFFB3372A;

    /** Primary action ink (black button, selected states). */
    public static final int INK         = 0xFF191817;
    public static final int ON_INK      = 0xFFFFFFFF;

    // Flat pastel blocks (home entry tiles)
    public static final int PASTEL_PEACH    = 0xFFF6E3D3;
    public static final int PASTEL_SAGE     = 0xFFDFE8DC;
    public static final int PASTEL_LAVENDER = 0xFFE7E1F0;

    // Near-black sheet (transfer dial, hotspot card)
    public static final int DARK_BG      = 0xFF0B0B0E;
    public static final int DARK_SURFACE = 0xFF141418;
    public static final int DARK_LINE    = 0xFF26262C;
    public static final int DARK_TEXT    = 0xFFFFFFFF;
    public static final int DARK_DIM     = 0xFFA8A8AE;
    /** Fluorescent accent, only on dark surfaces. */
    public static final int NEON         = 0xFFA6E82E;

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    public static float sp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.getResources().getDisplayMetrics());
    }

    /** Editorial serif for display headings (CJK falls back to system serif). */
    public static Typeface display() {
        return Typeface.create(Typeface.SERIF, Typeface.NORMAL);
    }

    /** Medium sans for buttons and compact headings. */
    public static Typeface uiMedium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    public static Typeface body() {
        return Typeface.create("sans-serif", Typeface.NORMAL);
    }

    public static Typeface mono() {
        return Typeface.create("monospace", Typeface.NORMAL);
    }

    public static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable roundStroke(Context c, int color, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable d = round(c, color, radiusDp);
        d.setStroke(dp(c, strokeDp), strokeColor);
        return d;
    }

    public static GradientDrawable card(Context c) {
        GradientDrawable d = round(c, SURFACE, 20);
        d.setStroke(dp(c, 1), LINE);
        return d;
    }

    /** Near-black sheet surface for live transfer / hotspot blocks. */
    public static GradientDrawable darkCard(Context c) {
        GradientDrawable d = round(c, DARK_BG, 24);
        d.setStroke(dp(c, 1), DARK_LINE);
        return d;
    }

    public static GradientDrawable pill(Context c, int color) {
        return round(c, color, 100);
    }

    public static void alpha(View v, float a) {
        v.setAlpha(a);
    }

    public static int blend(int a, int b, float t) {
        float u = 1f - t;
        int ar = Color.red(a), ag = Color.green(a), ab = Color.blue(a), aa = Color.alpha(a);
        int br = Color.red(b), bg2 = Color.green(b), bb = Color.blue(b), ba = Color.alpha(b);
        return Color.argb(
                (int) (aa * u + ba * t),
                (int) (ar * u + br * t),
                (int) (ag * u + bg2 * t),
                (int) (ab * u + bb * t));
    }
}