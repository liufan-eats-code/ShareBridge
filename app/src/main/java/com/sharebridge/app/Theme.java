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

/** Design tokens for ShareBridge. Dark, precise, utility-first. */
public final class Theme {
    private Theme() {}

    public static final int BG          = 0xFF080B11;
    public static final int BG_ELEV     = 0xFF0E131B;
    public static final int SURFACE     = 0xFF141B25;
    public static final int SURFACE_HI  = 0xFF1C2532;
    public static final int LINE        = 0xFF243040;
    public static final int LINE_SOFT   = 0xFF1A2330;

    public static final int TEXT        = 0xFFE9F0F8;
    public static final int TEXT_DIM    = 0xFF93A5BA;
    public static final int TEXT_MUTE   = 0xFF5D6E84;

    public static final int ACCENT      = 0xFF4C8DFF;
    public static final int ACCENT_DIM  = 0xFF1B3A6B;
    public static final int GREEN       = 0xFF35D399;
    public static final int AMBER       = 0xFFFFB454;
    public static final int RED         = 0xFFFF6B6B;

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    public static float sp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.getResources().getDisplayMetrics());
    }

    public static Typeface display() {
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
        d.setStroke(dp(c, 1), LINE_SOFT);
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