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
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** View construction helpers so the screen code stays declarative. */
public final class Ui {
    private Ui() {}

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static TextView text(Context c, String s, float sp, int color, Typeface tf) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(tf == null ? Theme.body() : tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    public static TextView title(Context c, String s) {
        TextView t = text(c, s, 26, Theme.TEXT, Theme.display());
        t.setLetterSpacing(-0.01f);
        return t;
    }

    public static TextView label(Context c, String s) {
        TextView t = text(c, s, 11, Theme.TEXT_DIM, Theme.mono());
        t.setLetterSpacing(0.12f);
        return t;
    }

    /**
     * Editorial eyebrow: short rule + uppercase wide-tracked English tag,
     * e.g. "— 01 / SEND". Letter spacing needs API 21+, which is our min.
     */
    public static LinearLayout eyebrow(Context c, String s) {
        LinearLayout r = row(c);
        View rule = new View(c);
        rule.setBackgroundColor(Theme.ACCENT);
        rule.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(c, 18), Theme.dp(c, 2)));
        r.addView(rule);
        r.addView(hspacer(c, 10));
        TextView t = text(c, s, 11, Theme.TEXT_DIM, Theme.mono());
        t.setLetterSpacing(0.18f);
        r.addView(t);
        return r;
    }

    public static TextView mono(Context c, String s, float sp, int color) {
        return text(c, s, sp, color, Theme.mono());
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lpMatch(int h) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
    }

    public static View spacer(Context c, int dp) {
        View v = new View(c);
        v.setLayoutParams(lp(1, Theme.dp(c, dp)));
        return v;
    }

    public static View hspacer(Context c, int dp) {
        View v = new View(c);
        v.setLayoutParams(lp(Theme.dp(c, dp), 1));
        return v;
    }

    public static View hairline(Context c, int color) {
        View v = new View(c);
        v.setBackgroundColor(color);
        v.setLayoutParams(lpMatch(Theme.dp(c, 1)));
        return v;
    }

    /**
     * Action button. Legacy call sites pass ACCENT for the primary action
     * and SURFACE_HI for secondary; both are remapped here to the editorial
     * scheme (black primary, white hairline secondary) so every screen
     * follows without touching call sites.
     */
    public static TextView button(Context c, String label, int bg, int fg) {
        boolean primary = bg == Theme.ACCENT;
        boolean secondary = bg == Theme.SURFACE_HI;
        int fill = primary ? Theme.INK : secondary ? Theme.SURFACE : bg;
        int ink = primary ? Theme.ON_INK : secondary ? Theme.TEXT : fg;
        TextView b = text(c, label, 16, ink, Theme.uiMedium());
        b.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 20), pv = Theme.dp(c, 16);
        b.setPadding(ph, pv, ph, pv);
        GradientDrawable d = Theme.round(c, fill, 12);
        if (!primary) d.setStroke(Theme.dp(c, 1), Theme.LINE);
        b.setBackground(d);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    public static TextView ghost(Context c, String label) {
        TextView b = text(c, label, 14, Theme.TEXT, Theme.body());
        b.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 14), pv = Theme.dp(c, 12);
        b.setPadding(ph, pv, ph, pv);
        b.setBackground(Theme.roundStroke(c, Theme.SURFACE, 12, Theme.LINE, 1));
        b.setClickable(true);
        return b;
    }

    public static TextView chip(Context c, String s, int color) {
        int ink = color == Theme.ACCENT ? Theme.ACCENT_DEEP : color;
        TextView t = text(c, s, 11, ink, Theme.mono());
        t.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 9), pv = Theme.dp(c, 4);
        t.setPadding(ph, pv, ph, pv);
        t.setBackground(Theme.roundStroke(c, Theme.BG_ELEV, 100, Theme.LINE, 1));
        return t;
    }

    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(Theme.card(c));
        int p = Theme.dp(c, 18);
        l.setPadding(p, p, p, p);
        return l;
    }

    /** Near-black sheet card; children must use DARK_TEXT/DARK_DIM/NEON. */
    public static LinearLayout darkCard(Context c) {
        LinearLayout l = column(c);
        l.setBackground(Theme.darkCard(c));
        int p = Theme.dp(c, 20);
        l.setPadding(p, p, p, p);
        return l;
    }

    public static void press(View v) {
        v.setOnTouchListener(new android.view.View.OnTouchListener() {
            @Override public boolean onTouch(View view, android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN) {
                    view.animate().scaleX(0.975f).scaleY(0.975f).setDuration(90).start();
                } else if (a == android.view.MotionEvent.ACTION_UP
                        || a == android.view.MotionEvent.ACTION_CANCEL) {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                }
                return false;
            }
        });
    }

    public static int sat(int color, float factor) {
        int r = (int) (((color >> 16) & 0xFF) * factor);
        int g = (int) (((color >> 8) & 0xFF) * factor);
        int b = (int) ((color & 0xFF) * factor);
        return 0xFF000000 | (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }
}