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
        TextView t = text(c, s, 11, Theme.TEXT_MUTE, Theme.mono());
        t.setLetterSpacing(0.12f);
        return t;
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

    /** Primary action button: tall, accented, with a subtle inner border. */
    public static TextView button(Context c, String label, int bg, int fg) {
        TextView b = text(c, label, 16, fg, Theme.display());
        b.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 20), pv = Theme.dp(c, 17);
        b.setPadding(ph, pv, ph, pv);
        GradientDrawable d = Theme.round(c, bg, 16);
        d.setStroke(Theme.dp(c, 1), 0x22FFFFFF);
        b.setBackground(d);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    public static TextView ghost(Context c, String label) {
        TextView b = text(c, label, 14, Theme.TEXT_DIM, Theme.body());
        b.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 14), pv = Theme.dp(c, 12);
        b.setPadding(ph, pv, ph, pv);
        b.setBackground(Theme.roundStroke(c, 0x00000000, 12, Theme.LINE, 1));
        b.setClickable(true);
        return b;
    }

    public static TextView chip(Context c, String s, int color) {
        TextView t = text(c, s, 11, color, Theme.mono());
        t.setGravity(Gravity.CENTER);
        int ph = Theme.dp(c, 9), pv = Theme.dp(c, 4);
        t.setPadding(ph, pv, ph, pv);
        t.setBackground(Theme.roundStroke(c, 0x14FFFFFF, 100, 0x22FFFFFF, 1));
        return t;
    }

    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(Theme.card(c));
        int p = Theme.dp(c, 18);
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